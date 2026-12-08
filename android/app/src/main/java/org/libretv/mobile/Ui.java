package org.libretv.mobile;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.TextView;

final class Ui {
    static final int BG = 0xff10171b, SURFACE = 0xff1b252b, LINE = 0xff34434a;
    static final int INK = 0xfff1f5f2, MUTED = 0xffa9bab9, ACCENT = 0xff79e4bd;

    static int dp(Context c, float n) { return Math.round(c.getResources().getDisplayMetrics().density * n); }

    static GradientDrawable box(Context c, int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radius));
        return d;
    }

    static void action(View view, int color, int radius) {
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4479e4bd), box(view.getContext(), color, radius), null));
    }

    static TextView text(Context c, String value, int size, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    static void truncate(TextView t, int lines) {
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    static TextView chip(Context c, String name, boolean selected, Runnable tap) {
        TextView t = text(c, name, 14, selected ? BG : MUTED, selected);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(c, 40));
        t.setPadding(dp(c, 13), dp(c, 3), dp(c, 13), dp(c, 3));
        action(t, selected ? ACCENT : SURFACE, 14);
        t.setSelected(selected);
        t.setFocusable(true);
        t.setOnClickListener(v -> tap.run());
        return t;
    }

    static ImageButton icon(Context c, int res, String description, Runnable tap) {
        ImageButton button = new ImageButton(c);
        button.setImageResource(res);
        button.setColorFilter(INK);
        button.setContentDescription(description);
        button.setPadding(dp(c, 11), dp(c, 11), dp(c, 11), dp(c, 11));
        action(button, Color.TRANSPARENT, 22);
        button.setOnClickListener(v -> tap.run());
        return button;
    }
    private Ui() {}
}
