package org.libretv.mobile;

import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.*;

/** One lock per piece lets a player seek ahead while the sequential writer keeps its place. */
final class DownloadPieces {
    interface Fetch { void into(int index, File destination) throws Exception; }
    interface Check { void run() throws IOException; }
    private final File directory, part, indexFile, state;
    private final String revision;
    private final Fetch fetch;
    private final Check check;
    private final Object[] locks;
    private final long[] ends;
    private File packed;
    private int completed;

    DownloadPieces(File directory, int count, String revision, JSONObject cp, Fetch fetch, Check check) throws IOException {
        this.directory = directory; this.revision = revision; this.fetch = fetch; this.check = check;
        part = new File(directory, "media.part"); packed = part;
        indexFile = new File(directory, "offsets");
        state = new File(directory, "checkpoint.json");
        ends = new long[count]; locks = new Object[count];
        for (int i = 0; i < count; i++) locks[i] = new Object();
        int saved = cp.optInt("completed");
        if (revision.equals(cp.optString("revision")) && saved > 0 && saved <= count && indexFile.length() >= saved * 8L) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(indexFile)))) {
                for (int i = 0; i < saved; i++) {
                    ends[i] = in.readLong();
                    if (ends[i] <= (i == 0 ? 0 : ends[i - 1]) || ends[i] > part.length()) break;
                    if (i == saved - 1 && ends[i] == cp.optLong("bytes")) completed = saved;
                }
            }
        }
        // Only checkpointed bytes survive a process interruption in the middle of an append.
        try (RandomAccessFile out = new RandomAccessFile(part, "rw")) { out.setLength(completed == 0 ? 0 : ends[completed - 1]); }
        File[] old = directory.listFiles();
        if (old != null) for (File f : old) {
            String name = f.getName();
            if (name.startsWith("piece-") && !name.startsWith("piece-" + revision + "-")) f.delete();
        }
    }

    private File loose(int i) { return new File(directory, "piece-" + revision + "-" + i); }
    private File ensure(int i) throws Exception {
        File file = loose(i);
        if (file.isFile() && file.length() > 0) return file;
        File tmp = new File(directory, "fetch-" + UUID.randomUUID());
        try {
            fetch.into(i, tmp);
            check.run();
            if (tmp.length() == 0) throw new EOFException("空媒体分片");
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { tmp.delete(); }
        return file;
    }

    int count() { return ends.length; }
    int completed() { return completed; }

    PlaybackBridge.Resource resource(int i, String mime) throws Exception {
        check.run();
        long length;
        synchronized (locks[i]) {
            synchronized (this) { length = i < completed ? ends[i] - start(i) : -1; }
            if (length < 0) length = ensure(i).length();
        }
        return new PlaybackBridge.Resource(mime, length, (offset, count, out) -> send(i, offset, count, out));
    }

    void send(int i, long offset, long count, OutputStream out) throws Exception {
        check.run();
        RandomAccessFile in = null;
        long base = 0;
        synchronized (locks[i]) {
            synchronized (this) {
                if (i < completed) { in = new RandomAccessFile(packed, "r"); base = start(i); }
            }
            if (in == null) in = new RandomAccessFile(ensure(i), "r");
        }
        try (RandomAccessFile handle = in) { copy(handle, base + offset, count, out); }
    }

    private long start(int i) { return i == 0 ? 0 : ends[i - 1]; }
    private static void copy(RandomAccessFile in, long offset, long count, OutputStream out) throws IOException {
        in.seek(offset);
        byte[] buffer = new byte[65536];
        while (count > 0) {
            int n = in.read(buffer, 0, (int)Math.min(buffer.length, count));
            if (n < 0) throw new EOFException("本地媒体数据不完整");
            out.write(buffer, 0, n);
            count -= n;
        }
    }

    void append(int i, FileOutputStream out, RandomAccessFile index) throws Exception {
        synchronized (locks[i]) {
            check.run();
            File file = ensure(i);
            try (RandomAccessFile in = new RandomAccessFile(file, "r")) { copy(in, 0, in.length(), out); }
            check.run();
            long end = out.getChannel().size();
            out.getFD().sync();
            index.seek(i * 8L);
            index.writeLong(end);
            index.getFD().sync();
            save(state, new JSONObject().put("revision", revision).put("completed", i + 1).put("bytes", end));
            synchronized (this) { ends[i] = end; completed = i + 1; }
            file.delete();
        }
    }

    private File fetchAhead(int i) throws Exception {
        synchronized (locks[i]) {
            check.run();
            return ensure(i);
        }
    }

    File pack(String ext, EpisodeDownload.Progress progress, String unit, long total) throws Exception {
        // Keep only a small window of loose pieces. The writer checkpoints them in playlist order.
        final int parallel = 3;
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        ArrayDeque<Future<File>> window = new ArrayDeque<>();
        try (FileOutputStream out = new FileOutputStream(part, true); RandomAccessFile idx = new RandomAccessFile(indexFile, "rw")) {
            int next = completed;
            progress.update(unit.equals("分片") ? completed : start(completed), total, unit);
            for (int i = completed; i < count(); i++) {
                check.run();
                while (window.size() < parallel && next < count()) {
                    final int piece = next++;
                    window.add(pool.submit(() -> fetchAhead(piece)));
                }
                try { window.remove().get(); }
                catch (ExecutionException ex) {
                    Throwable cause = ex.getCause();
                    if (cause instanceof Exception) throw (Exception)cause;
                    throw new IOException("分片下载失败", cause);
                }
                append(i, out, idx);
                progress.update(unit.equals("分片") ? i + 1 : ends[i], total, unit);
            }
        } finally {
            pool.shutdownNow();
            // Retain directory ownership until every prefetch worker has released its files.
            boolean interrupted = false;
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        check.run();
        if (ext == null) {
            try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(part))) { ext = EpisodeDownload.format(in); }
        }
        synchronized (this) {
            File done = new File(directory, "episode." + ext);
            Files.move(part.toPath(), done.toPath(), StandardCopyOption.ATOMIC_MOVE);
            packed = done;
        }
        state.delete();
        indexFile.delete();
        return packed;
    }

    static void save(File state, JSONObject cp) throws IOException {
        File tmp = new File(state.getParentFile(), "checkpoint.tmp");
        Files.write(tmp.toPath(), cp.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), state.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
