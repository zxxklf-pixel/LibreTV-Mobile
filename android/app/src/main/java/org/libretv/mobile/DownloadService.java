package org.libretv.mobile;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;

public final class DownloadService extends Service {
    private static final String CHANNEL = "episode_downloads";
    private static final int NOTICE = 110;
    private Notification.Builder notice;
    private Downloads library;
    private long lastShown;

    @Override public void onCreate() {
        super.onCreate();
        library = Downloads.get(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "剧集下载", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, DownloadsActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        notice = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open).setContentTitle("正在准备下载");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTICE, notice.build());
        } catch (IllegalStateException | SecurityException e) {
            library.startFailed();
            stopSelf();
            return START_NOT_STICKY;
        }
        library.attach(this);
        return START_STICKY;
    }

    void show(Downloads.Entry entry) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastShown < 1000 && entry.total > 0 && entry.current < entry.total) return;
        lastShown = now;
        notice.setContentTitle(entry.title).setContentText(library.runningCount() + " 集下载中  " + Downloads.progress(entry))
                .setProgress(100, entry.total <= 0 ? 0 : (int)(100.0 * entry.current / entry.total), entry.total <= 0);
        getSystemService(NotificationManager.class).notify(NOTICE, notice.build());
    }

    @Override public void onTimeout(int startId, int fgsType) { library.detach(this); stopSelf(); }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        library.detach(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
