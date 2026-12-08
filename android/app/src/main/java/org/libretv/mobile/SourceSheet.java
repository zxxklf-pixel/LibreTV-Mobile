package org.libretv.mobile;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.*;

import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Native point-source settings sheet. Source selection is saved as the user changes it. */
final class SourceSheet {
    private final Activity activity;
    private final LibreApi.Catalog catalog;
    private final Set<String> disabled;
    private final VodProbes probes;
    private final Runnable save, add;
    final Dialog dialog;
    private final LinearLayout root, filters;
    private final TextView summary, toggle, batch;
    private final EditText query;
    private final ListView list;
    private final List<JSONObject> filtered = new ArrayList<>();
    private final String[] filterNames = {"全部", "已启用", "已停用", "来自订阅", "手动添加"};
    private final Set<String> custom;
    private int filter;

    SourceSheet(Activity activity, LibreApi.Catalog catalog, Set<String> disabled, Set<String> custom,
                VodProbes probes, Runnable save, Runnable add) {
        this.activity = activity;
        this.catalog = catalog;
        this.disabled = disabled;
        this.custom = custom;
        this.probes = probes;
        this.save = save;
        this.add = add;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.box(activity, Ui.BG, 20));
        root.setPadding(dp(16), dp(14), dp(16), dp(12));
        LinearLayout header = line(root);
        header.addView(Ui.text(activity, "点播源", 21, Ui.INK, true), weight());
        header.addView(chip("添加 API", () -> { dialog.dismiss(); this.add.run(); }));
        header.addView(chip("关闭", dialog::dismiss));
        summary = Ui.text(activity, "", 13, Ui.MUTED, false);
        summary.setPadding(0, dp(4), 0, dp(6));
        root.addView(summary);
        query = new EditText(activity);
        query.setSingleLine();
        query.setTextSize(15);
        query.setHint("搜索名称或地址");
        query.setPadding(dp(12), 0, dp(12), 0);
        query.setBackground(Ui.box(activity, Ui.SURFACE, 10));
        root.addView(query, -1, dp(44));
        HorizontalScrollView scroller = new HorizontalScrollView(activity);
        scroller.setHorizontalScrollBarEnabled(false);
        filters = new LinearLayout(activity);
        scroller.addView(filters);
        root.addView(scroller);
        LinearLayout actions = line(root);
        toggle = chip("", this::toggleFiltered);
        batch = chip("", this::testFiltered);
        actions.addView(toggle);
        actions.addView(batch);
        list = new ListView(activity);
        list.setDivider(new ColorDrawable(Ui.LINE));
        list.setDividerHeight(dp(1));
        list.setItemsCanFocus(true);
        list.setAdapter(rows);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        for (int i = 0; i < filterNames.length; i++) {
            int index = i;
            filters.addView(chip(filterNames[i], () -> { filter = index; refresh(); }));
        }
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { refresh(); }
            public void afterTextChanged(Editable s) {}
        });
        root.setFocusableInTouchMode(true);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        window.setGravity(Gravity.BOTTOM);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        window.setLayout(-1, (int)(activity.getResources().getDisplayMetrics().heightPixels * .84f));
        refresh();
        for (JSONObject source : filtered) probes.latency(source, false);
        updateStatus();
    }

    int dp(int n) { return Ui.dp(activity, n); }
    LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }
    TextView chip(String title, Runnable tap) { return Ui.chip(activity, title, false, tap); }
    LinearLayout line(LinearLayout parent) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        parent.addView(row, -1, -2);
        return row;
    }

    private void refresh() {
        filtered.clear();
        String term = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        catalog.sources.forEach((url, source) -> {
            if ((filter == 1 && disabled.contains(url)) || (filter == 2 && !disabled.contains(url))
                    || (filter == 3 && !catalog.subscriptions.contains(url)) || (filter == 4 && !custom.contains(url))) return;
            if ((source.optString("name") + " " + url).toLowerCase(Locale.ROOT).contains(term)) filtered.add(source);
        });
        for (int i = 0; i < filters.getChildCount(); i++) {
            TextView tab = (TextView)filters.getChildAt(i);
            tab.setSelected(i == filter);
            tab.setTextColor(i == filter ? Ui.ACCENT : Ui.MUTED);
        }
        updateStatus();
    }

    private boolean allEnabled() {
        for (JSONObject item : filtered) if (disabled.contains(item.optString("url"))) return false;
        return !filtered.isEmpty();
    }

    private void toggleFiltered() {
        boolean disable = allEnabled();
        for (JSONObject item : filtered) {
            if (disable) disabled.add(item.optString("url")); else disabled.remove(item.optString("url"));
        }
        save.run();
        refresh();
    }

    private void testFiltered() {
        if (measuring() > 0) probes.cancel();
        else for (JSONObject item : filtered) probes.latency(item, true);
        updateStatus();
    }

    private int measuring() {
        int active = 0;
        for (JSONObject item : filtered) if (probes.busy(VodProbes.latencyKey(item))) active++;
        return active;
    }

    void updateStatus() {
        int active = measuring();
        summary.setText("共 " + catalog.sources.size() + " 个 · 已启用 " + catalog.enabled(disabled).sources.size()
                + " 个 · 显示 " + filtered.size() + " 个");
        toggle.setText(allEnabled() ? "全部停用" : "全部启用");
        batch.setText(active > 0 ? "取消测速 · " + active : "批量测速");
        toggle.setEnabled(!filtered.isEmpty());
        batch.setEnabled(!filtered.isEmpty());
        rows.notifyDataSetChanged();
    }

    private final BaseAdapter rows = new BaseAdapter() {
        public int getCount() { return filtered.size(); }
        public Object getItem(int index) { return filtered.get(index); }
        public long getItemId(int index) { return index; }
        public View getView(int index, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout)recycled;
            if (row == null) {
                row = new LinearLayout(activity);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(5), 0, dp(5));
                CheckBox check = new CheckBox(activity);
                row.addView(check, dp(44), dp(48));
                LinearLayout copy = new LinearLayout(activity);
                copy.setOrientation(LinearLayout.VERTICAL);
                row.addView(copy, weight());
                copy.addView(Ui.text(activity, "", 15, Ui.INK, true));
                TextView address = Ui.text(activity, "", 12, Ui.MUTED, false);
                Ui.truncate(address, 1);
                copy.addView(address);
                row.addView(chip("", () -> {}));
            }
            JSONObject source = filtered.get(index);
            String url = source.optString("url"), name = source.optString("name");
            CheckBox check = (CheckBox)row.getChildAt(0);
            check.setOnCheckedChangeListener(null);
            check.setChecked(!disabled.contains(url));
            check.setContentDescription("启用 " + name);
            check.setOnCheckedChangeListener((b, selected) -> {
                if (selected) disabled.remove(url); else disabled.add(url);
                save.run();
                refresh();
            });
            LinearLayout copy = (LinearLayout)row.getChildAt(1);
            ((TextView)copy.getChildAt(0)).setText(name);
            ((TextView)copy.getChildAt(1)).setText(url);
            copy.setAlpha(check.isChecked() ? 1f : .6f);
            copy.setOnClickListener(v -> check.toggle());
            TextView test = (TextView)row.getChildAt(2);
            String key = VodProbes.latencyKey(source);
            VodProbes.Sample sample = probes.sample(key);
            boolean busy = probes.busy(key);
            test.setText(busy ? "测速中…" : sample == null ? "测速" : sample.latency());
            test.setTextColor(sample != null && !busy ? sample.latencyColor() : Ui.MUTED);
            test.setContentDescription(name + "，接口延迟，" + test.getText() + "，点击重测");
            test.setEnabled(!busy);
            test.setOnClickListener(v -> { probes.latency(source, true); updateStatus(); });
            return row;
        }
    };
}
