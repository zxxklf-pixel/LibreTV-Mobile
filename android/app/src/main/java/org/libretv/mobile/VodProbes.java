package org.libretv.mobile;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One in-flight request per source (latency) or per source/film pair (quality). */
final class VodProbes {
    private final LibreApi api;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed, expired;
    private final ThreadPoolExecutor latencyPool = pool(4), qualityPool = pool(2);
    private final Map<String, Future<?>> pending = new HashMap<>();
    private final LruCache<String, Sample> cache = new LruCache<>(600);
    private int generation;

    private static ThreadPoolExecutor pool(int size) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    }

    static final class Sample {
        final JSONObject data;
        final long received = SystemClock.elapsedRealtime();
        Sample(JSONObject data) { this.data = data; }

        String latency() {
            if (data.optBoolean("ok") && data.optLong("ms", -1) >= 0) return data.optLong("ms") + " ms";
            String reason = data.optString("error");
            return reason.contains("超时") ? "超时" : "测速失败";
        }

        int latencyColor() {
            if (!data.optBoolean("ok") || data.optLong("ms", -1) < 0) return 0xfff4aaa1;
            return data.optLong("ms") > 2000 ? 0xffeaca87 : Ui.ACCENT;
        }

        String quality() {
            int h = data.optInt("height");
            if (h <= 0) return data.has("error") ? "画质未测到" : "未知画质";
            int nearest = 0;
            for (int tier : new int[]{2160, 1440, 1080, 720, 540, 480, 360}) {
                if (Math.abs(tier - h) <= tier * 0.15 && (nearest == 0 || Math.abs(tier - h) < Math.abs(nearest - h))) nearest = tier;
            }
            if (nearest == 2160) return "4K";
            if (nearest == 1440) return "2K";
            return (nearest == 0 ? h : nearest) + "P";
        }
    }

    VodProbes(LibreApi api, Runnable changed, Runnable expired) {
        this.api = api;
        this.changed = changed;
        this.expired = expired;
    }

    static String latencyKey(JSONObject source) { return "latency\n" + source.optString("url"); }
    static String qualityKey(JSONObject source, JSONObject hit) {
        return "quality\n" + source.optString("url") + "\n" + hit.optString("vodId");
    }

    Sample sample(String key) { return cache.get(key); }
    boolean busy(String key) { return pending.containsKey(key); }

    void latency(JSONObject source, boolean force) {
        String key = latencyKey(source);
        submit(key, force, latencyPool, () -> api.testSource(source.getString("url")));
    }

    static String detailKey(JSONObject source, JSONObject hit) {
        return "detail\n" + source.optString("url") + "\n" + hit.optString("vodId");
    }

    void detail(JSONObject source, JSONObject hit, boolean force) {
        submit(detailKey(source, hit), force, latencyPool, () -> {
            long start = SystemClock.elapsedRealtime();
            JSONObject detail = api.detail(hit.getString("vodId"), source);
            return new JSONObject().put("ok", true).put("ms", SystemClock.elapsedRealtime() - start)
                    .put("episodes", detail.getJSONArray("episodes").length());
        });
    }

    void quality(JSONObject source, JSONObject hit) {
        String key = qualityKey(source, hit);
        submit(key, false, qualityPool, () -> api.quality(source, hit.getString("vodId")));
    }

    private void submit(String key, boolean force, ThreadPoolExecutor pool, Callable<JSONObject> work) {
        Sample prior = sample(key);
        if (pool.isShutdown() || busy(key) || (!force && prior != null
                && SystemClock.elapsedRealtime() - prior.received < 300_000)) return;
        int token = generation;
        pending.put(key, pool.submit(() -> {
            JSONObject result;
            try {
                result = work.call();
            } catch (Exception e) {
                if (e instanceof LibreApi.HttpError && ((LibreApi.HttpError)e).status == 401) {
                    main.post(() -> { if (token == generation) expired.run(); });
                    return;
                }
                result = new JSONObject();
                try { result.put("error", e.toString()); } catch (org.json.JSONException ignored) {}
            }
            Sample sample = new Sample(result);
            main.post(() -> {
                if (token != generation) return;
                pending.remove(key);
                cache.put(key, sample);
                changed.run();
            });
        }));
    }

    void cancel() {
        generation++;
        for (Future<?> future : pending.values()) future.cancel(true);
        pending.clear();
        latencyPool.purge();
        qualityPool.purge();
    }

    void close() {
        cancel();
        latencyPool.shutdownNow();
        qualityPool.shutdownNow();
    }
}
