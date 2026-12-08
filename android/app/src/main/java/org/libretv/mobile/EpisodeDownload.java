package org.libretv.mobile;

import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Downloads one VOD rendition into an atomically published local media file. */
final class EpisodeDownload {
    interface Progress { void update(long current, long total, String unit); }

    private static final Pattern ATTRIBUTE = Pattern.compile("(?:^|,)([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))");
    private final String site;
    private final boolean proxy;
    private final File directory, partial, state;
    private final Progress progress;
    private volatile boolean cancelled, ended;
    private volatile long available;
    private volatile File published;
    volatile PlaybackBridge.Media media;
    private static final int BLOCK = 2 * 1024 * 1024;

    EpisodeDownload(String site, boolean proxy, File directory, Progress progress) {
        this.site = site;
        this.proxy = proxy;
        this.directory = directory;
        this.progress = progress;
        partial = new File(directory, "media.part");
        state = new File(directory, "checkpoint.json");
    }

    private final Set<HttpURLConnection> connections = new HashSet<>();

    void cancel() {
        List<HttpURLConnection> opened;
        synchronized (connections) {
            cancelled = true;
            opened = new ArrayList<>(connections);
        }
        // Some Android HTTP implementations wait for an in-flight read in disconnect().
        if (!opened.isEmpty()) new Thread(() -> {
            for (HttpURLConnection c : opened) c.disconnect();
        }, "LibreTV-cancel").start();
    }

    private void release(HttpURLConnection c) {
        synchronized (connections) { connections.remove(c); }
        c.disconnect();
    }
    private void check() throws InterruptedIOException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("下载已暂停");
    }

    File run(String url) throws Exception {
        try { return download(url); }
        finally { ended = true; }
    }

    private File download(String url) throws Exception {
        check();
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建下载目录");
        for (String ext : new String[]{"mp4", "ts"}) {
            File done = new File(directory, "episode." + ext);
            if (done.isFile() && done.length() > 0) return done;
        }
        File[] abandoned = directory.listFiles((folder, name) -> name.startsWith("fetch-"));
        if (abandoned != null) for (File temp : abandoned) temp.delete();
        URI address = http(url);
        if (proxy && !LibreApi.isProxyEndpoint(site, address)) address = http(site + "/api/proxy?url=" + LibreApi.encode(url));
        JSONObject checkpoint = checkpoint();
        String validator = checkpoint.optString("validator");
        boolean resume = address.toString().equals(checkpoint.optString("direct")) && !validator.isEmpty() && partial.length() > 0;
        long offset = resume ? partial.length() : 0;
        Response initial = open(address, offset, validator);
        if (offset > 0 && (initial.code == 416 || (initial.code == 206 && !initial.matchesRange(offset, validator)))) {
            initial.close();
            initial = open(address, 0, "");
        }
        try (Response first = initial) {
            first.requireSuccess();
            if (first.code == 206 && offset > 0 && first.matchesRange(offset, validator))
                return direct(first, address, offset);
            if (first.code == 206) throw new IOException("源站返回了不完整的视频范围");
            URI base = first.uri;
            if (!first.isPlaylist()) {
                long size = first.length();
                String tag = first.validator();
                if ((size < 0 || size > BLOCK) && !tag.isEmpty() && "bytes".equalsIgnoreCase(first.c.getHeaderField("Accept-Ranges"))) {
                    try (Response trial = open(address, "bytes=0-" + (BLOCK - 1), tag)) {
                        long actual = trial.rangeTotal();
                        if (actual > 0 && (size < 0 || actual == size) && trial.exact(0, Math.min(BLOCK, actual) - 1, actual, tag)) {
                            String ext = format(trial.input());
                            first.close();
                            return blocks(address, trial, actual, tag, ext, checkpoint);
                        }
                    }
                }
                return direct(first, address, 0);
            }
            String manifest = first.text();
            first.close();
            Set<URI> visited = new HashSet<>();
            for (;;) {
                check();
                if (!visited.add(base) || visited.size() > 6) throw new IOException("播放列表嵌套异常");
                Playlist plan = parse(base, manifest);
                if (plan.variant == null) return segments(plan, digest(base + "\n" + manifest), checkpoint);
                try (Response nested = open(plan.variant, 0, "")) {
                    nested.requireSuccess();
                    base = nested.uri;
                    manifest = nested.text();
                }
            }
        }
    }

    private File direct(Response response, URI address, long offset) throws Exception {
        String ext = offset > 0 ? checkpoint().optString("extension") : format(response.input());
        if (!ext.equals("mp4") && !ext.equals("ts")) throw new IOException("源站未返回 MP4 或 MPEG-TS 视频");
        long length = response.length();
        long total = length < 0 ? -1 : offset + length;
        if (response.code == 206) total = response.rangeTotal();
        String validator = response.validator();
        try (FileOutputStream out = new FileOutputStream(partial, offset > 0)) {
            DownloadPieces.save(state, new JSONObject().put("direct", address.toString()).put("validator", validator).put("extension", ext));
            available = offset;
            media = sequential(ext, total);
            copy(response, out, null, offset, total, true);
            if (total >= 0 && out.getChannel().size() != total) throw new EOFException("视频接收不完整，请重试");
            out.getFD().sync();
        }
        return finish(ext);
    }

    private static final class Part {
        final URI url, key;
        final byte[] iv;
        Part(URI url, URI key, byte[] iv) { this.url = url; this.key = key; this.iv = iv; }
    }

    private static final class Playlist {
        URI variant;
        final StringBuilder local = new StringBuilder();
        boolean fragmented;
        final List<Part> parts = new ArrayList<>();
    }

    private Playlist parse(URI base, String text) throws Exception {
        String[] lines = text.replace("\uFEFF", "").trim().split("\r?\n");
        if (lines.length == 0 || !lines[0].trim().equals("#EXTM3U")) throw new IOException("无效的 HLS 播放列表");
        Playlist plan = new Playlist();
        Map<String, String> variant = null;
        Set<String> externalAudio = new HashSet<>(), internalAudio = new HashSet<>();
        for (String raw : lines) {
            if (raw.trim().startsWith("#EXT-X-MEDIA:")) {
                Map<String,String> a = attrs(raw.trim());
                if ("AUDIO".equals(a.get("TYPE"))) (a.containsKey("URI") ? externalAudio : internalAudio).add(a.get("GROUP-ID"));
            }
        }
        URI key = null, map = null;
        byte[] iv = null;
        long seq = 0, best = -1;
        boolean master = false, end = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.equals("#EXTM3U") || line.startsWith("#EXTINF:") || line.startsWith("#EXT-X-TARGETDURATION:")
                    || line.startsWith("#EXT-X-VERSION:") || line.startsWith("#EXT-X-MEDIA-SEQUENCE:")
                    || line.startsWith("#EXT-X-DISCONTINUITY") || line.startsWith("#EXT-X-PLAYLIST-TYPE:")
                    || line.equals("#EXT-X-INDEPENDENT-SEGMENTS") || line.equals("#EXT-X-ENDLIST")) plan.local.append(line).append('\n');
            if (line.startsWith("#EXT-X-STREAM-INF:")) { master = true; variant = attrs(line); }
            else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) seq = Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
            else if (line.startsWith("#EXT-X-BYTERANGE:") || line.startsWith("#EXT-X-GAP"))
                throw new IOException("该源使用字节范围分片或缺少分片，请换源下载");
            else if (line.startsWith("#EXT-X-KEY:")) {
                Map<String,String> a = attrs(line);
                String method = a.get("METHOD");
                key = null;
                iv = null;
                if ("NONE".equals(method)) continue;
                if (!"AES-128".equals(method) || !"identity".equals(a.getOrDefault("KEYFORMAT", "identity")))
                    throw new IOException("该播放源的加密格式不支持离线下载");
                key = resolve(base, a.get("URI"));
                if (a.containsKey("IV")) iv = hexIv(a.get("IV"));
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Map<String,String> a = attrs(line);
                URI next = resolve(base, a.get("URI"));
                if (a.containsKey("BYTERANGE") || (map != null && !map.equals(next)) || (map == null && !plan.parts.isEmpty()))
                    throw new IOException("该源的初始化分片格式不支持合并，请换源下载");
                if (map == null) {
                    if (key != null && iv == null) throw new IOException("加密的初始化分片缺少 IV");
                    plan.fragmented = true;
                    plan.local.append("#EXT-X-MAP:URI=\"p0.mp4\"\n");
                    plan.parts.add(new Part(next, key, iv));
                }
                map = next;
            } else if (line.equals("#EXT-X-ENDLIST")) end = true;
            else if (!line.startsWith("#")) {
                URI target = resolve(base, line);
                if (variant != null) {
                    String audio = variant.get("AUDIO");
                    long bandwidth = Long.parseLong(variant.getOrDefault("BANDWIDTH", "0"));
                    if ((!externalAudio.contains(audio) || internalAudio.contains(audio)) && bandwidth > best) {
                        plan.variant = target;
                        best = bandwidth;
                    }
                    variant = null;
                } else {
                    byte[] actual = iv;
                    if (key != null && actual == null) {
                        actual = new byte[16];
                        java.nio.ByteBuffer.wrap(actual).putLong(8, seq);
                    }
                    plan.local.append("p").append(plan.parts.size()).append(plan.fragmented ? ".m4s" : ".ts").append('\n');
                    plan.parts.add(new Part(target, key, actual));
                    seq++;
                }
            }
        }
        if (master && plan.variant == null) throw new IOException("该源的音视频分轨，请换源下载");
        if (!master && (!end || plan.parts.size() <= (map == null ? 0 : 1)))
            throw new IOException("仅支持有完整分片列表的点播剧集");
        return plan;
    }

    private File segments(Playlist plan, String fingerprint, JSONObject cp) throws Exception {
        Map<URI, byte[]> keys = new HashMap<>();
        DownloadPieces pieces = new DownloadPieces(directory, plan.parts.size(), fingerprint, cp, (i, temp) -> {
            Part p = plan.parts.get(i);
            byte[] aes = null;
            if (p.key != null) synchronized (keys) {
                aes = keys.get(p.key);
                if (aes == null) try (Response r = open(p.key, 0, "")) {
                    r.requireFull();
                    aes = small(r.input(), 16);
                    if (aes.length != 16) throw new IOException("无效的分片密钥");
                    keys.put(p.key, aes);
                }
            }
            for (int attempt = 0;; attempt++) {
                check();
                try (Response r = open(p.url, 0, ""); FileOutputStream out = new FileOutputStream(temp)) {
                    r.requireFull();
                    Cipher cipher = null;
                    if (aes != null) {
                        cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aes, "AES"), new IvParameterSpec(p.iv));
                    }
                    copy(r, out, cipher, 0, -1, false);
                    try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(temp))) {
                        if (!plan.fragmented || i == 0) {
                            if (!format(in).equals(plan.fragmented ? "mp4" : "ts"))
                                throw new IOException("播放列表和分片格式不匹配，请更换点播源");
                        } else {
                            byte[] prefix = peek(in, 12);
                            if (prefix.length < 8 || !Arrays.asList("styp","sidx","moof","emsg","prft","free").contains(
                                    new String(prefix, 4, 4, StandardCharsets.US_ASCII))) throw new IOException("无效的 MP4 分片");
                        }
                    }
                    break;
                } catch (IOException e) {
                    check();
                    if (attempt == 2 || (e instanceof HttpFailure && !((HttpFailure)e).retryable))
                        throw new IOException("第 " + (i + 1) + " 个分片下载失败：" + e.getMessage(), e);
                }
            }
        }, this::check);
        byte[] manifest = plan.local.toString().getBytes(StandardCharsets.UTF_8);
        media = new PlaybackBridge.Media() {
            public String entry() { return "index.m3u8"; }
            public PlaybackBridge.Resource resource(String name) throws Exception {
                if (name.equals(entry())) return new PlaybackBridge.Resource("application/vnd.apple.mpegurl", manifest.length,
                        (start, count, out) -> out.write(manifest, (int)start, (int)count));
                if (!name.matches("p[0-9]{1,8}\\.(ts|mp4|m4s)")) return null;
                int i = Integer.parseInt(name.substring(1, name.indexOf('.')));
                return i >= pieces.count() ? null : pieces.resource(i, plan.fragmented ? "video/mp4" : "video/mp2t");
            }
        };
        return pieces.pack(plan.fragmented ? "mp4" : "ts", progress, "分片", pieces.count());
    }

    private File blocks(URI url, Response trial, long size, String tag, String ext, JSONObject cp) throws Exception {
        long n = 1 + (size - 1) / BLOCK;
        if (n > Integer.MAX_VALUE) throw new IOException("视频文件过大");
        String revision = digest(url + "\n" + tag + "\n" + size);
        DownloadPieces pieces = new DownloadPieces(directory, (int)n, revision, cp, (i, dest) -> {
            long start = (long)i * BLOCK;
            long end = Math.min(start + BLOCK, size) - 1;
            // The first range also verified the server's Range and If-Range behavior.
            try (Response r = i == 0 ? trial : open(url, "bytes=" + start + "-" + end, tag);
                 FileOutputStream out = new FileOutputStream(dest)) {
                if (!r.exact(start, end, size, tag)) throw new IOException("源站视频已变化，请重试下载");
                copy(r, out, null, 0, -1, false);
                if (out.getChannel().size() != end - start + 1) throw new EOFException("视频块不完整");
            }
        }, this::check);
        media = fileMedia(ext, size, (start, count, out) -> {
            while (count > 0) {
                int block = (int)(start / BLOCK);
                long offset = start % BLOCK;
                long length = Math.min(count, BLOCK - offset);
                pieces.send(block, offset, length, out);
                start += length;
                count -= length;
            }
        });
        return pieces.pack(ext, progress, "字节", size);
    }

    private PlaybackBridge.Media fileMedia(String ext, long size, PlaybackBridge.Body body) {
        return new PlaybackBridge.Media() {
            public String entry() { return "video." + ext; }
            public PlaybackBridge.Resource resource(String name) {
                return name.equals(entry()) ? new PlaybackBridge.Resource(ext.equals("ts") ? "video/mp2t" : "video/mp4", size, body) : null;
            }
        };
    }

    private PlaybackBridge.Media sequential(String ext, long size) {
        return fileMedia(ext, size, (offset, count, out) -> {
            RandomAccessFile reader;
            synchronized (this) { reader = new RandomAccessFile(published == null ? partial : published, "r"); }
            try (RandomAccessFile in = reader) {
                byte[] buffer = new byte[65536];
                in.seek(offset);
                while (count != 0) {
                    check();
                    long ready = available - offset;
                    if (ready <= 0) {
                        if (ended) {
                            if (published == null || count > 0) throw new EOFException("下载中断");
                            break;
                        }
                        Thread.sleep(80);
                        continue;
                    }
                    int n = in.read(buffer, 0, (int)Math.min(Math.min(ready, buffer.length), count < 0 ? Long.MAX_VALUE : count));
                    if (n < 0) throw new EOFException();
                    out.write(buffer, 0, n);
                    offset += n;
                    if (count > 0) count -= n;
                }
            }
        });
    }

    private synchronized File finish(String ext) throws IOException {
        check();
        File done = new File(directory, "episode." + ext);
        Files.move(partial.toPath(), done.toPath(), StandardCopyOption.ATOMIC_MOVE);
        published = done;
        state.delete();
        return done;
    }

    private void copy(Response r, FileOutputStream out, Cipher cipher, long offset, long total, boolean report) throws Exception {
        BufferedInputStream in = r.input();
        byte[] buffer = new byte[65536];
        long received = 0, lastReport = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            check();
            if (cipher == null) out.write(buffer, 0, n);
            else {
                byte[] plain = cipher.update(buffer, 0, n);
                if (plain != null) out.write(plain);
            }
            received += n;
            if (report) available = offset + received;
            long now = System.nanoTime();
            if (report && now - lastReport >= 400_000_000L) {
                progress.update(offset + received, total, "字节");
                lastReport = now;
            }
        }
        check();
        if (received == 0 || (r.length() >= 0 && received != r.length())) throw new EOFException("响应不完整");
        if (cipher != null) out.write(cipher.doFinal());
    }

    private URI resolve(URI base, String raw) throws IOException {
        if (raw == null || raw.isEmpty()) throw new IOException("播放列表缺少资源地址");
        if (LibreApi.isProxyEndpoint(site, base) && raw.startsWith("/api/proxy?")) return http(site + raw);
        return http(base.resolve(raw).toString());
    }

    private static URI http(String url) throws IOException {
        try {
            URI uri = URI.create(url);
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return uri;
        } catch (IllegalArgumentException ignored) {}
        throw new IOException("无效的视频链接");
    }

    private Response open(URI address, long offset, String validator) throws IOException {
        return open(address, offset > 0 ? "bytes=" + offset + "-" : "", validator);
    }

    private Response open(URI address, String range, String validator) throws IOException {
        for (int n = 0; n <= 5; n++) {
            check();
            HttpURLConnection c = (HttpURLConnection)address.toURL().openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept-Encoding", "identity");
            if (!range.isEmpty()) {
                c.setRequestProperty("Range", range);
                c.setRequestProperty("If-Range", validator);
            }
            synchronized (connections) { check(); connections.add(c); }
            try {
                int code = c.getResponseCode();
                if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return new Response(address, c, code);
                address = resolve(address, c.getHeaderField("Location"));
            } catch (IOException | RuntimeException e) {
                release(c);
                throw e;
            }
            release(c);
        }
        throw new IOException("视频链接重定向次数过多");
    }

    private static final class HttpFailure extends IOException {
        final boolean retryable;
        HttpFailure(int code) {
            super("HTTP " + code);
            retryable = code == 429 || code == 408 || code >= 500;
        }
    }

    private final class Response implements AutoCloseable {
        final URI uri;
        final HttpURLConnection c;
        final int code;
        BufferedInputStream stream;
        Response(URI uri, HttpURLConnection c, int code) { this.uri = uri; this.c = c; this.code = code; }
        boolean exact(long start, long end, long total, String expected) {
            return code == 206 && ("bytes " + start + "-" + end + "/" + total).equals(c.getHeaderField("Content-Range"))
                    && expected.equals(validator());
        }
        void requireFull() throws IOException { if (code != 200) throw new HttpFailure(code); }
        void requireSuccess() throws IOException { if (code != 200 && code != 206) throw new HttpFailure(code); }
        BufferedInputStream input() throws IOException {
            if (stream == null) stream = new BufferedInputStream(c.getInputStream());
            return stream;
        }
        boolean isPlaylist() throws IOException {
            byte[] bytes = peek(input(), 16);
            return new String(bytes, StandardCharsets.UTF_8).replace("\uFEFF", "").trim().startsWith("#EXTM3U");
        }
        String text() throws IOException { return new String(small(input(), 8 * 1024 * 1024), StandardCharsets.UTF_8); }
        long length() { return c.getContentLengthLong(); }
        String validator() {
            String etag = c.getHeaderField("ETag");
            if (etag != null && !etag.startsWith("W/")) return etag;
            String date = c.getHeaderField("Last-Modified");
            return date == null ? "" : date;
        }
        long rangeTotal() {
            String value = c.getHeaderField("Content-Range");
            if (value == null) return -1;
            try { return Long.parseLong(value.substring(value.lastIndexOf('/') + 1)); }
            catch (RuntimeException e) { return -1; }
        }
        boolean matchesRange(long offset, String prior) {
            String expected = "bytes " + offset + "-" + (rangeTotal() - 1) + "/" + rangeTotal();
            return rangeTotal() > offset && expected.equals(c.getHeaderField("Content-Range")) && prior.equals(validator());
        }
        public void close() {
            if (stream != null) try { stream.close(); } catch (IOException ignored) {}
            release(c);
        }
    }

    private JSONObject checkpoint() {
        try { return new JSONObject(new String(Files.readAllBytes(state.toPath()), StandardCharsets.UTF_8)); }
        catch (Exception ignored) { return new JSONObject(); }
    }

    private static byte[] peek(BufferedInputStream in, int n) throws IOException {
        in.mark(n);
        byte[] bytes = new byte[n];
        int size = 0, read;
        while (size < n && (read = in.read(bytes, size, n - size)) != -1) size += read;
        in.reset();
        return Arrays.copyOf(bytes, size);
    }

    static String format(BufferedInputStream in) throws IOException {
        byte[] b = peek(in, 384);
        if (b.length >= 12 && "ftyp".equals(new String(b, 4, 4, StandardCharsets.US_ASCII))) return "mp4";
        if (b.length >= 188 && b[0] == 0x47 && (b.length <= 188 || b[188] == 0x47)) return "ts";
        throw new IOException("该源未返回可保存的 MP4 或 MPEG-TS 视频，请更换点播源");
    }

    private static byte[] small(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (bytes.size() + n > limit) throw new IOException("播放列表或密钥超过大小限制");
            bytes.write(buf, 0, n);
        }
        return bytes.toByteArray();
    }

    private static Map<String,String> attrs(String line) {
        Map<String,String> result = new HashMap<>();
        Matcher m = ATTRIBUTE.matcher(line.substring(line.indexOf(':') + 1));
        while (m.find()) result.put(m.group(1), m.group(2) == null ? m.group(3) : m.group(2));
        return result;
    }

    private static byte[] hexIv(String raw) throws IOException {
        String s = raw.replaceFirst("^(0x|0X)", "");
        if (!s.matches("[0-9a-fA-F]{1,32}")) throw new IOException("分片 IV 无效");
        byte[] iv = new byte[16];
        for (int i = 0; i < s.length(); i++) {
            int digit = Character.digit(s.charAt(s.length() - 1 - i), 16);
            iv[15 - i / 2] |= digit << (4 * (i % 2));
        }
        return iv;
    }

    private static String digest(String text) throws Exception {
        return new java.math.BigInteger(1, MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))).toString(16);
    }
}
