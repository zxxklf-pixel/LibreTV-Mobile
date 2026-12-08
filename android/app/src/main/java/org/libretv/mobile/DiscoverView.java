package org.libretv.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;

final class DiscoverView extends LinearLayout {
    private final Activity activity;
    private final DiscoveryFeed feed;
    private final LibreApi api;
    private final PosterLoader posters;
    private final ExecutorService io;
    private final Consumer<String> search;
    private final Runnable signIn;
    private final ListView list;
    private final LinearLayout header, footer;
    private final Rows rows = new Rows();
    private int columns = 3, generation;
    private boolean busy, expired, closed, scrollRequested;
    private final Runnable checkPage = this::loadNearEnd;
    private String error = "";
    private Future<?> job;

    DiscoverView(Activity activity, DiscoveryFeed feed, LibreApi api, PosterLoader posters,
                 ExecutorService io, Consumer<String> search, Runnable signIn) {
        super(activity);
        this.activity = activity;
        this.feed = feed;
        this.api = api;
        this.posters = posters;
        this.io = io;
        this.search = search;
        this.signIn = signIn;
        setOrientation(VERTICAL);
        list = new ListView(activity);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setVerticalScrollBarEnabled(false);
        list.setItemsCanFocus(true);
        header = column();
        footer = column();
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(12), 0, dp(20));
        list.addHeaderView(header, null, false);
        list.addFooterView(footer, null, false);
        list.setAdapter(rows);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int state) {
                if (state == SCROLL_STATE_TOUCH_SCROLL) {
                    scrollRequested = true;
                    schedulePageCheck();
                }
            }
            @Override public void onScroll(AbsListView v, int first, int visible, int total) {
                if (visible > 0 && first + visible >= total - 2) schedulePageCheck();
            }
        });
        list.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int fit = Math.max(2, Math.min(6, (r - l + dp(10)) / dp(116)));
            if (fit != columns) { columns = fit; list.post(rows::notifyDataSetChanged); }
        });
        addView(list, -1, -1);
        drawHeader();
        if (feed.loaded) {
            drawFooter();
            list.setSelectionFromTop(feed.firstVisible, feed.top);
        } else fetch();
    }

    private int dp(int value) { return Ui.dp(activity, value); }
    private LinearLayout column() {
        LinearLayout v = new LinearLayout(activity); v.setOrientation(VERTICAL); return v;
    }
    private TextView text(String s, int size, int color, boolean bold) {
        return Ui.text(activity, s, size, color, bold);
    }

    private void schedulePageCheck() {
        list.removeCallbacks(checkPage);
        list.postOnAnimation(checkPage);
    }

    private void loadNearEnd() {
        if (closed || busy || !feed.loaded || !feed.more || !error.isEmpty() || list.getChildCount() == 0) return;
        if (list.getLastVisiblePosition() < list.getCount() - 3) return;
        // Several pages can overlap at the transition from recommendations to the library.
        // After three pages with no new films, wait for another scroll before trying again.
        if (feed.repeated >= 3 && !scrollRequested) return;
        scrollRequested = false;
        fetch();
    }

    private void fetch() {
        if (closed || busy || !feed.more) return;
        busy = true;
        error = "";
        String path = feed.path();
        int token = ++generation;
        drawFooter();
        job = io.submit(() -> {
            try {
                JSONObject response = api.request(path, null);
                activity.runOnUiThread(() -> {
                    if (token != generation) return;
                    busy = false;
                    boolean rebuild = !feed.loaded || feed.items.isEmpty();
                    try { feed.accept(response); }
                    catch (Exception e) { error = "推荐数据格式异常"; }
                    if (rebuild) drawHeader();
                    rows.notifyDataSetChanged();
                    drawFooter();
                    schedulePageCheck();
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (token != generation) return;
                    busy = false;
                    int code = e instanceof LibreApi.HttpError ? ((LibreApi.HttpError)e).status : 0;
                    if (code == 401) { signIn.run(); return; }
                    expired = code == 410;
                    error = expired ? "这页推荐已过期" : "推荐暂时无法加载";
                    if (feed.isTmdb() && e instanceof LibreApi.HttpError) {
                        error = code == 404 ? "服务器尚未启用 TMDB 推荐" : e.getMessage();
                    }
                    drawFooter();
                });
            }
        });
    }

    private void cancel() {
        ++generation;
        list.removeCallbacks(checkPage);
        if (job != null) job.cancel(true);
        busy = false;
        scrollRequested = false;
    }

    void leave() {
        closed = true;
        feed.firstVisible = list.getFirstVisiblePosition();
        View first = list.getChildAt(0);
        feed.top = first == null ? 0 : first.getTop();
        cancel();
    }

    private void select(String channel, String page, String filter) {
        cancel();
        expired = false;
        feed.select(channel, page, filter);
        drawHeader();
        rows.notifyDataSetChanged();
        list.setSelection(0);
        fetch();
    }

    private LinearLayout strip() {
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(row);
        header.addView(scroll, -1, -2);
        return row;
    }

    private void chip(LinearLayout strip, String title, boolean selected, boolean primary, Runnable tap) {
        TextView chip = Ui.chip(activity, title, selected, tap);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(primary ? 6 : 4);
        if (!primary) {
            chip.setTextColor(selected ? Ui.ACCENT : Ui.MUTED);
            Ui.action(chip, Color.TRANSPARENT, 10);
            chip.setTextSize(13);
            chip.setPadding(dp(8), dp(5), dp(8), dp(5));
        }
        strip.addView(chip, lp);
        if (selected) chip.post(() -> {
            HorizontalScrollView scroll = (HorizontalScrollView)strip.getParent();
            if (scroll != null) scroll.scrollTo(Math.max(0, chip.getLeft() - dp(16)), 0);
        });
    }

    private boolean heroVisible() { return (feed.isTmdb() || feed.selection.isEmpty()) && !feed.items.isEmpty(); }

    private void drawHeader() {
        header.removeAllViews();
        LinearLayout channels = strip();
        for (int i = 0; i < DiscoveryFeed.CHANNELS.length; i++) {
            String key = DiscoveryFeed.CHANNELS[i];
            chip(channels, DiscoveryFeed.NAMES[i], key.equals(feed.channel), true, () -> select(key, "", ""));
        }
        LinearLayout tags = strip();
        if (feed.isTmdb()) {
            chip(tags, "电影", feed.tmdbType().equals("movie"), false, () -> select(DiscoveryFeed.TMDB, "movie", feed.filter));
            chip(tags, "剧集", feed.tmdbType().equals("tv"), false, () -> select(DiscoveryFeed.TMDB, "tv", feed.filter));
            ImageView credit = new ImageView(activity);
            credit.setImageResource(R.drawable.tmdb_logo);
            credit.setPadding(dp(8), 0, dp(8), 0);
            credit.setScaleType(ImageView.ScaleType.FIT_CENTER);
            credit.setContentDescription("关于 TMDB 数据来源");
            credit.setFocusable(true);
            credit.setOnClickListener(v -> new AlertDialog.Builder(activity).setTitle("数据来源 · TMDB")
                    .setMessage("This product uses the TMDB API but is not endorsed or certified by TMDB.")
                    .setPositiveButton("关闭", null).show());
            tags.addView(credit, dp(76), dp(48));
            LinearLayout regions = strip();
            for (int i = 0; i < feed.regions.length(); i++) {
                JSONObject option = feed.regions.optJSONObject(i);
                if (option == null) continue;
                String id = option.optString("id");
                chip(regions, option.optString("name"), id.equals(feed.filter.isEmpty() ? "all" : feed.filter),
                        false, () -> select(DiscoveryFeed.TMDB, feed.tmdbType(), id));
            }
        } else {
            drawTencentFilters(tags);
        }
        if (heroVisible()) header.addView(hero(feed.items.get(0)), -1, -2);
        header.setPadding(0, 0, 0, dp(10));
    }

    private void drawTencentFilters(LinearLayout tags) {
        chip(tags, "推荐", feed.selection.isEmpty(), false, () -> select(feed.channel, "", ""));
        chip(tags, "全部片库", DiscoveryFeed.LIBRARY.equals(feed.selection) && feed.filter.isEmpty(),
                false, () -> select(feed.channel, DiscoveryFeed.LIBRARY, ""));
        for (int i = 0; i < feed.tags.length(); i++) {
            JSONObject tag = feed.tags.optJSONObject(i);
            if (tag == null) continue;
            String page = tag.optString("pageId"), filter = tag.optString("filterValue"), title = tag.optString("title");
            if (page.isEmpty() || title.isEmpty() || (DiscoveryFeed.LIBRARY.equals(page) && filter.isEmpty() && title.equals("全部片库"))) continue;
            chip(tags, title, page.equals(feed.selection) && filter.equals(feed.filter), false, () -> select(feed.channel, page, filter));
        }
        if (feed.groups.length() > 0) {
            TextView filters = Ui.chip(activity, "筛选条件", false, this::chooseGroup);
            filters.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_filter, 0, 0, 0);
            filters.setCompoundDrawablePadding(dp(6));
            StringBuilder selected = new StringBuilder();
            for (int i = 0; i < feed.groups.length(); i++) {
                String title = selectedTitle(feed.groups.optJSONObject(i));
                if (!title.isEmpty() && !title.startsWith("全部") && selected.length() < 32) {
                    if (selected.length() > 0) selected.append(" · ");
                    selected.append(title);
                }
            }
            if (selected.length() > 0) filters.setText("筛选 · " + selected);
            Ui.truncate(filters, 1);
            header.addView(filters, -2, -2);
        }
    }

    private static String selectedTitle(JSONObject group) {
        JSONArray opts = group == null ? null : group.optJSONArray("options");
        for (int i = 0; opts != null && i < opts.length(); i++) {
            JSONObject o = opts.optJSONObject(i);
            if (o != null && o.optBoolean("selected")) return o.optString("title");
        }
        return "";
    }

    private void chooseGroup() {
        String[] names = new String[feed.groups.length()];
        for (int i = 0; i < names.length; i++) {
            JSONObject g = feed.groups.optJSONObject(i);
            String selected = selectedTitle(g);
            names[i] = g.optString("name") + (selected.isEmpty() ? "" : " · " + selected);
        }
        new AlertDialog.Builder(activity).setTitle("片库筛选").setItems(names, (d, i) -> {
            JSONObject g = feed.groups.optJSONObject(i);
            JSONArray opts = g.optJSONArray("options");
            if (opts == null) return;
            String[] labels = new String[opts.length()];
            int checked = -1;
            for (int j = 0; j < labels.length; j++) {
                JSONObject opt = opts.optJSONObject(j);
                labels[j] = opt.optString("title");
                if (opt.optBoolean("selected")) checked = j;
            }
            new AlertDialog.Builder(activity).setTitle(g.optString("name")).setSingleChoiceItems(labels, checked, (dialog, which) -> {
                String filter = feed.changeFilter(g.optString("key"), opts.optJSONObject(which).optString("value"));
                dialog.dismiss();
                select(feed.channel, DiscoveryFeed.LIBRARY, filter);
            }).setNegativeButton("取消", null).show();
        }).setNegativeButton("关闭", null).show();
    }

    private LinearLayout hero(JSONObject item) {
        String title = item.optString("title");
        LinearLayout card = new LinearLayout(activity);
        card.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff263d36, 0xff20302f, 0xff19252b});
        bg.setCornerRadius(dp(18));
        card.setBackground(bg);
        card.setClipToOutline(true);
        card.setPadding(dp(10), dp(10), dp(14), dp(10));
        ImageView image = image();
        card.addView(image, dp(96), dp(136));
        posters.bind(image, item.optString("pic"));
        LinearLayout copy = column();
        copy.setPadding(dp(16), 0, 0, 0);
        card.addView(copy, new LayoutParams(0, -2, 1));
        TextView name = text(title, 23, Ui.INK, true);
        Ui.truncate(name, 2);
        copy.addView(name);
        String remark = item.optString("remark");
        if (!remark.isEmpty()) {
            TextView meta = text(remark, 13, Ui.MUTED, false);
            Ui.truncate(meta, 1); meta.setPadding(0, dp(6), 0, 0); copy.addView(meta);
        }
        TextView open = text("搜索片源  ›", 14, Ui.ACCENT, true);
        open.setPadding(0, dp(14), 0, 0);
        copy.addView(open);
        card.setContentDescription("搜索《" + title + "》的播放源");
        card.setFocusable(true);
        card.setOnClickListener(v -> search.accept(title));
        return card;
    }

    private void drawFooter() {
        footer.removeAllViews();
        if (busy) {
            ProgressBar spinner = new ProgressBar(activity);
            spinner.setContentDescription("正在加载推荐");
            footer.addView(spinner, dp(26), dp(26));
        } else if (!error.isEmpty()) {
            footer.addView(text(error, 14, Ui.MUTED, false));
            footer.addView(Ui.chip(activity, expired ? "重新加载" : "重试", false, () -> {
                if (expired) select(feed.channel, feed.selection, feed.filter);
                else fetch();
            }));
        } else if (!feed.more && feed.items.isEmpty()) {
            footer.addView(text("当前筛选暂无影片", 15, Ui.MUTED, false));
        }
    }

    private ImageView image() {
        ImageView img = new ImageView(activity);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackground(Ui.box(activity, Ui.SURFACE, 10));
        img.setClipToOutline(true);
        return img;
    }

    private final class Card extends LinearLayout {
        final ImageView poster = image();
        final TextView name = text("", 14, Ui.INK, true);
        final TextView hint = text("", 11, Color.WHITE, false);
        final TextView placeholder = text("", 13, Ui.MUTED, false);

        Card() {
            super(activity);
            setOrientation(VERTICAL);
            FrameLayout art = new FrameLayout(activity) {
                @Override protected void onMeasure(int width, int height) {
                    int h = Math.round(MeasureSpec.getSize(width) * 1.43f);
                    super.onMeasure(width, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                }
            };
            art.setBackground(Ui.box(activity, Ui.SURFACE, 10));
            art.setClipToOutline(true);
            addView(art, -1, -2);
            placeholder.setGravity(Gravity.CENTER);
            placeholder.setPadding(dp(6), 0, dp(6), 0);
            Ui.truncate(placeholder, 2);
            art.addView(placeholder, -1, -1);
            poster.setBackgroundColor(Color.TRANSPARENT);
            art.addView(poster, -1, -1);
            hint.setPadding(dp(5), dp(12), dp(5), dp(4));
            hint.setGravity(Gravity.RIGHT);
            hint.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0xba000000}));
            Ui.truncate(hint, 1);
            art.addView(hint, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
            name.setPadding(0, dp(6), 0, dp(2));
            Ui.truncate(name, 1);
            addView(name);
            setFocusable(true);
        }

        void bind(JSONObject item) {
            String title = item.optString("title");
            name.setText(title);
            placeholder.setText(title);
            hint.setText(item.optString("remark"));
            hint.setVisibility(hint.length() == 0 ? GONE : VISIBLE);
            posters.bind(poster, item.optString("pic"));
            setContentDescription("搜索《" + title + "》");
            setOnClickListener(v -> search.accept(title));
        }
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() {
            int count = feed.items.size() - (heroVisible() ? 1 : 0);
            return (count + columns - 1) / columns;
        }
        @Override public Object getItem(int position) { return position; }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean isEnabled(int position) { return false; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public View getView(int position, View old, ViewGroup parent) {
            LinearLayout row = (LinearLayout)old;
            if (row == null || row.getChildCount() != columns) {
                row = new LinearLayout(activity);
                row.setBaselineAligned(false);
                row.setPadding(0, dp(2), 0, dp(10));
                for (int i = 0; i < columns; i++) {
                    LayoutParams lp = new LayoutParams(0, -2, 1);
                    if (i > 0) lp.leftMargin = dp(9);
                    row.addView(new Card(), lp);
                }
            }
            for (int i = 0; i < columns; i++) {
                Card c = (Card)row.getChildAt(i);
                int index = position * columns + i + (heroVisible() ? 1 : 0);
                c.setVisibility(index < feed.items.size() ? VISIBLE : INVISIBLE);
                if (index < feed.items.size()) c.bind(feed.items.get(index));
            }
            return row;
        }
    }
}
