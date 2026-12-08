package org.libretv.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.io.*;
import java.util.ArrayList;
import java.util.List;

public final class DownloadsActivity extends Activity {
    private Downloads library;
    private final List<Downloads.Entry> entries = new ArrayList<>();
    private ListView list;
    private BaseAdapter adapter;
    private String exportId;
    private final Runnable refresh = () -> {
        List<Downloads.Entry> latest = library.newest();
        if (!entries.equals(latest)) {
            entries.clear();
            entries.addAll(latest);
            adapter.notifyDataSetChanged();
            return;
        }
        // A progress tick must not interrupt a touch on another row.
        for (int i = 0; i < list.getChildCount(); i++) {
            DownloadRow row = (DownloadRow)list.getChildAt(i);
            if (row.bound != null) row.bind(row.bound);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        library = Downloads.get(this);
        library.recoverQueue();
        if (state != null) exportId = state.getString("exportId");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setOnApplyWindowInsetsListener((v, i) -> {
            v.setPadding(dp(16) + i.getSystemWindowInsetLeft(), i.getSystemWindowInsetTop() + dp(10),
                    dp(16) + i.getSystemWindowInsetRight(), i.getSystemWindowInsetBottom() + dp(8));
            return i.consumeSystemWindowInsets();
        });
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(Ui.icon(this, R.drawable.ic_back, "返回", this::finish), dp(46), dp(46));
        header.addView(Ui.text(this, "我的下载", 21, Ui.INK, true));
        root.addView(header);
        Switch proxy = new Switch(this);
        proxy.setText("经服务器中转下载");
        proxy.setTextColor(Ui.INK);
        proxy.setMinHeight(dp(52));
        proxy.setChecked(library.settings.getBoolean("proxy", false));
        proxy.setOnCheckedChangeListener((b, on) -> library.settings.edit().putBoolean("proxy", on).apply());
        root.addView(proxy);
        TextView empty = Ui.text(this, "暂无下载。在选集页或播放器中点下载即可保存剧集。", 15, Ui.MUTED, false);
        empty.setPadding(0, dp(24), 0, 0);
        root.addView(empty);
        list = new ListView(this);
        list.setItemsCanFocus(true);
        list.setDivider(null);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setEmptyView(empty);
        adapter = new BaseAdapter() {
            public int getCount() { return entries.size(); }
            public Downloads.Entry getItem(int i) { return entries.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View old, ViewGroup parent) {
                DownloadRow row = old == null ? new DownloadRow() : (DownloadRow)old;
                row.bind(getItem(i));
                return row;
            }
        };
        list.setAdapter(adapter);
        setContentView(root);
    }

    private int dp(int n) { return Ui.dp(this, n); }
    private final class DownloadRow extends LinearLayout {
        private final TextView title, status;
        private final ProgressBar progress;
        private final LinearLayout actions;
        private Downloads.Entry bound;
        private String boundStatus;
        DownloadRow() {
            super(DownloadsActivity.this);
            Context ctx = getContext();
            setOrientation(VERTICAL);
            setPadding(0, dp(8), 0, dp(5));
            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(VERTICAL);
            card.setPadding(dp(14), dp(14), dp(14), dp(10));
            card.setBackground(Ui.box(ctx, Ui.SURFACE, 12));
            addView(card);
            title = Ui.text(ctx, "", 16, Ui.INK, true);
            card.addView(title);
            status = Ui.text(ctx, "", 13, Ui.MUTED, false);
            status.setPadding(0, dp(6), 0, dp(6));
            card.addView(status);
            progress = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
            card.addView(progress, -1, dp(5));
            actions = new LinearLayout(ctx);
            actions.setPadding(0, dp(5), 0, 0);
            card.addView(actions);
        }
        void action(String title, Runnable tap) {
            actions.addView(Ui.chip(getContext(), title, false, tap));
        }
        void bind(Downloads.Entry e) {
            title.setText(e.title);
            boolean rebuild = bound != e || !e.status.equals(boundStatus);
            bound = e;
            boundStatus = e.status;
            if (rebuild) actions.removeAllViews();
            String label;
            boolean running = e.status.equals(Downloads.RUNNING);
            switch (e.status) {
                case Downloads.QUEUED:
                case Downloads.RUNNING:
                    label = running ? "下载中" : "等待下载";
                    if (rebuild && running) action("边下边播", () -> play(e));
                    if (rebuild) action("暂停", () -> library.pause(e));
                    break;
                case Downloads.PAUSED:
                    label = "已暂停";
                    if (rebuild) action("继续", () -> library.resume(DownloadsActivity.this, e));
                    break;
                case Downloads.DONE:
                    label = "已保存";
                    if (rebuild) action("播放", () -> play(e));
                    if (rebuild) action("另存到…", () -> export(e));
                    break;
                case Downloads.REMOVING: label = "正在移除"; break;
                default:
                    label = "下载失败" + (e.error.isEmpty() ? "" : " · " + e.error);
                    if (rebuild) action("重试", () -> library.resume(DownloadsActivity.this, e));
            }
            String value = Downloads.progress(e);
            status.setText(label + (value.isEmpty() ? "" : " · " + value));
            progress.setVisibility(running ? View.VISIBLE : View.GONE);
            progress.setIndeterminate(e.total <= 0);
            if (e.total > 0) progress.setProgress((int)(100.0 * e.current / e.total));
            if (rebuild && !e.status.equals(Downloads.REMOVING)) action("移除", () ->
                    new AlertDialog.Builder(DownloadsActivity.this).setTitle("移除《" + e.title + "》？")
                            .setMessage("将删除应用内的任务和本地视频。")
                            .setNegativeButton("取消", null).setPositiveButton("移除", (d, w) -> library.remove(e)).show());
        }
    }

    private void play(Downloads.Entry e) {
        if (!e.status.equals(Downloads.RUNNING) && library.file(e) == null) { missing(e); return; }
        startActivity(new Intent(this, PlayerActivity.class).putExtra("downloadId", e.id)
                .putExtra("origin", e.site).putExtra("url", e.url).putExtra("downloadTitle", e.title).putExtra("title", e.title).putExtra("progressKey", e.key));
    }

    private void missing(Downloads.Entry e) {
        new AlertDialog.Builder(this).setMessage("本地视频已丢失，重新下载本集？").setNegativeButton("取消", null)
                .setPositiveButton("重新下载", (d, w) -> library.resume(DownloadsActivity.this, e)).show();
    }

    private void export(Downloads.Entry e) {
        File file = library.file(e);
        if (file == null) { missing(e); return; }
        boolean mp4 = e.filename.endsWith(".mp4");
        String safeName = e.title.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]", "_").trim();
        if (safeName.length() > 100) safeName = safeName.substring(0, 100);
        Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mp4 ? "video/mp4" : "video/mp2t")
                .putExtra(Intent.EXTRA_TITLE, (safeName.isEmpty() ? "LibreTV" : safeName) + (mp4 ? ".mp4" : ".ts"));
        exportId = e.id;
        try { startActivityForResult(pick, 3); }
        catch (android.content.ActivityNotFoundException ex) { message("系统文件选择器不可用"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != 3) return;
        Downloads.Entry e = library.get(exportId);
        exportId = null;
        if (result != RESULT_OK || data == null || data.getData() == null || e == null) return;
        File file = library.file(e);
        if (file == null) { missing(e); return; }
        Uri destination = data.getData();
        Context app = getApplicationContext();
        message("正在另存视频…");
        new Thread(() -> {
            String resultText;
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = app.getContentResolver().openOutputStream(destination, "wt")) {
                if (out == null) throw new IOException("无法打开目标文件");
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                resultText = "视频已另存";
            } catch (Exception ex) { resultText = "另存失败：" + ex.getMessage(); }
            final String text = resultText;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
        }, "LibreTV-export").start();
    }

    private void message(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putString("exportId", exportId); }
    @Override protected void onStart() { super.onStart(); library.listeners.add(refresh); refresh.run(); }
    @Override protected void onStop() { library.listeners.remove(refresh); super.onStop(); }
}
