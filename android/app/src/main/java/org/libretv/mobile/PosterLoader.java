package org.libretv.mobile;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounds both bitmap memory and pending downloads as recycled rows scroll. */
final class PosterLoader {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), (task, executor) -> {
                if (executor.isShutdown()) return;
                Runnable oldest = executor.getQueue().poll();
                if (oldest instanceof FutureTask) ((FutureTask<?>)oldest).cancel(false);
                executor.execute(task);
            });
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(12 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };

    void bind(ImageView view, String url) {
        Object prior = view.getTag();
        if (prior instanceof Job) {
            Job job = (Job) prior;
            if (url.equals(job.url) && (view.getDrawable() != null || !job.isDone()) && !job.isCancelled()) return;
            job.cancel(true);
            pool.remove(job);
        }
        view.setTag(null);
        view.setImageDrawable(null);
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return;
        Bitmap cached = cache.get(url);
        if (cached != null) { view.setImageBitmap(cached); return; }
        Job job = new Job(url, new WeakReference<>(view));
        view.setTag(job);
        pool.execute(job);
    }

    private final class Job extends FutureTask<Bitmap> {
        final String url;
        final WeakReference<ImageView> target;
        Job(String url, WeakReference<ImageView> target) {
            super(() -> download(url));
            this.url = url;
            this.target = target;
        }
        @Override protected void done() {
            if (isCancelled()) return;
            try {
                Bitmap bitmap = get();
                if (bitmap == null || pool.isShutdown()) return;
                cache.put(url, bitmap);
                main.post(() -> {
                    ImageView view = target.get();
                    if (view != null && view.getTag() == this) view.setImageBitmap(bitmap);
                });
            } catch (Exception ignored) { /* The title remains available on a failed image. */ }
        }
    }

    private static Bitmap download(String address) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(8000);
            if (c.getResponseCode() != 200 || c.getContentLengthLong() > 4 * 1024 * 1024) return null;
            try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted() || out.size() + n > 4 * 1024 * 1024) return null;
                    out.write(buffer, 0, n);
                }
                byte[] image = out.toByteArray();
                BitmapFactory.Options opt = new BitmapFactory.Options();
                opt.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(image, 0, image.length, opt);
                opt.inSampleSize = 1;
                while (opt.outWidth / opt.inSampleSize > 900 || opt.outHeight / opt.inSampleSize > 1200) opt.inSampleSize *= 2;
                opt.inJustDecodeBounds = false;
                return BitmapFactory.decodeByteArray(image, 0, image.length, opt);
            }
        } finally { c.disconnect(); }
    }

    void close() { pool.shutdownNow(); main.removeCallbacksAndMessages(null); cache.evictAll(); }
}
