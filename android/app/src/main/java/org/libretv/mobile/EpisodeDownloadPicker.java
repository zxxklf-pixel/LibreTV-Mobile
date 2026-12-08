package org.libretv.mobile;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class EpisodeDownloadPicker extends LinearLayout {
    private final Downloads queue;
    private final String origin;
    private final List<PlayerPlaylist.Episode> episodes;
    private final PlayerPlaylist.Episode current;
    private final Runnable close;
    private final Set<String> selected = new HashSet<>();
    private final Map<String,String> states = new HashMap<>();
    private final Runnable changed = this::loadStates;
    private final TextView selectAll, confirm;
    private final BaseAdapter adapter = new Cells();

    EpisodeDownloadPicker(Context context, Downloads queue, String origin,
                          List<PlayerPlaylist.Episode> episodes, PlayerPlaylist.Episode current, Runnable close) {
        super(context);
        this.queue = queue;
        this.origin = origin;
        this.episodes = episodes;
        this.current = current;
        this.close = close;
        setOrientation(VERTICAL);
        setPadding(dp(12), dp(8), dp(12), dp(8));
        setBackground(Ui.box(context, Ui.BG, 14));

        LinearLayout head = new LinearLayout(context);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(context, "下载选集", 18, Ui.INK, true), new LayoutParams(0, -2, 1));
        head.addView(Ui.chip(context, "关闭", false, close));
        addView(head);
        GridView grid = new GridView(context);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(80));
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(dp(6));
        grid.setPadding(0, dp(8), 0, dp(8));
        grid.setClipToPadding(false);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, cell, position, id) -> {
            PlayerPlaylist.Episode e = episodes.get(position);
            if (!state(e).isEmpty()) return;
            if (!selected.add(e.key)) selected.remove(e.key);
            refresh();
        });
        addView(grid, new LayoutParams(-1, 0, 1));

        LinearLayout footer = new LinearLayout(context);
        selectAll = Ui.chip(context, "全选", false, () -> {
            boolean clear = !selected.isEmpty() && selected.size() == availableCount();
            selected.clear();
            if (!clear) for (PlayerPlaylist.Episode e : episodes) {
                if (state(e).isEmpty()) selected.add(e.key);
            }
            refresh();
        });
        footer.addView(selectAll);
        footer.addView(new View(context), new LayoutParams(0, 1, 1));
        confirm = Ui.chip(context, "", true, this::submit);
        footer.addView(confirm);
        addView(footer);
        loadStates();
        refresh();
        grid.setSelection(Math.max(0, episodes.indexOf(current)));
    }

    private int dp(int value) { return Ui.dp(getContext(), value); }

    private String state(PlayerPlaylist.Episode e) {
        if (e.url == null || e.url.isEmpty()) return "无片源";
        return states.getOrDefault(e.key, "");
    }

    private String taskState(Downloads.Entry task) {
        if (Downloads.DONE.equals(task.status) && queue.file(task) != null) return "已下载";
        if (Downloads.RUNNING.equals(task.status)) return "下载中";
        if (Downloads.QUEUED.equals(task.status)) return "已排队";
        return "";
    }

    private void loadStates() {
        Map<String,String> next = new HashMap<>();
        for (Downloads.Entry task : queue.newest()) {
            if (!origin.equals(task.site)) continue;
            String state = taskState(task);
            if (!state.isEmpty()) next.put(task.key, state);
        }
        if (!states.equals(next)) {
            states.clear();
            states.putAll(next);
            selected.removeAll(states.keySet());
            refresh();
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        queue.listeners.add(changed);
        loadStates();
    }

    @Override protected void onDetachedFromWindow() {
        queue.listeners.remove(changed);
        super.onDetachedFromWindow();
    }

    private int availableCount() {
        int count = 0;
        for (PlayerPlaylist.Episode e : episodes) if (state(e).isEmpty()) count++;
        return count;
    }

    private void refresh() {
        int count = availableCount();
        confirm.setText("下载（" + selected.size() + "）");
        confirm.setEnabled(!selected.isEmpty());
        confirm.setAlpha(selected.isEmpty() ? .45f : 1f);
        selectAll.setEnabled(count > 0);
        selectAll.setText(count > 0 && selected.size() == count ? "清空选择" : "全选");
        adapter.notifyDataSetChanged();
    }

    private void submit() {
        int added = 0;
        for (PlayerPlaylist.Episode e : episodes) {
            if (selected.contains(e.key) && state(e).isEmpty()
                    && queue.queue(origin, e.key, e.url, e.filename) != null) added++;
        }
        if (added > 0 && !queue.startQueue((android.app.Activity)getContext())) { close.run(); return; }
        Toast.makeText(getContext(), added > 0 ? "已加入 " + added + " 集" : "所选剧集已有下载任务", Toast.LENGTH_SHORT).show();
        close.run();
    }

    private final class Cells extends BaseAdapter {
        public int getCount() { return episodes.size(); }
        public PlayerPlaylist.Episode getItem(int position) { return episodes.get(position); }
        public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return state(getItem(position)).isEmpty(); }
        public View getView(int position, View recycled, ViewGroup parent) {
            PlayerPlaylist.Episode e = getItem(position);
            boolean on = selected.contains(e.key);
            String status = state(e);
            String label = "第 " + e.number + " 集";
            String detail = e == current ? "当前播放" : "";
            if (!status.isEmpty()) detail += (detail.isEmpty() ? "" : " · ") + status;
            TextView cell = recycled == null ? Ui.text(getContext(), "", 14, Ui.INK, false) : (TextView)recycled;
            cell.setGravity(Gravity.CENTER);
            cell.setMinHeight(dp(52));
            cell.setText((on ? "✓ " : "") + label + (detail.isEmpty() ? "" : "\n" + detail));
            cell.setTextColor(on ? Ui.BG : status.isEmpty() ? Ui.INK : Ui.MUTED);
            cell.setContentDescription(label + (detail.isEmpty() ? "" : "，" + detail) + (on ? "，已选中" : ""));
            cell.setBackground(Ui.box(getContext(), on ? Ui.ACCENT : Ui.SURFACE, 10));
            return cell;
        }
    }
}
