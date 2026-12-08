package org.libretv.mobile;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** A per-player loopback endpoint exposing only resources of its one download. */
final class PlaybackBridge implements Closeable {
    interface Media {
        String entry();
        Resource resource(String name) throws Exception;
    }
    interface Body { void send(long start, long count, OutputStream out) throws Exception; }
    static final class Resource {
        final String mime;
        final long length;
        final Body body;
        Resource(String mime, long length, Body body) { this.mime = mime; this.length = length; this.body = body; }
    }

    private final Media media;
    private final ServerSocket server;
    private final String prefix = "/" + UUID.randomUUID() + "/";
    private final Set<Socket> clients = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
    private volatile boolean closed;

    PlaybackBridge(Media media) throws IOException {
        this.media = media;
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        new Thread(this::listen, "LibreTV-loopback").start();
    }

    String url() { return "http://127.0.0.1:" + server.getLocalPort() + prefix + media.entry(); }

    private void listen() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                clients.add(socket);
                try {
                    workers.execute(() -> {
                        try (Socket s = socket) {
                            s.setSoTimeout(8000);
                            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                            String line = line(in);
                            String[] request = line.split(" ");
                            String range = null;
                            for (int i = 0; i < 64; i++) {
                                String h = line(in);
                                if (h.isEmpty()) break;
                                if (i == 63) throw new IOException("请求头过长");
                                if (h.regionMatches(true, 0, "Range:", 0, 6)) range = h.substring(6).trim();
                            }
                            OutputStream out = s.getOutputStream();
                            if (request.length != 3 || !(request[0].equals("GET") || request[0].equals("HEAD"))
                                    || !request[1].startsWith(prefix)) { error(out, 404); return; }
                            serve(media, request[1].substring(prefix.length()), range, request[0].equals("HEAD"), out);
                        } catch (Exception ignored) { /* Player seeks close obsolete requests. */ }
                        finally { clients.remove(socket); }
                    });
                } catch (RejectedExecutionException full) { clients.remove(socket); socket.close(); }
            } catch (IOException ignored) { if (!closed) close(); }
        }
    }

    static void serve(Media media, String name, String range, boolean head, OutputStream out) throws Exception {
        if (!name.matches("[a-zA-Z0-9.]{1,35}")) { error(out, 404); return; }
        Resource r;
        try { r = media.resource(name); }
        catch (Exception e) { error(out, 503); return; }
        if (r == null) { error(out, 404); return; }
        long start = 0, end = r.length - 1;
        boolean partial = range != null && r.length >= 0;
        if (partial) {
            try {
                if (!range.matches("bytes=[0-9]*-[0-9]*")) throw new IllegalArgumentException();
                String[] parts = range.substring(6).split("-", -1);
                if (parts[0].isEmpty()) start = Math.max(0, r.length - Long.parseLong(parts[1]));
                else {
                    start = Long.parseLong(parts[0]);
                    if (!parts[1].isEmpty()) end = Math.min(end, Long.parseLong(parts[1]));
                }
                if (start > end || start >= r.length) throw new IllegalArgumentException();
            } catch (IllegalArgumentException bad) {
                ascii(out, "HTTP/1.0 416 Range Not Satisfiable\r\nContent-Range: bytes */" + r.length + "\r\nContent-Length: 0\r\n\r\n");
                return;
            }
        }
        long count = r.length < 0 ? -1 : end - start + 1;
        String headers = partial ? "206 Partial Content\r\nContent-Range: bytes " + start + "-" + end + "/" + r.length : "200 OK";
        ascii(out, "HTTP/1.0 " + headers + "\r\nContent-Type: " + r.mime
                + (count >= 0 ? "\r\nAccept-Ranges: bytes\r\nContent-Length: " + count : "")
                + "\r\nConnection: close\r\n\r\n");
        if (!head) r.body.send(start, count, out);
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < 8192; i++) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            if (b == '\n') return bytes.toString("US-ASCII").trim();
            bytes.write(b);
        }
        throw new IOException("请求行过长");
    }

    private static void error(OutputStream out, int code) throws IOException {
        ascii(out, "HTTP/1.0 " + code + (code == 503 ? " Service Unavailable" : " Not Found") + "\r\nContent-Length: 0\r\n\r\n");
    }
    private static void ascii(OutputStream out, String text) throws IOException { out.write(text.getBytes(StandardCharsets.US_ASCII)); }

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) {}
        for (Socket s : clients) try { s.close(); } catch (IOException ignored) {}
        workers.shutdownNow();
    }
}
