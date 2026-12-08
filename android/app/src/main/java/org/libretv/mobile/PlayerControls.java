package org.libretv.mobile;

import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.view.*;
import android.widget.*;

import java.util.Locale;

/** All controls share the player's window, including the landscape selection panels. */
final class PlayerControls extends FrameLayout {
    final FrameLayout picture, panel;
    private final FrameLayout safe;
    private final LinearLayout top, bottom, message;
    private final ImageButton play, fullscreen, lock, download, downloadEpisodes;
    private final TextView title, elapsed, total, state, retry, sources, speedButton, gesture;
    private final ProgressBar spinner;
    private final SeekBar seek;
    private final PlayerActivity player;
    private final PictureGestures pictureGestures;
    private boolean full, locked, local, visible = true, dragging, playing, pressingLock;
    private DisplayCutout cutout;
    private float selectedSpeed = 1f;
    private final Runnable hide = () -> { visible = false; render(); };

    PlayerControls(PlayerActivity activity) {
        super(activity);
        player = activity;
        setBackgroundColor(Color.BLACK);
        picture = new FrameLayout(activity);
        addView(picture, -1, -1);
        // A dedicated hit area keeps locked taps out of the VideoView.
        View touch = new View(activity);
        touch.setOnClickListener(v -> {
            if (panelOpen()) player.closePanel();
            else { visible = !visible || !full; render(); }
        });
        pictureGestures = new PictureGestures(touch);
        touch.setOnTouchListener(pictureGestures);
        touch.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(touch, -1, -1);
        safe = new FrameLayout(activity);
        addView(safe, -1, -1);
        message = new LinearLayout(activity);
        message.setGravity(Gravity.CENTER);
        message.setOrientation(LinearLayout.VERTICAL);
        message.setPadding(dp(14), dp(6), dp(14), dp(6));
        message.setBackground(Ui.box(activity, 0xb210171b, 12));
        spinner = new ProgressBar(activity);
        message.addView(spinner, dp(30), dp(30));
        state = Ui.text(activity, "", 14, Ui.INK, false);
        state.setGravity(Gravity.CENTER);
        message.addView(state, -2, -2);
        retry = Ui.chip(activity, "重试", true, player::retry);
        message.addView(retry, -2, -2);
        safe.addView(message, new LayoutParams(-2, -2, Gravity.CENTER));

        top = bar();
        top.addView(Ui.icon(activity, R.drawable.ic_back, "返回", player::onBackPressed), dp(48), dp(48));
        title = Ui.text(activity, "", 16, Ui.INK, true);
        Ui.truncate(title, 1);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        download = Ui.icon(activity, R.drawable.ic_download, "下载本集", player::download);
        top.addView(download, dp(48), dp(48));
        safe.addView(top, new LayoutParams(-1, -2, Gravity.TOP));

        bottom = new LinearLayout(activity);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackgroundColor(0xd910171b);
        LinearLayout timeline = bar();
        timeline.setBackgroundColor(Color.TRANSPARENT);
        elapsed = time();
        total = time();
        timeline.addView(elapsed);
        seek = new SeekBar(activity);
        seek.setMax(1000);
        seek.setContentDescription("播放进度");
        timeline.addView(seek, new LinearLayout.LayoutParams(0, dp(42), 1));
        timeline.addView(total);
        bottom.addView(timeline);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) { dragging = true; removeCallbacks(hide); }
            public void onStopTrackingTouch(SeekBar b) {
                dragging = false;
                player.seek(b.getProgress());
                render();
            }
            public void onProgressChanged(SeekBar b, int value, boolean user) {
                if (user && dragging) elapsed.setText(clock((int)((long)player.duration() * value / 1000)));
                if (user && !dragging) player.seek(value);
            }
        });
        LinearLayout actions = bar();
        actions.setBackgroundColor(Color.TRANSPARENT);
        play = Ui.icon(activity, R.drawable.ic_play, "播放", player::togglePlay);
        actions.addView(play, dp(48), dp(48));
        actions.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        downloadEpisodes = Ui.icon(activity, R.drawable.ic_download, "下载选集", player::chooseDownloads);
        actions.addView(downloadEpisodes, dp(48), dp(48));
        speedButton = textAction("倍速", this::chooseSpeed);
        actions.addView(speedButton);
        sources = textAction("换源", player::chooseSource);
        actions.addView(sources);
        actions.addView(textAction("选集", player::chooseEpisode));
        fullscreen = Ui.icon(activity, R.drawable.ic_fullscreen, "进入全屏", player::toggleFull);
        actions.addView(fullscreen, dp(48), dp(48));
        bottom.addView(actions);
        safe.addView(bottom, new LayoutParams(-1, -2, Gravity.BOTTOM));
        lock = Ui.icon(activity, R.drawable.ic_lock, "长按锁定全屏", () -> {
            Toast.makeText(activity, locked ? "长按解锁全屏" : "长按锁定全屏", Toast.LENGTH_SHORT).show();
            reveal();
        });
        lock.setOnLongClickListener(v -> { player.toggleLock(); return true; });
        lock.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressingLock = true;
                    removeCallbacks(hide);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressingLock = false;
                    render();
                    break;
            }
            return false; // Let the native button handle click, long press and haptics.
        });
        Ui.action(lock, 0xc51b252b, 24);
        LayoutParams lockAt = new LayoutParams(dp(48), dp(48), Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        lockAt.rightMargin = dp(12);
        safe.addView(lock, lockAt);

        gesture = Ui.text(activity, "", 15, Ui.INK, true);
        gesture.setGravity(Gravity.CENTER);
        gesture.setPadding(dp(14), dp(7), dp(14), dp(7));
        gesture.setBackground(Ui.box(activity, 0xdc10171b, 16));
        gesture.setVisibility(GONE);
        LayoutParams hintAt = new LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hintAt.topMargin = dp(55);
        safe.addView(gesture, hintAt);

        panel = new FrameLayout(activity);
        panel.setBackgroundColor(0x66000000);
        panel.setOnClickListener(v -> player.closePanel());
        panel.setVisibility(GONE);
        safe.addView(panel, -1, -1);
        setOnApplyWindowInsetsListener((v, insets) -> {
            int l = insets.getSystemWindowInsetLeft(), t = insets.getSystemWindowInsetTop();
            int r = insets.getSystemWindowInsetRight(), b = insets.getSystemWindowInsetBottom();
            setPadding(full ? 0 : l, full ? 0 : t, full ? 0 : r, full ? 0 : b);
            if (Build.VERSION.SDK_INT >= 28) {
                cutout = full ? insets.getDisplayCutout() : null;
                insetControls();
            }
            return insets.consumeSystemWindowInsets();
        });
        progress(0, 0, false);
    }

    private final class PictureGestures extends GestureDetector.SimpleOnGestureListener implements View.OnTouchListener {
        private final View touch;
        private final GestureDetector detector;
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private boolean blocked, swiping;
        private int from, length;
        private float startX, startY;

        PictureGestures(View touch) {
            this.touch = touch;
            detector = new GestureDetector(getContext(), this);
        }

        private boolean enabled() { return full && !locked && !panelOpen() && !blocked; }

        @Override public boolean onDown(MotionEvent e) { return true; }

        @Override public boolean onSingleTapUp(MotionEvent e) {
            return !full && !blocked && touch.performClick();
        }

        @Override public boolean onSingleTapConfirmed(MotionEvent e) {
            return full && !blocked && touch.performClick();
        }

        @Override public boolean onDoubleTapEvent(MotionEvent e) {
            if (enabled() && e.getActionMasked() == MotionEvent.ACTION_MOVE)
                onScroll(null, e, 0, 0);
            if (enabled() && !swiping && e.getActionMasked() == MotionEvent.ACTION_UP
                    && Math.hypot(e.getX() - startX, e.getY() - startY) <= slop
                    && e.getEventTime() - e.getDownTime() < ViewConfiguration.getLongPressTimeout()) {
                player.togglePlay();
            }
            return true;
        }

        @Override public void onLongPress(MotionEvent e) {
            if (enabled() && !swiping) player.beginHold();
        }

        @Override public boolean onScroll(MotionEvent down, MotionEvent move, float dx, float dy) {
            if (!enabled()) return false;
            if (!swiping) {
                float horizontal = Math.abs(move.getX() - startX);
                float vertical = Math.abs(move.getY() - startY);
                if (Math.max(horizontal, vertical) <= slop) return false;
                if (horizontal <= vertical) { blocked = true; return false; }
                if ((length = player.duration()) <= 0) return false;
                from = player.playbackPosition();
                swiping = true;
            }
            int target = targetAt(move.getX());
            gestureHint((target >= from ? "快进  " : "快退  ") + clock(target) + " / " + clock(length));
            return true;
        }

        private int targetAt(float x) {
            int span = Math.min(length, 120_000);
            long next = from + Math.round((x - startX) / Math.max(1, touch.getWidth()) * (double)span);
            return (int)Math.max(0L, Math.min(length, next));
        }

        @Override public boolean onTouch(View v, MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                blocked = swiping = false;
                startX = e.getX(); startY = e.getY();
            } else if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_CANCEL) {
                cancel();
                return true;
            }
            if (blocked) return true;
            detector.onTouchEvent(e);
            if (action == MotionEvent.ACTION_UP) {
                if (swiping && enabled()) {
                    player.seekToPosition(targetAt(e.getX()));
                    gestureHint(null);
                }
                swiping = false;
                player.endHold();
            }
            return true;
        }

        void cancel() {
            blocked = true;
            if (swiping) gestureHint(null);
            swiping = false;
            player.endHold();
            long now = android.os.SystemClock.uptimeMillis();
            MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
            detector.onTouchEvent(cancel);
            cancel.recycle();
        }
    }

    void cancelPictureGesture() { pictureGestures.cancel(); }

    @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        super.onSizeChanged(w, h, oldWidth, oldHeight);
        if (Build.VERSION.SDK_INT >= 28 && lock != null) insetControls();
    }

    // A landscape camera hole usually meets the middle of one edge. Only shift
    // controls on that part of the edge. The bar backgrounds always span the window.
    private void insetControls() {
        int topLeft = 0, topRight = 0, bottomLeft = 0, bottomRight = 0, lockRight = 0;
        if (full && cutout != null && getWidth() > 0) {
            int height = getHeight(), width = getWidth();
            for (Rect hole : cutout.getBoundingRects()) {
                boolean left = hole.left < cutout.getSafeInsetLeft();
                boolean right = hole.right > width - cutout.getSafeInsetRight();
                if (hole.top < dp(48)) {
                    if (left) topLeft = cutout.getSafeInsetLeft();
                    if (right) topRight = cutout.getSafeInsetRight();
                }
                if (hole.bottom > height - dp(90)) {
                    if (left) bottomLeft = cutout.getSafeInsetLeft();
                    if (right) bottomRight = cutout.getSafeInsetRight();
                }
                if (right && hole.top < height / 2 + dp(24) && hole.bottom > height / 2 - dp(24))
                    lockRight = cutout.getSafeInsetRight();
            }
        }
        top.setPadding(dp(6) + topLeft, 0, dp(6) + topRight, 0);
        bottom.setPadding(bottomLeft, 0, bottomRight, 0);
        LayoutParams lp = (LayoutParams)lock.getLayoutParams();
        if (lp.rightMargin != dp(12) + lockRight) {
            lp.rightMargin = dp(12) + lockRight;
            lock.setLayoutParams(lp);
        }
    }

    private int dp(int n) { return Ui.dp(getContext(), n); }
    private LinearLayout bar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), 0, dp(6), 0);
        bar.setBackgroundColor(0xcb10171b);
        return bar;
    }
    private TextView time() {
        TextView t = Ui.text(getContext(), "00:00", 12, Ui.INK, false);
        t.setPadding(dp(6), 0, dp(6), 0);
        return t;
    }
    private TextView textAction(String label, Runnable click) {
        TextView t = Ui.chip(getContext(), label, false, click);
        Ui.action(t, Color.TRANSPARENT, 12);
        t.setTextColor(Ui.INK);
        t.setMinHeight(dp(48));
        return t;
    }
    static String clock(int ms) {
        int s = Math.max(0, ms / 1000);
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
    }
    void episode(String text, boolean hasSources, boolean local) {
        this.local = local;
        title.setText(text);
        sources.setVisibility(hasSources ? VISIBLE : GONE);
        download.setVisibility(full || local ? GONE : VISIBLE);
    }
    void progress(int position, int duration, boolean active) {
        if (!dragging && bottom.isShown()) {
            String time = clock(position);
            if (!time.contentEquals(elapsed.getText())) elapsed.setText(time);
            int value = duration <= 0 ? 0 : (int)(1000L * position / duration);
            if (seek.getProgress() != value) seek.setProgress(value);
            String length = clock(duration);
            if (!length.contentEquals(total.getText())) total.setText(length);
        }
        seek.setEnabled(duration > 0);
        if (playing != active) {
            playing = active;
            play.setImageResource(active ? R.drawable.ic_pause : R.drawable.ic_play);
            play.setContentDescription(active ? "暂停" : "播放");
            render();
        }
    }
    static String rateLabel(float rate) {
        return (rate == (int)rate ? Integer.toString((int)rate) : Float.toString(rate)) + "×";
    }
    void speed(float rate) {
        selectedSpeed = rate;
        speedButton.setText(rate == 1f ? "倍速" : rateLabel(rate));
        speedButton.setContentDescription("选择倍速，当前 " + rateLabel(rate));
    }
    private void chooseSpeed() {
        if (locked) return;
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        box.setBackground(Ui.box(getContext(), Ui.BG, 16));
        LinearLayout head = new LinearLayout(getContext());
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(getContext(), "播放倍速", 18, Ui.INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(Ui.chip(getContext(), "关闭", false, player::closePanel));
        box.addView(head);
        float[] rates = {.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f};
        for (int row = 0; row < 2; row++) {
            LinearLayout line = new LinearLayout(getContext());
            box.addView(line);
            for (int col = 0; col < 4; col++) {
                float rate = rates[4 * row + col];
                LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, dp(44), 1);
                cell.setMargins(dp(2), dp(6), dp(2), 0);
                TextView chip = Ui.chip(getContext(), rateLabel(rate), selectedSpeed == rate, () -> player.selectSpeed(rate));
                chip.setPadding(0, 0, 0, 0);
                line.addView(chip, cell);
            }
        }
        showPanel(box, false);
    }
    void gestureHint(String label) {
        if (label != null && !label.contentEquals(gesture.getText())) gesture.setText(label);
        gesture.setVisibility(label == null ? GONE : VISIBLE);
    }
    void state(String text, String button) {
        message.setVisibility(text == null ? GONE : VISIBLE);
        state.setText(text);
        spinner.setVisibility(button == null ? VISIBLE : GONE);
        retry.setText(button);
        retry.setVisibility(button == null ? GONE : VISIBLE);
    }
    void mode(boolean fullscreenMode, boolean lockMode) {
        cancelPictureGesture();
        full = fullscreenMode; locked = lockMode;
        download.setVisibility(full || local ? GONE : VISIBLE);
        downloadEpisodes.setVisibility(full ? VISIBLE : GONE);
        fullscreen.setImageResource(full ? R.drawable.ic_fullscreen_exit : R.drawable.ic_fullscreen);
        fullscreen.setContentDescription(full ? "退出全屏" : "进入全屏");
        lock.setImageResource(locked ? R.drawable.ic_unlock : R.drawable.ic_lock);
        lock.setContentDescription(locked ? "长按解锁全屏" : "长按锁定全屏");
        reveal();
        requestApplyInsets();
    }
    void reveal() { visible = true; render(); }
    private void render() {
        removeCallbacks(hide);
        boolean chrome = (!full || visible) && !locked && !panelOpen();
        top.setVisibility(chrome ? VISIBLE : GONE);
        bottom.setVisibility(chrome ? VISIBLE : GONE);
        lock.setVisibility(full && visible && !panelOpen() ? VISIBLE : GONE);
        retry.setEnabled(!locked);
        if (full && visible && (playing || locked) && !dragging && !pressingLock && !panelOpen()) postDelayed(hide, 4200);
    }
    boolean panelOpen() { return panel != null && panel.getVisibility() == VISIBLE; }
    void showPanel(View content, boolean grid) {
        cancelPictureGesture();
        panel.removeAllViews();
        int height = grid ? Math.min(dp(370), Math.max(dp(150), safe.getHeight() * 2 / 3)) : -2;
        LayoutParams size = full ? new LayoutParams(Math.min(dp(398), safe.getWidth() * 2 / 3), -1, Gravity.RIGHT)
                : new LayoutParams(-1, height, Gravity.BOTTOM);
        content.setClickable(true);
        panel.addView(content, size);
        panel.setVisibility(VISIBLE);
        render();
    }
    void dismissPanel() { panel.removeAllViews(); panel.setVisibility(GONE); reveal(); }
}
