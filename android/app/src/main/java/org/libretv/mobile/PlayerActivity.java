package org.libretv.mobile;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class PlayerActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences library;
    private String origin, playlistId;
    private PlayerPlaylist list;
    private PlayerPlaylist.Episode episode;
    private File offline;
    private Downloads downloads;
    private PlaybackBridge bridge;
    private PlaybackBridge.Media shared;
    private boolean ignoreShared, waiting, started, locked;
    private int streamVersion;
    private final Runnable downloadChanged = this::onDownloadChanged;
    private PlayerControls ui;
    private VideoView video, staging;
    private SourceAlignment alignment;
    private MediaPlayer decoder;
    private float selectedSpeed, appliedSpeed = 1f;
    private boolean boosted;
    private boolean proxied, prepared, resumed, shouldPlay = true, completed, focused;
    private int position;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private final ExecutorService network = Executors.newCachedThreadPool();
    private Future<?> lookup;
    private int selectionVersion;
    private LibreApi api;
    private VodProbes probes;
    private SwitchSheet sheet;
    private PosterLoader posters;
    private final Runnable switchTimeout = () -> switchFailed("新片源响应超时");
    private final Runnable checkpoint = new Runnable() {
        @Override public void run() { savePosition(); handler.postDelayed(this, 5000); }
    };
    private final Runnable clock = new Runnable() {
        @Override public void run() { updateClock(); handler.postDelayed(this, 500); }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        Intent intent = getIntent();
        origin = intent.getStringExtra("origin");
        if (origin == null) { finish(); return; }
        library = getSharedPreferences("library_" + LibreApi.encode(origin), MODE_PRIVATE);
        selectedSpeed = library.getFloat("playbackSpeed", 1f);
        downloads = Downloads.get(this);
        String key = saved == null ? intent.getStringExtra("progressKey") : saved.getString("key", intent.getStringExtra("progressKey"));
        playlistId = intent.getStringExtra("playlist");
        try { list = PlayerPlaylist.restore(library, playlistId); } catch (JSONException ignored) { }
        if (list == null || list.episodes.isEmpty()) {
            String title = intent.getStringExtra("title");
            String filename = intent.getStringExtra("downloadTitle");
            Downloads.Entry entry = downloads.episode(origin, key);
            if (intent.hasExtra("downloadId") && (entry == null || !(Downloads.RUNNING.equals(entry.status) || downloads.file(entry) != null))) {
                toast("该任务当前无法播放"); finish(); return;
            }
            int number = 1;
            try { number = new JSONArray(key).getInt(2) + 1; } catch (Exception ignored) { }
            PlayerPlaylist.Episode one = entry == null
                    ? new PlayerPlaylist.Episode(intent.getStringExtra("progressKey"), intent.getStringExtra("url"), title, filename == null ? title : filename, number)
                    : new PlayerPlaylist.Episode(entry.key, entry.url, entry.title, entry.title, number);
            list = PlayerPlaylist.downloaded(downloads, origin, one);
        }
        episode = list.episodes.get(0);
        for (PlayerPlaylist.Episode e : list.episodes) if (e.key.equals(key)) { episode = e; break; }
        position = saved == null ? library.getInt(episode.key, 0) : saved.getInt("position");
        if (saved != null) {
            shouldPlay = saved.getBoolean("playing", true);
            proxied = saved.getBoolean("proxied");
            completed = saved.getBoolean("completed");
            locked = saved.getBoolean("locked") && landscape();
        }
        SharedPreferences connection = getSharedPreferences("connection", MODE_PRIVATE);
        api = new LibreApi(origin, origin.equals(connection.getString("origin", "")) ? connection.getString("session", "") : "");
        posters = new PosterLoader();
        probes = new VodProbes(api, () -> { if (sheet != null) sheet.refresh(); },
                () -> { closePanel(); toast("登录已过期，重新登录后可换源"); });

        audio = getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_GAIN) {
                        focused = true;
                        startIfReady();
                    } else {
                        focused = false;
                        if (change == AudioManager.AUDIOFOCUS_LOSS) shouldPlay = false;
                        if (prepared) video.pause();
                        endHold();
                        updateClock();
                    }
                }).build();
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        ui = new PlayerControls(this);
        video = makeVideo(false);
        listen(video);
        setContentView(ui);
        ui.speed(selectedSpeed);
        updateMode();
        refreshEpisode();
    }

    private VideoView makeVideo(boolean stage) {
        VideoView v = new VideoView(this);
        // Both decoders belong to the same audio-focus owner during a source handoff.
        v.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
        v.setFocusable(false);
        if (stage) v.setTranslationX(getResources().getDisplayMetrics().widthPixels * 2f);
        ui.picture.addView(v, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        return v;
    }

    private void listen(VideoView owner) {
        owner.setOnPreparedListener(mp -> {
            if (video != owner || !started) return;
            decoder = mp; appliedSpeed = 1f;
            prepared = true;
            ui.state(null, null);
            if (position > 0 && (mp.getDuration() <= 0 || position < mp.getDuration()))
                mp.seekTo(position, MediaPlayer.SEEK_CLOSEST);
            startIfReady();
            updateClock();
        });
        owner.setOnErrorListener((mp, what, extra) -> {
            if (video != owner || !started) return true;
            decoder = null; prepared = false; endHold();
            ui.gestureHint(null);
            if (shared != null) {
                ignoreShared = true; toast("本地缓冲暂不可用，正在切回片源"); open();
            } else if (offline != null) ui.state("系统播放器无法播放此文件，可在「我的下载」中另存后打开", "重试");
            else if (!proxied) { proxied = true; open(); }
            else ui.state("播放失败（" + what + " / " + extra + "）", "重试");
            updateClock();
            return true;
        });
        owner.setOnCompletionListener(mp -> {
            if (video != owner || !started) return;
            cancelSwitch();
            boosted = false; ui.gestureHint(null);
            completed = true; position = 0;
            library.edit().remove(episode.key).apply();
            ui.state("本集已播完", "重新播放");
            ui.reveal(); updateClock();
        });
    }

    private void startIfReady() {
        if (resumed && prepared && (shouldPlay || boosted) && !completed) {
            if (!focused) focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (focused) {
                if (!video.isPlaying()) video.start();
                applySpeed();
            }
        }
    }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
    private boolean landscape() { return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE; }
    void toggleFull() {
        if (!locked) setRequestedOrientation(landscape() ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }
    void toggleLock() {
        if (!landscape()) return;
        locked = !locked;
        setRequestedOrientation(locked ? ActivityInfo.SCREEN_ORIENTATION_LOCKED : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        updateMode();
    }
    private void systemBars() {
        Window window = getWindow();
        boolean full = landscape();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController bars = window.getInsetsController();
            if (bars != null) {
                bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if (full) bars.hide(WindowInsets.Type.systemBars());
                else bars.show(WindowInsets.Type.systemBars());
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (full) flags |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            window.getDecorView().setSystemUiVisibility(flags);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = window.getAttributes();
            int cutout = full ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            if (lp.layoutInDisplayCutoutMode != cutout) { lp.layoutInDisplayCutoutMode = cutout; window.setAttributes(lp); }
        }
    }
    private void updateMode() { endHold(); systemBars(); ui.mode(landscape(), locked); }
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (!landscape()) locked = false;
        if (ui.panelOpen()) closePanel();
        updateMode();
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (ui != null) { if (hasFocus) systemBars(); else ui.cancelPictureGesture(); }
    }
    @Override public void onBackPressed() {
        if (locked) { ui.reveal(); return; }
        if (ui != null && ui.panelOpen()) { closePanel(); return; }
        if (landscape()) { toggleFull(); return; }
        super.onBackPressed();
    }

    private void refreshEpisode() {
        ui.episode(episode.title, list.catalog != null && (list.film == null || list.film.items.size() > 1), offline != null);
    }
    void download() { Downloads.enqueue(this, origin, episode.key, episode.url, episode.filename); }
    void chooseDownloads() {
        if (locked || !landscape()) return;
        cancelSwitch();
        ui.showPanel(new EpisodeDownloadPicker(this, downloads, origin, list.episodes, episode, this::closePanel), true);
    }
    void retry() {
        if (locked) return;
        cancelSwitch();
        proxied = ignoreShared = false; shouldPlay = true; open();
    }
    void togglePlay() {
        if (locked) return;
        if (completed) { retry(); return; }
        shouldPlay = !shouldPlay;
        if (prepared && !shouldPlay) video.pause(); else startIfReady();
        updateClock(); ui.reveal();
    }
    int duration() { return prepared ? Math.max(0, video.getDuration()) : 0; }
    void seek(int thousandths) {
        seekToPosition((int)((long)duration() * thousandths / 1000));
    }
    int playbackPosition() { return prepared ? video.getCurrentPosition() : position; }
    void seekToPosition(int milliseconds) {
        if (!prepared || decoder == null || locked || duration() <= 0) return;
        int target = Math.max(0, Math.min(duration(), milliseconds));
        completed = false;
        decoder.seekTo(target, MediaPlayer.SEEK_CLOSEST);
        ui.state(null, null);
        startIfReady(); ui.reveal();
    }
    void selectSpeed(float speed) {
        closePanel();
        selectedSpeed = speed;
        if (!prepared || !video.isPlaying() || applySpeed()) {
            library.edit().putFloat("playbackSpeed", speed).apply();
        }
        ui.speed(selectedSpeed);
    }
    private boolean applySpeed() {
        float rate = boosted ? 2f : selectedSpeed;
        if (decoder == null || appliedSpeed == rate) return true;
        try {
            decoder.setPlaybackParams(decoder.getPlaybackParams().setPitch(1f).setSpeed(rate));
            appliedSpeed = rate;
            return true;
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException e) {
            if (!boosted) {
                selectedSpeed = appliedSpeed;
                library.edit().putFloat("playbackSpeed", selectedSpeed).apply();
                ui.speed(selectedSpeed);
            }
            toast("当前片源无法使用此倍速");
            return false;
        }
    }
    void beginHold() {
        if (!landscape() || locked || !prepared || completed || !resumed || decoder == null) return;
        boosted = true;
        startIfReady();
        if (focused && appliedSpeed == 2f) ui.gestureHint("2× 快进");
        else endHold();
    }
    void endHold() {
        if (!boosted) return;
        boosted = false;
        ui.gestureHint(null);
        if (!prepared || decoder == null) return;
        if (resumed && shouldPlay && focused) startIfReady();
        else video.pause();
    }
    private void updateClock() {
        ui.progress(playbackPosition(), duration(), prepared && video.isPlaying());
    }

    void chooseEpisode() {
        if (locked) return;
        cancelSwitch();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 12);
        box.setPadding(pad, pad, pad, pad);
        box.setBackground(Ui.box(this, Ui.BG, 16));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(this, "选集 · 共 " + list.episodes.size() + " 集", 18, Ui.INK, true),
                new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(Ui.chip(this, "关闭", false, this::closePanel));
        box.addView(head);
        GridView grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(Ui.dp(this, 75));
        grid.setHorizontalSpacing(Ui.dp(this, 6)); grid.setVerticalSpacing(Ui.dp(this, 6));
        grid.setPadding(0, pad, 0, 0);
        grid.setAdapter(new BaseAdapter() {
            public int getCount() { return list.episodes.size(); }
            public PlayerPlaylist.Episode getItem(int i) { return list.episodes.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int i, View old, ViewGroup parent) {
                PlayerPlaylist.Episode e = getItem(i);
                boolean current = episode == e;
                TextView t = old == null ? Ui.text(PlayerActivity.this, "", 14, Ui.INK, false) : (TextView)old;
                String label = "第 " + e.number + " 集";
                t.setText(label); t.setGravity(Gravity.CENTER); t.setMinHeight(Ui.dp(PlayerActivity.this, 46));
                t.setTextColor(current ? Ui.BG : Ui.INK); t.setBackground(Ui.box(PlayerActivity.this, current ? Ui.ACCENT : Ui.SURFACE, 10));
                t.setContentDescription(label + (current ? "，当前集" : ""));
                t.setSelected(current);
                return t;
            }
        });
        grid.setOnItemClickListener((p, v, i, id) -> {
            closePanel();
            PlayerPlaylist.Episode next = list.episodes.get(i);
            if (next == episode) return;
            savePosition(); episode = next; position = library.getInt(next.key, 0);
            list.remember(library, i);
            proxied = ignoreShared = false; shouldPlay = true; open();
        });
        box.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
        ui.showPanel(box, true);
        grid.setSelection(list.episodes.indexOf(episode));
    }

    void chooseSource() {
        if (locked || list.catalog == null) return;
        cancelSwitch();
        if (list.film != null) { showSources(); return; }
        final PlayerPlaylist current = list;
        int version = selectionVersion;
        TextView loading = Ui.chip(this, "正在查找同名来源…　取消", false, this::closePanel);
        ui.showPanel(loading, false);
        lookup = network.submit(() -> {
            try {
                JSONArray hits = api.search(current.item.getString("name"), current.catalog).getJSONArray("list");
                FilmGroup group = FilmGroup.forItem(hits, current.item, current.catalog);
                runOnUiThread(() -> {
                    if (version != selectionVersion) return;
                    current.film = group;
                    showSources();
                });
            } catch (Exception e) { lookupFailed(version, "无法读取其他来源"); }
        });
    }
    private void showSources() {
        if (list.film == null || list.film.items.size() < 2) {
            closePanel(); refreshEpisode(); toast("其他点播源未找到同名资源"); return;
        }
        sheet = new SwitchSheet(this, list.film, list.item, list.catalog, probes, posters, this::switchSource, this::closePanel);
        ui.showPanel(sheet.content, false);
    }
    void closePanel() {
        sheet = null;
        probes.cancel();
        cancelSwitch();
        ui.dismissPanel();
    }
    private void cancelSwitch() {
        selectionVersion++;
        if (lookup != null) lookup.cancel(true);
        lookup = null;
        handler.removeCallbacks(switchTimeout);
        if (alignment != null) { handler.removeCallbacks(alignment); alignment = null; }
        if (staging != null) {
            VideoView old = staging; staging = null;
            old.stopPlayback(); ui.picture.removeView(old);
        }
    }
    private void lookupFailed(int version, String reason) {
        runOnUiThread(() -> { if (version == selectionVersion) switchFailed(reason); });
    }
    private void switchFailed(String reason) { closePanel(); toast(reason + "，已保留原片源"); }
    private void switchSource(JSONObject hit) {
        final PlayerPlaylist current = list;
        final int index = current.episodes.indexOf(episode), version = selectionVersion;
        JSONObject source = current.catalog.sourceFor(hit);
        toast("正在准备 " + source.optString("name"));
        lookup = network.submit(() -> {
            try {
                JSONArray urls = api.detail(hit.getString("vodId"), source).getJSONArray("episodes");
                if (index >= urls.length()) { lookupFailed(version, "该来源缺少当前集"); return; }
                PlayerPlaylist next = new PlayerPlaylist(hit, source, urls, current.film, current.catalog);
                runOnUiThread(() -> { if (version == selectionVersion) stage(next, index, false); });
            } catch (Exception e) { lookupFailed(version, "新片源详情加载失败"); }
        });
    }

    /** Prepare and seek the alternate decoder while the original picture and audio keep running. */
    private void stage(PlayerPlaylist next, int index, boolean relay) {
        PlayerPlaylist.Episode target = next.episodes.get(index);
        VideoView candidate = makeVideo(true);
        staging = candidate;
        Downloads.Entry entry = downloads.episode(origin, target.key);
        File local = entry == null ? null : downloads.file(entry);
        candidate.setOnErrorListener((mp, what, extra) -> {
            if (staging == candidate) {
                cancelSwitch();
                if (local == null && !relay) stage(next, index, true);
                else switchFailed("新片源无法播放");
            }
            return true;
        });
        candidate.setOnPreparedListener(mp -> {
            if (staging != candidate) return;
            mp.setVolume(0f, 0f);
            candidate.start();
            SourceAlignment nextAlignment = new SourceAlignment(mp, () -> commitSource(candidate, next, index, relay, local, mp));
            alignment = nextAlignment;
            // VideoView still reads the decoder after this listener returns. A rejected
            // candidate can only be released once the framework has finished preparing it.
            handler.post(() -> { if (alignment == nextAlignment) nextAlignment.seek(); });
        });
        candidate.setOnCompletionListener(mp -> {
            if (staging == candidate) switchFailed("新片源已到片尾");
        });
        handler.postDelayed(switchTimeout, 30000);
        if (local != null) candidate.setVideoPath(local.getAbsolutePath());
        else playUrl(candidate, target.url, relay);
    }

    // Some decoders report the requested seek time until the first decoded frames arrive.
    // Compare the muted replacement's running clock with the still-visible player's clock.
    private final class SourceAlignment implements Runnable {
        private static final int SAMPLE_MS = 100, VERIFY_MS = 600, TOLERANCE_MS = 650;
        private final MediaPlayer mp;
        private final Runnable ready;
        private int attempts, firstPosition;
        private long firstSample, seekCompleted;
        private float speed = 1f;

        SourceAlignment(MediaPlayer mp, Runnable ready) { this.mp = mp; this.ready = ready; }

        private int currentPosition() { return prepared ? video.getCurrentPosition() : position; }

        void seek() {
            int target = currentPosition();
            int duration = mp.getDuration();
            if ((duration > 0 && target >= duration) || ++attempts > 2) {
                switchFailed("新片源无法对齐当前进度"); return;
            }
            boolean advancing = prepared && video.isPlaying();
            float rate = advancing ? appliedSpeed : 1f;
            if (rate != speed) {
                try {
                    mp.setPlaybackParams(mp.getPlaybackParams().setPitch(1f).setSpeed(rate));
                    speed = rate;
                }
                catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException ignored) { }
            }
            // Let a paused replacement warm up just before the frame we want to hold.
            if (!advancing) target = Math.max(0, target - VERIFY_MS - SAMPLE_MS);
            firstSample = 0;
            mp.setOnSeekCompleteListener(done -> {
                if (alignment != this) return;
                done.setOnSeekCompleteListener(null);
                seekCompleted = SystemClock.elapsedRealtime();
                handler.postDelayed(this, SAMPLE_MS);
            });
            mp.seekTo(target, MediaPlayer.SEEK_CLOSEST);
        }

        @Override public void run() {
            if (alignment != this) return;
            long now = SystemClock.elapsedRealtime();
            int actual = mp.getCurrentPosition(), expected = currentPosition();
            if (Math.abs((long)actual - expected) <= TOLERANCE_MS && mp.isPlaying()) {
                if (firstSample == 0) { firstSample = now; firstPosition = actual; }
                if (now - firstSample >= VERIFY_MS && actual > firstPosition) {
                    ready.run();
                    return;
                }
            } else {
                firstSample = 0;
                if (now - seekCompleted >= 1200) { seek(); return; }
            }
            handler.postDelayed(this, SAMPLE_MS);
        }
    }
    private void commitSource(VideoView candidate, PlayerPlaylist next, int index, boolean relay, File local, MediaPlayer mp) {
        handler.removeCallbacks(switchTimeout);
        ui.cancelPictureGesture(); savePosition();
        float candidateSpeed = alignment.speed;
        alignment = null;
        lookup = null;
        staging = null;
        VideoView previous = video;
        video = candidate;
        previous.stopPlayback();
        ui.picture.removeView(previous);
        clearBridge();
        video.setTranslationX(0);
        listen(video);
        list = next; episode = next.episodes.get(index);
        offline = local; proxied = relay; ignoreShared = completed = false;
        decoder = mp; appliedSpeed = candidateSpeed;
        if (!resumed || !shouldPlay || !focused) video.pause();
        prepared = true; position = video.getCurrentPosition();
        try { list.save(library, playlistId); } catch (JSONException ignored) { }
        list.remember(library, index);
        library.edit().putInt(episode.key, position).apply();
        setResult(RESULT_OK, new Intent().putExtra("playlist", playlistId));
        refreshEpisode(); ui.state(null, null); startIfReady(); updateClock(); ui.reveal();
        mp.setVolume(1f, 1f);
        onDownloadChanged();
    }
    private void playUrl(VideoView target, String url, boolean relay) {
        Uri uri = Uri.parse(relay ? origin + "/api/proxy?url=" + LibreApi.encode(url) : url);
        target.setVideoURI(uri, relay ? Collections.singletonMap("android-allow-cross-domain-redirect", "0") : null);
    }

    private void clearBridge() {
        streamVersion++;
        if (bridge != null) bridge.close();
        bridge = null; shared = null; waiting = false;
    }
    private void onDownloadChanged() {
        if (!started || completed || video == null || staging != null) return;
        Downloads.Entry e = downloads.episode(origin, episode.key);
        boolean running = e != null && Downloads.RUNNING.equals(e.status);
        boolean done = e != null && Downloads.DONE.equals(e.status);
        PlaybackBridge.Media ready = downloads.playing(e);
        boolean useBuffer = !ignoreShared && ready != null && ready != shared && (!prepared || e.current > 0);
        if ((waiting && (ready != null || !running)) || useBuffer || (shared != null && !running && !done)) {
            savePosition(); open();
        }
    }
    private void open() {
        ui.cancelPictureGesture(); decoder = null; ui.gestureHint(null);
        clearBridge(); video.stopPlayback();
        prepared = completed = false;
        Downloads.Entry entry = downloads.episode(origin, episode.key);
        offline = entry != null && Downloads.DONE.equals(entry.status) ? downloads.file(entry) : null;
        refreshEpisode();
        ui.state(proxied ? "正在通过服务器重试…" : "正在打开视频…", null);
        updateClock();
        if (offline != null) { video.setVideoPath(offline.getAbsolutePath()); return; }
        if (!ignoreShared && entry != null && Downloads.RUNNING.equals(entry.status)) {
            shared = downloads.playing(entry);
            if (shared == null) {
                waiting = true; ui.state("正在准备本集的下载缓冲…", null); return;
            }
            ui.state("正在从下载缓冲播放…", null);
            final PlaybackBridge.Media source = shared;
            int version = streamVersion;
            network.execute(() -> {
                try {
                    PlaybackBridge next = new PlaybackBridge(source);
                    runOnUiThread(() -> {
                        if (streamVersion != version) { next.close(); return; }
                        bridge = next; video.setVideoURI(Uri.parse(next.url()));
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> { if (streamVersion == version) { ignoreShared = true; open(); } });
                }
            });
            return;
        }
        Uri media = Uri.parse(episode.url);
        if (!("http".equals(media.getScheme()) || "https".equals(media.getScheme()))) {
            ui.state("无效的剧集地址", "重试"); return;
        }
        playUrl(video, episode.url, proxied);
    }
    private void savePosition() {
        if (!prepared || completed) return;
        int at = video.getCurrentPosition();
        if (at > 0) { position = at; library.edit().putInt(episode.key, at).apply(); }
    }
    @Override protected void onStart() {
        super.onStart();
        if (ui == null) return;
        started = true; downloads.listeners.add(downloadChanged);
        if (completed) ui.state("本集已播完", "重新播放"); else open();
        handler.postDelayed(checkpoint, 5000); handler.post(clock);
    }
    @Override protected void onPause() {
        resumed = false; savePosition();
        cancelSwitch();
        if (ui != null) ui.cancelPictureGesture();
        if (prepared && !completed) video.pause();
        super.onPause();
    }
    @Override protected void onResume() { super.onResume(); resumed = true; startIfReady(); }
    @Override protected void onStop() {
        started = false;
        if (ui != null) {
            closePanel(); downloads.listeners.remove(downloadChanged); clearBridge();
            handler.removeCallbacks(checkpoint); handler.removeCallbacks(clock);
            decoder = null; prepared = false; video.stopPlayback(); focused = false; audio.abandonAudioFocusRequest(focus);
        }
        super.onStop();
    }
    @Override protected void onDestroy() {
        if (probes != null) probes.close();
        if (posters != null) posters.close();
        network.shutdownNow(); super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (episode == null) return;
        savePosition(); out.putString("key", episode.key); out.putInt("position", position);
        out.putBoolean("playing", shouldPlay); out.putBoolean("proxied", proxied);
        out.putBoolean("completed", completed); out.putBoolean("locked", locked);
    }
}
