package org.libretv.mobile;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.Window;
import android.widget.*;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

final class SwitchSheet {
    final Dialog dialog;
    final ScrollView content;
    private final Activity activity;
    private final FilmGroup film;
    private final JSONObject current;
    private final LibreApi.Catalog catalog;
    private final VodProbes probes;
    private final PosterLoader posters;
    private final TextView status, sourceTitle, measurements, switchButton, retest;
    private final ImageView poster;
    private final LinearLayout tabs;
    private final HorizontalScrollView tabBar;
    private JSONObject selected;

    SwitchSheet(Activity activity, FilmGroup film, JSONObject current, LibreApi.Catalog catalog,
                VodProbes probes, PosterLoader posters, Consumer<JSONObject> choose) {
        this(activity, film, current, catalog, probes, posters, choose, null);
    }

    SwitchSheet(Activity activity, FilmGroup film, JSONObject current, LibreApi.Catalog catalog,
                VodProbes probes, PosterLoader posters, Consumer<JSONObject> choose, Runnable closePanel) {
        this.activity = activity;
        this.film = film;
        this.current = current;
        this.catalog = catalog;
        this.probes = probes;
        this.posters = posters;
        dialog = closePanel == null ? new Dialog(activity) : null;
        if (dialog != null) dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Runnable close = dialog == null ? closePanel : dialog::dismiss;
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(18));
        root.setBackground(Ui.box(activity, Ui.BG, 18));
        LinearLayout heading = row();
        root.addView(heading);
        TextView title = Ui.text(activity, film.title, 20, Ui.INK, true);
        Ui.truncate(title, 2);
        heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        heading.addView(Ui.chip(activity, "关闭", false, close));
        status = Ui.text(activity, "", 13, Ui.MUTED, false);
        status.setPadding(0, dp(3), 0, dp(10));
        root.addView(status);
        tabBar = new HorizontalScrollView(activity);
        tabs = row();
        tabBar.addView(tabs);
        root.addView(tabBar);
        LinearLayout card = row();
        card.setBackground(Ui.box(activity, Ui.SURFACE, 12));
        card.setPadding(dp(10), dp(12), dp(10), dp(12));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-1, -2);
        gap.topMargin = dp(9);
        root.addView(card, gap);
        poster = new ImageView(activity);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.setBackground(Ui.box(activity, Ui.LINE, 7));
        poster.setClipToOutline(true);
        card.addView(poster, dp(68), dp(102));
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(12), 0, 0, 0);
        card.addView(body, new LinearLayout.LayoutParams(0, -2, 1));
        sourceTitle = Ui.text(activity, "", 16, Ui.INK, true);
        body.addView(sourceTitle);
        measurements = Ui.text(activity, "", 13, Ui.MUTED, false);
        measurements.setPadding(0, dp(6), 0, dp(6));
        body.addView(measurements);
        LinearLayout actions = row();
        body.addView(actions);
        switchButton = Ui.chip(activity, "切换到此源", true, () -> { close.run(); choose.accept(shown); });
        actions.addView(switchButton);
        retest = Ui.chip(activity, "重测", false, () -> {
            probes.detail(catalog.sourceFor(shown), shown, true);
            refresh();
        });
        actions.addView(retest);
        // Remain scrollable in landscape and when the user selects large system fonts.
        content = new ScrollView(activity);
        content.addView(root);
        if (dialog != null) {
            dialog.setContentView(content);
            Window window = dialog.getWindow();
            window.setGravity(Gravity.BOTTOM);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(-1, -2);
        }
        for (JSONObject hit : film.items) {
            JSONObject source = catalog.sourceFor(hit);
            if (source != null) {
                probes.detail(source, hit, false);
                probes.quality(source, hit);
            }
        }
        refresh();
    }

    private int dp(int n) { return Ui.dp(activity, n); }
    private LinearLayout row() {
        LinearLayout r = new LinearLayout(activity);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }
    private VodProbes.Sample detail(JSONObject hit) { return probes.sample(VodProbes.detailKey(catalog.sourceFor(hit), hit)); }
    private long speed(JSONObject hit) {
        VodProbes.Sample sample = detail(hit);
        return sample == null || !sample.data.optBoolean("ok") ? Long.MAX_VALUE : sample.data.optLong("ms", Long.MAX_VALUE);
    }

    void refresh() {
        List<JSONObject> sorted = new ArrayList<>();
        for (JSONObject hit : film.items) if (catalog.sourceFor(hit) != null) sorted.add(hit);
        sorted.sort(Comparator.<JSONObject>comparingInt(h -> h == current ? 0 : 1).thenComparingLong(this::speed));
        if (sorted.isEmpty()) return;
        JSONObject active = selected;
        if (active == null) active = sorted.stream().filter(h -> h != current).findFirst().orElse(sorted.get(0));
        int usable = 0, pending = 0;
        tabs.removeAllViews();
        for (JSONObject hit : sorted) {
            JSONObject src = catalog.sourceFor(hit);
            VodProbes.Sample sample = detail(hit);
            boolean testing = probes.busy(VodProbes.detailKey(src, hit));
            String metric = testing ? "测速中…" : sample == null ? "待测" : sample.latency();
            if (testing) pending++;
            if (sample != null && sample.data.optInt("episodes") > 0) usable++;
            TextView tab = Ui.chip(activity, src.optString("name") + (hit == current ? " · 当前" : "") + " · " + metric, hit == active,
                    () -> { selected = hit; refresh(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dp(5);
            tabs.addView(tab, lp);
            if (hit == active && shown != active) tab.post(() -> tabBar.smoothScrollTo(tab.getLeft() - (tabBar.getWidth() - tab.getWidth()) / 2, 0));
        }
        shown = active;
        status.setText("共 " + sorted.size() + " 个来源 · " + usable + " 个可用" + (pending > 0 ? " · 正在测速 " + pending + " 个" : ""));
        JSONObject src = catalog.sourceFor(active);
        VodProbes.Sample quality = probes.sample(VodProbes.qualityKey(src, active));
        VodProbes.Sample sample = detail(active);
        posters.bind(poster, FilmGroup.value(active, "pic"));
        sourceTitle.setText(src.optString("name") + (quality == null ? "" : " · " + quality.quality()));
        boolean busy = probes.busy(VodProbes.detailKey(src, active));
        boolean ok = sample != null && sample.data.optBoolean("ok");
        String metric = busy ? "测速中…" : sample == null ? "待测" : sample.latency();
        measurements.setText("详情接口延迟  " + metric + (ok ? "  ·  " + sample.data.optInt("episodes") + " 集" : ""));
        switchButton.setText(active == current ? "当前来源" : "切换到此源");
        switchButton.setEnabled(active != current && ok && sample.data.optInt("episodes") > 0);
        switchButton.setAlpha(switchButton.isEnabled() ? 1f : .55f);
        retest.setVisibility(busy || ok ? android.view.View.GONE : android.view.View.VISIBLE);
    }

    // The default may move as faster sources finish. Explicit selection always follows the same hit.
    private JSONObject shown;
}
