package org.libretv.mobile;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

final class FilmResults extends BaseAdapter {
    private final Context context;
    private final List<FilmGroup> films;
    private final LibreApi.Catalog catalog;
    private final PosterLoader posters;
    private final VodProbes probes;
    private final BiConsumer<FilmGroup, JSONObject> open;

    FilmResults(Context context, List<FilmGroup> films, LibreApi.Catalog catalog, PosterLoader posters,
                VodProbes probes, BiConsumer<FilmGroup, JSONObject> open) {
        this.context = context;
        this.films = films;
        this.catalog = catalog;
        this.posters = posters;
        this.probes = probes;
        this.open = open;
    }

    public int getCount() { return films.size(); }
    public FilmGroup getItem(int index) { return films.get(index); }
    public long getItemId(int index) { return index; }
    private int dp(int n) { return Ui.dp(context, n); }
    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private class Card extends LinearLayout {
        final LinearLayout header, copy, variants;
        final ImageView cover;
        final TextView badge, name, info, remarks, footer;
        Runnable deferred;

        Card() {
            super(context);
            setOrientation(VERTICAL);
            setPadding(0, dp(4), 0, dp(4));
            LinearLayout body = new LinearLayout(context);
            body.setOrientation(VERTICAL);
            body.setBackground(Ui.box(context, Ui.SURFACE, 14));
            body.setClipToOutline(true);
            addView(body, -1, -2);
            header = new LinearLayout(context);
            header.setGravity(Gravity.CENTER_VERTICAL);
            Ui.action(header, Ui.SURFACE, 14);
            header.setFocusable(true);
            body.addView(header, -1, -2);
            FrameLayout art = new FrameLayout(context);
            header.addView(art, dp(94), dp(141));
            cover = new ImageView(context);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundColor(Ui.LINE);
            art.addView(cover, -1, -1);
            badge = Ui.text(context, "", 11, Ui.ACCENT, true);
            badge.setPadding(dp(7), dp(3), dp(7), dp(3));
            badge.setBackground(Ui.box(context, 0xda10171b, 6));
            FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
            corner.setMargins(dp(5), dp(5), dp(5), 0);
            art.addView(badge, corner);
            copy = new LinearLayout(context);
            copy.setOrientation(VERTICAL);
            copy.setPadding(dp(12), dp(8), dp(10), dp(8));
            header.addView(copy, weight());
            name = Ui.text(context, "", 17, Ui.INK, true);
            Ui.truncate(name, 2);
            copy.addView(name);
            info = Ui.text(context, "", 12, 0xffcab4ed, false);
            info.setPadding(0, dp(5), 0, 0);
            copy.addView(info);
            remarks = Ui.text(context, "", 13, Ui.MUTED, false);
            remarks.setPadding(0, dp(5), 0, dp(6));
            Ui.truncate(remarks, 1);
            copy.addView(remarks);
            footer = Ui.text(context, "", 13, Ui.ACCENT, true);
            Ui.truncate(footer, 2);
            copy.addView(footer);
            variants = new LinearLayout(context);
            variants.setOrientation(VERTICAL);
            variants.setPadding(dp(10), 0, dp(10), dp(8));
            body.addView(variants, -1, -2);
        }
    }

    public View getView(int index, View recycled, ViewGroup parent) {
        FilmGroup film = getItem(index);
        Card card = recycled == null ? new Card() : (Card)recycled;
        if (card.deferred != null) card.removeCallbacks(card.deferred);
        posters.bind(card.cover, film.first("pic"));
        card.name.setText(film.title);
        card.info.setText(join(film.first("typeName"), film.year));
        card.remarks.setText(film.remarks.isEmpty() ? "暂无介绍" : film.remarks);
        int n = film.items.size();
        boolean multi = n > 1;
        card.badge.setVisibility(multi ? View.VISIBLE : View.GONE);
        card.badge.setText(n + " 源");
        JSONObject first = film.items.get(0);
        String best = "";
        int bestHeight = 0;
        if (multi) for (JSONObject hit : film.items) {
            int h = height(hit);
            if (h > bestHeight) {
                bestHeight = h;
                best = "最高 " + probes.sample(VodProbes.qualityKey(catalog.sourceFor(hit), hit)).quality();
            }
        }
        card.footer.setText(multi ? join(n + " 个来源", best) + (film.expanded ? "   收起 ▴" : "   展开 ▾") : singleLabel(first));
        card.header.setOnClickListener(v -> {
            if (!multi) { open.accept(film, first); return; }
            film.expanded = !film.expanded;
            notifyDataSetChanged();
        });
        card.variants.removeAllViews();
        card.variants.setVisibility(film.expanded ? View.VISIBLE : View.GONE);
        if (film.expanded) {
            fillSources(card.variants, film);
        } else if (!multi) {
            card.deferred = () -> {
                if (card.isShown() && card.getParent() == parent) probe(first);
            };
            card.postDelayed(card.deferred, 500);
        }
        return card;
    }

    private void probe(JSONObject hit) {
        JSONObject source = catalog.sourceFor(hit);
        if (source == null) return;
        probes.latency(source, false);
        probes.quality(source, hit);
    }

    private String singleLabel(JSONObject hit) {
        JSONObject source = catalog.sourceFor(hit);
        if (source == null) return hit.optString("sourceName");
        VodProbes.Sample quality = probes.sample(VodProbes.qualityKey(source, hit));
        VodProbes.Sample latency = probes.sample(VodProbes.latencyKey(source));
        return join(source.optString("name"), latency == null ? "延迟待测" : latency.latency(),
                quality == null ? "" : quality.quality());
    }

    private static String join(String... fields) {
        List<String> parts = new ArrayList<>();
        for (String part : fields) if (!part.isEmpty()) parts.add(part);
        return TextUtils.join(" · ", parts);
    }

    private int height(JSONObject item) {
        JSONObject src = catalog.sourceFor(item);
        VodProbes.Sample s = src == null ? null : probes.sample(VodProbes.qualityKey(src, item));
        return s == null ? 0 : s.data.optInt("height");
    }

    private void fillSources(LinearLayout panel, FilmGroup film) {
        panel.removeAllViews();
        TextView heading = Ui.text(context, join("选择来源", film.commonRemark.isEmpty() ? "" : "均 " + film.commonRemark, "接口延迟"), 13, Ui.MUTED, true);
        heading.setPadding(0, dp(10), 0, dp(4));
        panel.addView(heading);
        List<JSONObject> sorted = new ArrayList<>(film.items);
        sorted.sort((a, b) -> Integer.compare(height(b), height(a)));
        for (JSONObject hit : sorted) {
            JSONObject source = catalog.sourceFor(hit);
            if (source == null) continue;
            probe(hit);
            LinearLayout row = new LinearLayout(context);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(9), 0, dp(8), 0);
            row.setMinimumHeight(dp(54));
            Ui.action(row, Ui.BG, 9);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(4);
            panel.addView(row, lp);
            LinearLayout copy = new LinearLayout(context);
            copy.setOrientation(LinearLayout.VERTICAL);
            row.addView(copy, weight());
            TextView title = Ui.text(context, source.optString("name"), 15, Ui.INK, true);
            Ui.truncate(title, 2);
            copy.addView(title);
            VodProbes.Sample q = probes.sample(VodProbes.qualityKey(source, hit));
            TextView meta = Ui.text(context, join(q == null ? "画质探测中…" : q.quality(), film.commonRemark.isEmpty() ? FilmGroup.compactRemark(hit) : ""), 12, Ui.MUTED, false);
            Ui.truncate(meta, 1);
            copy.addView(meta);
            String key = VodProbes.latencyKey(source);
            VodProbes.Sample speed = probes.sample(key);
            boolean testing = probes.busy(key);
            String metric = testing ? "测速中…" : speed == null ? "延迟待测" : speed.latency();
            TextView delay = Ui.text(context, metric, 13, testing || speed == null ? Ui.MUTED : speed.latencyColor(), false);
            delay.setTypeface(Typeface.MONOSPACE);
            row.addView(delay);
            if (!testing && speed != null && !speed.data.optBoolean("ok")) {
                delay.setText(metric + " · 重测");
                delay.setMinHeight(dp(48));
                delay.setOnClickListener(v -> {
                    probes.latency(source, true);
                    delay.setText("测速中…");
                    delay.setOnClickListener(null);
                });
            }
            TextView chevron = Ui.text(context, "  ›", 18, Ui.ACCENT, true);
            row.addView(chevron);
            row.setFocusable(true);
            row.setContentDescription(join(source.optString("name"), "接口延迟 " + metric, meta.getText().toString(), "选择此源"));
            row.setOnClickListener(v -> open.accept(film, hit));
        }
    }
}
