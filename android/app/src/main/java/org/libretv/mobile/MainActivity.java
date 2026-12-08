package org.libretv.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int BG = Ui.BG;
    private static final int ACCENT = Ui.ACCENT;
    private static final int MUTED = Ui.MUTED;
    private static final int MATCH = -1, WRAP = -2;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private Future<?> pending;
    private int generation;
    private String screen = "", query = "", searchSummary = "";
    private List<FilmGroup> films = Collections.emptyList();
    private JSONArray episodes;
    private FilmGroup detailFilm;
    private FilmResults cards;
    private VodProbes probes;
    private SwitchSheet variants;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean refreshScheduled;
    private final Runnable refreshMeasurements = () -> {
        refreshScheduled = false;
        if (variants != null) variants.refresh();
        else if (cards != null) cards.notifyDataSetChanged();
    };
    private JSONObject selection, source;
    private LibreApi api;
    private LibreApi.Catalog catalog;
    private LinearLayout panel, toolbar;
    private final PosterLoader posters = new PosterLoader();
    private DiscoveryFeed feed = new DiscoveryFeed();
    private DiscoverView discover;
    private boolean detailFromSearch;
    private int resultsPosition, resultsOffset;
    private ListView resultList;
    private TextView message;
    private ProgressBar progress;
    private EditText passwordBox;
    private SharedPreferences connection;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        connection = getSharedPreferences("connection", MODE_PRIVATE);
        login("");
        connect("");
    }

    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private void cancel() {
        generation++;
        if (pending != null) pending.cancel(true);
        pending = null;
    }

    private void page(String name, String title) {
        cancel();
        if (variants != null) {
            variants.dialog.setOnDismissListener(null);
            variants.dialog.dismiss();
            variants = null;
        }
        if (probes != null) probes.cancel();
        main.removeCallbacks(refreshMeasurements);
        refreshScheduled = false;
        cards = null;
        if (discover != null) { discover.leave(); discover = null; }
        if (resultList != null) {
            resultsPosition = resultList.getFirstVisiblePosition();
            View first = resultList.getChildAt(0);
            resultsOffset = first == null ? 0 : first.getTop();
            resultList = null;
        }
        screen = name;
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(BG);
        panel.setFocusableInTouchMode(true);
        panel.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(dp(18) + insets.getSystemWindowInsetLeft(), dp(12) + insets.getSystemWindowInsetTop(),
                    dp(18) + insets.getSystemWindowInsetRight(), dp(8) + insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(panel);
        toolbar = row(panel);
        if (name.equals("home")) {
            ImageView logo = new ImageView(this);
            logo.setImageResource(R.drawable.libretv);
            toolbar.addView(logo, dp(32), dp(32));
        } else if (name.equals("search") || name.equals("detail")) {
            toolbar.addView(Ui.icon(this, R.drawable.ic_back, "返回", this::onBackPressed), dp(46), dp(46));
        }
        TextView heading = label(title, name.equals("home") ? 22 : 21, Ui.INK);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        Ui.truncate(heading, 1);
        heading.setPadding(dp(6), 0, 0, 0);
        toolbar.addView(heading, new LinearLayout.LayoutParams(0, dp(48), 1));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        panel.addView(progress, MATCH, dp(4));
        message = label("", 14, MUTED);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(message);
        note("");
    }

    private void note(String text) {
        message.setText(text);
        message.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private TextView label(String value, int size, int color) {
        return Ui.text(this, value, size, color, false);
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(r, MATCH, WRAP);
        return r;
    }

    private Button button(LinearLayout parent, String title, Runnable action) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setTextColor(ACCENT);
        b.setText(title);
        b.setOnClickListener(v -> action.run());
        parent.addView(b, WRAP, WRAP);
        return b;
    }

    private EditText field(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setTextSize(16);
        e.setMinHeight(dp(48));
        e.setBackground(Ui.box(this, Ui.SURFACE, 12));
        e.setPadding(dp(14), dp(5), dp(14), dp(5));
        return e;
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    private <T> void load(String status, Callable<T> work, Consumer<T> show) {
        cancel();
        int token = generation;
        note(status);
        progress.setVisibility(View.VISIBLE);
        pending = executor.submit(() -> {
            try {
                T value = work.call();
                runOnUiThread(() -> {
                    if (generation != token) return;
                    progress.setVisibility(View.GONE);
                    note("");
                    show.accept(value);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (generation != token) return;
                    progress.setVisibility(View.GONE);
                    String error = e.getMessage() == null ? "连接失败，请重试" : e.getMessage();
                    if (e instanceof LibreApi.HttpError && ((LibreApi.HttpError) e).status == 401
                            && !screen.equals("login")) login("登录已过期，请重新输入密码");
                    else note(error);
                });
            }
        });
    }

    private void login(String status) {
        page("login", "登录 LibreTV");
        downloadsButton();
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(form);
        panel.addView(scroll, MATCH, MATCH);
        form.addView(label("访问密码", 15, MUTED));
        passwordBox = field("服务器设置的密码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordBox.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        form.addView(passwordBox);
        Runnable submit = () -> connect(passwordBox.getText().toString());
        passwordBox.setImeOptions(EditorInfo.IME_ACTION_GO);
        passwordBox.setOnEditorActionListener((v, action, event) -> { submit.run(); return true; });
        button(form, "登录", submit);
        note(status);
    }

    private SharedPreferences store(String origin) {
        return getSharedPreferences("library_" + LibreApi.encode(origin), MODE_PRIVATE);
    }

    private void connect(String password) {
        String siteUrl = LibreApi.DEFAULT_SITE;
        String token = siteUrl.equals(connection.getString("origin", "")) ? connection.getString("session", "") : "";
        LibreApi client = new LibreApi(siteUrl, token);
        hideKeyboard();
        load("正在连接并读取点播源…", () -> {
            JSONObject site = client.connect(password);
            return client.catalog(site, null);
        }, loaded -> {
            if (api == null || !api.baseUrl.equals(client.baseUrl)) {
                query = ""; films = Collections.emptyList(); searchSummary = ""; feed = new DiscoveryFeed();
            }
            api = client;
            catalog = loaded;
            if (probes != null) probes.close();
            probes = new VodProbes(client, () -> {
                if (!refreshScheduled) { refreshScheduled = true; main.postDelayed(refreshMeasurements, 64); }
            }, () -> login("登录已过期，请重新输入密码"));
            passwordBox.setText("");
            passwordBox = null;
            connection.edit().putString("origin", api.baseUrl).putString("session", api.session).apply();
            home();
        });
    }

    private void downloadsButton() {
        toolbar.addView(Ui.icon(this, R.drawable.ic_download, "我的下载",
                () -> startActivity(new Intent(this, DownloadsActivity.class))), dp(46), dp(46));
    }

    private void home() {
        page("home", "LibreTV");
        downloadsButton();
        toolbar.addView(Ui.icon(this, R.drawable.ic_search, "搜索片名", () -> searchPage(true)), dp(46), dp(46));
        String recent = store(api.baseUrl).getString("recent", "");
        if (!recent.isEmpty()) {
            try {
                JSONObject record = new JSONObject(recent);
                int index = record.optInt("index");
                TextView resume = Ui.chip(this, "继续观看   " + record.getString("title") + " · 第 " + (index + 1) + " 集   ›",
                        false, () -> openDetail(record.optJSONObject("item"), record.optJSONObject("source"), index, null));
                Ui.truncate(resume, 1);
                resume.setGravity(Gravity.CENTER_VERTICAL);
                panel.addView(resume, MATCH, WRAP);
            } catch (JSONException ignored) { }
        }
        if (catalog.sources.isEmpty()) note("服务器暂无可用点播源");
        if (!catalog.warnings.isEmpty()) note("订阅读取失败：" + TextUtils.join("、", catalog.warnings));
        discover = new DiscoverView(this, feed, api, posters, executor, this::search,
                () -> login("登录已过期，请重新输入密码"));
        panel.addView(discover, new LinearLayout.LayoutParams(MATCH, 0, 1));
    }

    private void searchPage(boolean focus) {
        page("search", "搜索片源");
        LinearLayout bar = row(panel);
        EditText term = field("输入影片或剧集名称", InputType.TYPE_CLASS_TEXT);
        term.setText(query);
        term.setSelectAllOnFocus(true);
        bar.setPadding(0, dp(8), 0, dp(12));
        bar.addView(term, new LinearLayout.LayoutParams(0, WRAP, 1));
        Runnable submit = () -> search(term.getText().toString().trim());
        button(bar, "搜索", submit);
        term.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        term.setOnEditorActionListener((v, action, event) -> { submit.run(); return true; });
        if (focus) {
            term.requestFocus();
            term.post(() -> ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(term, InputMethodManager.SHOW_IMPLICIT));
        }
        if (!searchSummary.isEmpty()) note(searchSummary);
        resultList = new ListView(this);
        resultList.setDivider(null);
        resultList.setItemsCanFocus(true);
        bindResults();
        panel.addView(resultList, new LinearLayout.LayoutParams(MATCH, 0, 1));
        resultList.setSelectionFromTop(resultsPosition, resultsOffset);
    }

    private void bindResults() {
        cards = new FilmResults(this, films, catalog, posters, probes,
                (film, hit) -> openDetail(hit, catalog.sourceFor(hit), -1, film));
        resultList.setAdapter(cards);
    }

    private ImageView cover() {
        ImageView image = new ImageView(this);
        image.setBackground(Ui.box(this, Ui.SURFACE, 8));
        image.setClipToOutline(true);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return image;
    }

    private java.util.List<String> compact(JSONObject object, String... keys) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (String key : keys) if (!object.optString(key).isEmpty()) parts.add(object.optString(key));
        return parts;
    }

    private void search(String term) {
        if (term.isEmpty() || term.length() > 100) { note("请输入 1–100 个字符的片名"); return; }
        hideKeyboard();
        query = term;
        films = Collections.emptyList();
        searchSummary = "";
        searchPage(false);
        resultsPosition = resultsOffset = 0;
        LibreApi client = api;
        LibreApi.Catalog selectedSources = catalog;
        if (selectedSources.sources.isEmpty()) {
            searchSummary = "服务器暂无可用点播源，无法搜索《" + term + "》";
            note(searchSummary);
            return;
        }
        load("正在搜索…", () -> client.search(term, selectedSources), response -> {
            query = term;
            JSONArray results = response.optJSONArray("list");
            films = FilmGroup.collect(results);
            int failures = response.optJSONArray("failures").length();
            searchSummary = (films.isEmpty() ? "没有找到相关影片" : films.size() + " 部影片 · " + results.length() + " 条结果")
                    + (failures == 0 ? "" : " · " + failures + " 个点播源请求失败");
            bindResults();
            note(searchSummary);
        });
    }

    private void openDetail(JSONObject item, JSONObject selectedSource, int playIndex, FilmGroup film) {
        if (item == null || selectedSource == null) { note("缺少点播源信息，请重新搜索"); return; }
        LibreApi client = api;
        load("正在获取剧集…", () -> client.detail(item.getString("vodId"), selectedSource), detail -> {
            selection = item;
            source = selectedSource;
            episodes = detail.optJSONArray("episodes");
            detailFilm = film;
            detailFromSearch = screen.equals("search") || (screen.equals("detail") && detailFromSearch);
            page("detail", "影片详情");
            if (film == null || film.items.size() > 1) button(toolbar, "换源", this::chooseVariant);
            JSONObject info = detail.optJSONObject("videoInfo");
            LinearLayout intro = row(panel);
            intro.setPadding(0, dp(10), 0, dp(18));
            ImageView poster = cover();
            intro.addView(poster, dp(84), dp(120));
            String pic = info == null ? "" : info.optString("cover");
            posters.bind(poster, pic.isEmpty() ? item.optString("pic") : pic);
            LinearLayout copy = new LinearLayout(this);
            copy.setOrientation(LinearLayout.VERTICAL);
            copy.setPadding(dp(15), 0, 0, 0);
            intro.addView(copy, new LinearLayout.LayoutParams(0, WRAP, 1));
            TextView title = Ui.text(this, item.optString("name"), 23, Ui.INK, true);
            Ui.truncate(title, 2);
            copy.addView(title);
            if (info != null) {
                TextView meta = label(TextUtils.join(" · ", compact(info, "sourceName", "year", "typeName")), 13, MUTED);
                meta.setPadding(0, dp(7), 0, 0);
                Ui.truncate(meta, 2); copy.addView(meta);
            }
            if (episodes == null || episodes.length() == 0) { note("该来源暂时没有可播放的剧集"); return; }
            TextView count = Ui.text(this, "选集 · 共 " + episodes.length() + " 集", 18, Ui.INK, true);
            count.setPadding(0, dp(4), 0, dp(12));
            LinearLayout choices = row(panel);
            choices.addView(count, new LinearLayout.LayoutParams(0, WRAP, 1));
            button(choices, "下载选集", this::chooseDownload);
            GridView grid = new GridView(this);
            grid.setNumColumns(GridView.AUTO_FIT);
            grid.setColumnWidth(dp(84));
            grid.setHorizontalSpacing(dp(8));
            grid.setVerticalSpacing(dp(8));
            grid.setAdapter(new BaseAdapter() {
                @Override public int getCount() { return episodes.length(); }
                @Override public Object getItem(int i) { return episodes.optString(i); }
                @Override public long getItemId(int i) { return i; }
                @Override public View getView(int i, View old, ViewGroup parent) {
                    TextView cell = (TextView)old;
                    if (cell == null) {
                        cell = label("", 14, Ui.INK);
                        cell.setGravity(Gravity.CENTER);
                        cell.setMinHeight(dp(46));
                        cell.setBackground(Ui.box(MainActivity.this, Ui.SURFACE, 11));
                    }
                    cell.setText("第 " + (i + 1) + " 集");
                    return cell;
                }
            });
            grid.setOnItemClickListener((p, v, i, id) -> play(i));
            panel.addView(grid, new LinearLayout.LayoutParams(MATCH, 0, 1));
            if (playIndex >= 0) play(playIndex < episodes.length() ? playIndex : 0);
        });
    }

    private void chooseVariant() {
        if (detailFilm != null) { showVariants(); return; }
        LibreApi client = api;
        load("正在查找同名来源…", () -> FilmGroup.forItem(
                client.search(selection.optString("name"), catalog).getJSONArray("list"), selection, catalog), group -> {
            detailFilm = group;
            if (group != null) showVariants();
        });
    }

    private void showVariants() {
        if (detailFilm.items.size() < 2) {
            Toast.makeText(this, "其他点播源未找到同名资源", Toast.LENGTH_SHORT).show();
            return;
        }
        variants = new SwitchSheet(this, detailFilm, selection, catalog, probes, posters,
                hit -> openDetail(hit, catalog.sourceFor(hit), -1, detailFilm));
        variants.dialog.setOnDismissListener(d -> {
            variants = null;
            probes.cancel();
        });
        variants.dialog.show();
    }

    private String episodeKey(int index) throws JSONException {
        return new JSONArray().put(source.getString("url")).put(selection.getString("vodId")).put(index).toString();
    }

    private String downloadTitle(int index) {
        return selection.optString("name") + (episodes.length() > 1 ? " 第" + (index + 1) + "集" : "");
    }

    private void chooseDownload() {
        if (episodes.length() == 1) { download(0); return; }
        String[] choices = new String[episodes.length()];
        for (int i = 0; i < choices.length; i++) choices[i] = "第 " + (i + 1) + " 集";
        boolean[] checked = new boolean[choices.length];
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("下载选集")
                .setMultiChoiceItems(choices, checked, null)
                .setNeutralButton("全选", null).setNegativeButton("取消", null)
                .setPositiveButton("下载", (d, w) -> {
                    Downloads queue = Downloads.get(this);
                    int added = 0, skipped = 0, invalid = 0;
                    for (int i = 0; i < checked.length; i++) {
                        if (!checked[i]) continue;
                        try {
                            String url = episodes.getString(i);
                            if (url.isEmpty()) { invalid++; continue; }
                            if (queue.queue(api.baseUrl, episodeKey(i), url, downloadTitle(i)) != null) added++;
                            else skipped++;
                        } catch (JSONException e) { invalid++; }
                    }
                    if (added > 0 && !queue.startQueue()) return;
                    String summary = "已加入 " + added + " 集" + (skipped > 0 ? "，跳过 " + skipped + " 集已有任务" : "")
                            + (invalid > 0 ? "，" + invalid + " 集缺少地址" : "");
                    Toast.makeText(this, summary, Toast.LENGTH_SHORT).show();
                }).create();
        dialog.setOnShowListener(d -> {
            ListView list = dialog.getListView();
            Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button all = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            Runnable refresh = () -> {
                int count = list.getCheckedItemCount();
                confirm.setText("下载（" + count + "）");
                confirm.setEnabled(count > 0);
                all.setText(count == choices.length ? "取消全选" : "全选");
            };
            list.setOnItemClickListener((parent, view, i, id) -> {
                checked[i] = list.isItemChecked(i);
                refresh.run();
            });
            all.setOnClickListener(v -> {
                boolean select = list.getCheckedItemCount() != choices.length;
                for (int i = 0; i < checked.length; i++) {
                    checked[i] = select;
                    list.setItemChecked(i, select);
                }
                refresh.run();
            });
            refresh.run();
        });
        dialog.show();
    }

    private void download(int index) {
        try { Downloads.enqueue(this, api.baseUrl, episodeKey(index), episodes.getString(index), downloadTitle(index)); }
        catch (JSONException e) { note("该集缺少视频地址，请换源下载"); }
    }

    private void play(int index) {
        try {
            PlayerPlaylist playlist = new PlayerPlaylist(selection, source, episodes, detailFilm, catalog);
            String id = java.util.UUID.randomUUID().toString();
            playlist.save(store(api.baseUrl), id);
            playlist.remember(store(api.baseUrl), index);
            PlayerPlaylist.Episode episode = playlist.episodes.get(index);
            Intent intent = new Intent(this, PlayerActivity.class).putExtra("origin", api.baseUrl)
                    .putExtra("playlist", id).putExtra("url", episode.url).putExtra("title", episode.title)
                    .putExtra("downloadTitle", episode.filename).putExtra("progressKey", episode.key)
                    .putExtra("episodeIndex", index);
            startActivityForResult(intent, 1);
        } catch (JSONException e) { note("剧集地址有误，请换一个点播源"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1 && result == RESULT_OK && data != null && screen.equals("detail")) {
            try {
                PlayerPlaylist last = PlayerPlaylist.restore(store(api.baseUrl), data.getStringExtra("playlist"));
                if (last != null && (!last.source.optString("url").equals(source.optString("url"))
                        || !last.item.optString("vodId").equals(selection.optString("vodId"))))
                    openDetail(last.item, last.source, -1, last.film);
            } catch (JSONException ignored) { }
        }
    }

    @Override public void onBackPressed() {
        if (screen.equals("detail") && detailFromSearch) searchPage(false);
        else if (screen.equals("detail") || screen.equals("search") || (screen.equals("login") && api != null)) home();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        cancel();
        if (discover != null) discover.leave();
        if (variants != null) { variants.dialog.setOnDismissListener(null); variants.dialog.dismiss(); }
        if (probes != null) probes.close();
        main.removeCallbacks(refreshMeasurements);
        posters.close();
        executor.shutdownNow();
        super.onDestroy();
    }
}
