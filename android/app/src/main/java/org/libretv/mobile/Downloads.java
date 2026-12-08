package org.libretv.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Queue mutations run on the main thread. File writes and cleanup share one serial worker. */
final class Downloads {
    static final String QUEUED = "queued", RUNNING = "running", PAUSED = "paused",
            FAILED = "failed", DONE = "done", REMOVING = "removing";
    static final class Entry {
        final String id, site, key, title;
        String url, status = QUEUED, filename = "", error = "", unit = "";
        long current, total = -1, created;
        boolean proxy;
        Entry(JSONObject j) throws JSONException {
            id = UUID.fromString(j.getString("id")).toString();
            site = j.getString("site"); key = j.getString("key"); title = j.getString("title"); url = j.getString("url");
            status = j.optString("status", QUEUED); filename = j.optString("filename"); error = j.optString("error");
            current = j.optLong("current"); total = j.optLong("total", -1); unit = j.optString("unit");
            created = j.optLong("created", System.currentTimeMillis()); proxy = j.optBoolean("proxy");
        }
        String json() {
            try {
                return new JSONObject().put("id", id).put("site", site).put("key", key).put("title", title).put("url", url)
                        .put("status", status).put("filename", filename).put("error", error).put("current", current)
                        .put("total", total).put("unit", unit).put("created", created).put("proxy", proxy).toString();
            } catch (JSONException e) { throw new IllegalStateException(e); }
        }
    }

    private static Downloads instance;
    static Downloads get(Context context) {
        if (instance == null) instance = new Downloads(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final SharedPreferences records;
    final SharedPreferences settings;
    private final Map<String,Entry> entries = new LinkedHashMap<>();
    private final ExecutorService files = Executors.newSingleThreadExecutor();
    final Set<Runnable> listeners = new HashSet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private EpisodeDownload transfer;
    private Entry active;
    private DownloadService host;
    private long lastUpdate;

    private Downloads(Context context) {
        this.context = context;
        records = context.getSharedPreferences("download_tasks", Context.MODE_PRIVATE);
        settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE);
        for (Object record : records.getAll().values()) {
            try {
                Entry e = new Entry(new JSONObject((String)record));
                entries.put(e.id, e);
                if (e.status.equals(REMOVING)) erase(e);
                else restore(e);
            } catch (JSONException | IllegalArgumentException ignored) {}
        }
    }

    private void restore(Entry e) {
        File dir = directory(e);
        // A killed process may have renamed the complete video just before recording completion.
        for (String name : new String[]{"episode.mp4", "episode.ts"}) {
            File f = new File(dir, name);
            if (!f.isFile() || f.length() == 0) continue;
            if (!e.status.equals(DONE)) {
                e.status = DONE; e.filename = name; e.current = e.total = f.length(); e.unit = "字节"; e.error = "";
                persist(e);
            }
            break;
        }
        if (e.status.equals(RUNNING) || e.status.equals(QUEUED)) {
            e.status = PAUSED; persist(e);
        } else if (e.status.equals(DONE) && file(e) == null) {
            e.status = FAILED; e.error = "本地视频已丢失，请重新下载"; persist(e);
        }
        // Only called on a fresh process, before any download or playback workers exist.
        files.execute(() -> {
            File[] abandoned = dir.listFiles((folder, name) -> name.startsWith("fetch-"));
            if (abandoned != null) for (File f : abandoned) f.delete();
        });
    }

    List<Entry> newest() {
        List<Entry> list = new ArrayList<>(entries.values());
        list.sort(Comparator.comparingLong((Entry e) -> e.created).reversed());
        return list;
    }

    Entry episode(String site, String key) {
        for (Entry e : entries.values())
            if (!e.status.equals(REMOVING) && e.site.equals(site) && e.key.equals(key)) return e;
        return null;
    }

    PlaybackBridge.Media playing(Entry e) {
        return e != null && active == e && e.status.equals(RUNNING) && transfer != null ? transfer.media : null;
    }

    Entry get(String id) { return entries.get(id); }
    private File directory(Entry e) { return new File(new File(context.getNoBackupFilesDir(), "downloads"), e.id); }
    File file(Entry e) {
        if (!e.filename.equals("episode.mp4") && !e.filename.equals("episode.ts")) return null;
        File f = new File(directory(e), e.filename);
        return f.isFile() ? f : null;
    }

    static void enqueue(Activity activity, String site, String key, String url, String title) {
        Downloads library = get(activity);
        Entry queued = library.queue(site, key, url, title);
        if (queued == null) {
            Entry existing = library.episode(site, key);
            Toast.makeText(activity, DONE.equals(existing.status) ? "已下载，可在「我的下载」播放" : "本集已在下载队列", Toast.LENGTH_SHORT).show();
        } else if (library.startQueue()) Toast.makeText(activity, "已加入下载队列", Toast.LENGTH_SHORT).show();
    }

    /** Stage each selected episode, then wake the serial service once per batch. */
    Entry queue(String site, String key, String url, String title) {
        Entry match = episode(site, key);
        if (match == null) {
            try {
                match = new Entry(new JSONObject().put("id", UUID.randomUUID().toString()).put("site", site)
                        .put("key", key).put("title", title).put("url", url));
            } catch (JSONException e) { throw new IllegalArgumentException(e); }
            entries.put(match.id, match);
        } else if (RUNNING.equals(match.status) || QUEUED.equals(match.status) || (DONE.equals(match.status) && file(match) != null)) {
            return null;
        }
        match.url = url;
        markQueued(match);
        return match;
    }

    private void markQueued(Entry e) {
        e.proxy = settings.getBoolean("proxy", false);
        e.status = QUEUED;
        e.error = "";
        persist(e);
    }

    boolean resume(Entry e) {
        markQueued(e);
        return startQueue();
    }

    boolean startQueue() {
        updateViews();
        try {
            if (host == null) context.startForegroundService(new Intent(context, DownloadService.class));
            else pump();
            return true;
        } catch (RuntimeException error) {
            startFailed();
            Toast.makeText(context, "系统暂时无法启动下载，请回到应用后重试", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    void pause(Entry e) {
        if (e == active && transfer != null) transfer.cancel();
        e.status = PAUSED;
        changed(e);
    }

    void remove(Entry e) {
        if (e == active && transfer != null) transfer.cancel();
        e.status = REMOVING;
        changed(e);
        erase(e);
    }

    private void erase(Entry e) {
        files.execute(() -> {
            File dir = directory(e);
            File[] children = dir.listFiles();
            if (children != null) for (File child : children) child.delete();
            boolean removed = !dir.exists() || dir.delete();
            main.post(() -> {
                if (removed) {
                    entries.remove(e.id);
                    records.edit().remove(e.id).apply();
                    updateViews();
                } else {
                    e.status = FAILED; e.error = "清理文件失败，请重试移除"; changed(e);
                }
            });
        });
    }

    void attach(DownloadService service) { host = service; pump(); }

    void startFailed() {
        for (Entry e : entries.values()) {
            if (e.status.equals(QUEUED)) {
                e.status = FAILED;
                e.error = "系统暂时限制后台下载，请稍后重试";
                changed(e);
            }
        }
    }

    void detach(DownloadService service) {
        if (host != service) return;
        host = null;
        for (Entry e : entries.values()) if (e.status.equals(QUEUED) || e.status.equals(RUNNING)) pause(e);
    }

    private void pump() {
        if (host == null || transfer != null) return;
        Entry next = null;
        for (Entry e : entries.values()) if (e.status.equals(QUEUED) && (next == null || e.created < next.created)) next = e;
        if (next == null) {
            DownloadService idle = host;
            host = null;
            idle.stopSelf();
            return;
        }
        final Entry e = next;
        active = e;
        e.status = RUNNING;
        e.error = "";
        e.current = 0; e.total = -1; e.unit = "";
        changed(e);
        host.show(e);
        String url = e.url;
        final EpisodeDownload job = new EpisodeDownload(e.site, e.proxy, directory(e), (n, total, unit) -> {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastUpdate < 400 && n > 0 && n != total) return;
            lastUpdate = now;
            main.post(() -> {
                if (active != e || !e.status.equals(RUNNING)) return;
                e.current = n; e.total = total; e.unit = unit;
                updateViews();
                if (host != null) host.show(e);
            });
        });
        transfer = job;
        files.execute(() -> {
            File done = null;
            String failure = "";
            try { done = job.run(url); }
            catch (Exception ex) { failure = ex.getMessage() == null ? "下载失败" : ex.getMessage(); }
            final File output = done;
            final String message = failure;
            main.post(() -> {
                transfer = null;
                active = null;
                if (e.status.equals(RUNNING)) {
                    if (output == null) { e.status = FAILED; e.error = message; }
                    else {
                        e.status = DONE; e.filename = output.getName();
                        e.current = e.total = output.length(); e.unit = "字节";
                    }
                    changed(e);
                }
                pump();
            });
        });
    }

    private void persist(Entry e) { records.edit().putString(e.id, e.json()).apply(); }
    private void changed(Entry e) { persist(e); updateViews(); }
    private void updateViews() { for (Runnable r : new ArrayList<>(listeners)) r.run(); }

    static String amount(long n) {
        if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", n / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", n / (1024.0 * 1024));
    }
    static String progress(Entry e) {
        if (e.unit.equals("分片")) return e.current + "/" + e.total + " 个分片";
        if (e.unit.equals("字节")) return amount(e.current) + (e.total > 0 && !e.status.equals(DONE) ? " / " + amount(e.total) : "");
        return "";
    }
}
