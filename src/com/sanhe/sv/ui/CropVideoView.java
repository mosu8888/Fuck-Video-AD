package com.sanhe.sv.ui;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;

import java.util.Map;

/**
 * Full-screen fitted player built on TextureView + MediaPlayer.
 *
 * IMPORTANT: this view is NEVER made INVISIBLE/GONE while a clip is loading.
 * An invisible TextureView does not deliver onSurfaceTextureUpdated / rendering callbacks
 * (this was the v1.4/v1.5 "cover never goes away, nothing plays" bug), so the previous
 * clip's frame is hidden with a plain black overlay (frameMask, owned by FeedPage) instead.
 */
public class CropVideoView extends TextureView implements TextureView.SurfaceTextureListener {
    public interface Listener {
        void onReady();                 // prepared, playback about to start
        void onBuffering(boolean buffering);
        void onError(String message);
        void onFirstFrame();            // the new clip has actually painted (or is about to paint) its first frame
        void onVideoSize(int w, int h); // picture size of the current clip is known / changed (for the rotation policy)
        default void onCompletion() {}  // v3.3: playback reached the end (never fires while looping)
    }

    private MediaPlayer player;
    private Surface surface;            // kept so it can be released with the player
    private String url;
    private Map<String, String> headers;
    private Listener listener;
    private boolean surfaceReady = false;
    private boolean prepared = false;
    private boolean wantPlay = false;
    private boolean released = false;
    private boolean frameFired = false;  // onFirstFrame already reported for the current source
    private boolean looping = true;      // v3.3: live rooms never loop
    private int startPosMs = 0;          // v3.5: resume position applied as soon as the new source is prepared
    private int videoW = 0, videoH = 0;
    // v6.0: 响度归一 state — one LoudnessEnhancer per audio session, reset on every clip switch
    private android.media.audiofx.LoudnessEnhancer enhancer;
    private android.media.audiofx.DynamicsProcessing dynProc;   // v15.4: 实时压缩器
    private int audioGen = 0;            // bumped whenever the clip / player changes; stale probe results are dropped
    private int appliedBoostMb = 0;
    private float appliedVolume = 1f;
    private int loudAppliedGen = -1;     // v7.6: 这一路音频已经应用过增益的 gen（避免 cached + async 重复应用）
    // v8.4: 动态响度包络（随播放位置逐窗变化，tick 每 200ms 调一次，每次最多变 1.2 dB）
    private float[] envGain = null;
    private int envStepMs = 100, envOffsetMs = 200;
    private float envAppliedDb = 0f;
    private boolean envActive = false;
    // v8.4: 卡顿诊断
    private long prepAtMs = 0, stallStartAt = 0, stallTotalMs = 0;
    private int stallCount = 0;
    private boolean stallActive = false;
    private String warmTag = "none";
    private String clipKey = "";         // v6.7: 响度归一的缓存键（视频 key），由 FeedPage 在 setSource 前设置
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable progressTick;
    private Runnable frameTick;        // v5.6: called on the main thread for every frame the player paints
    /** If the player says "prepared + started" but no frame callback arrives within this delay, treat it as first frame anyway. */
    private static final long FIRST_FRAME_FALLBACK_MS = 900;

    // ---- v7.8: pinch zoom ----
    // Zooming is now done by scaling / translating the TextureView itself (plain RenderNode properties,
    // pivot fixed at 0,0), NOT by calling TextureView.setTransform() on every finger event any more:
    // setTransform pushes a new texture-layer matrix into RenderThread several times per frame and made
    // the pinch lag behind the fingers.  Mapping of a view-space point p:  p' = zoom * p + (zoomTx, zoomTy).
    // The letterbox fit matrix is still applied with setTransform (applyCrop) and stays untouched.
    public static final float MIN_ZOOM = 1f, MAX_ZOOM = 5f;
    private float zoom = 1f, zoomTx = 0f, zoomTy = 0f;
    private boolean zoomApplyPosted = false;
    private android.animation.ValueAnimator zoomAnim;
    private final Runnable zoomApplyRun = new Runnable() { @Override public void run() {
        zoomApplyPosted = false;
        applyZoomProps();
    }};

    public CropVideoView(Context c) {
        super(c);
        setSurfaceTextureListener(this);
        setOpaque(true);
        setVisibility(View.VISIBLE);
        setPivotX(0f);            // v7.8: scale/translate maths assumes pivot at the top-left corner
        setPivotY(0f);
    }

    private final Runnable fallbackFrame = new Runnable() { @Override public void run() {
        if (player != null && prepared && wantPlay) fireFirstFrame();
    }};

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (player == null || !prepared) return;
            if (progressTick != null) progressTick.run();
            stepEnvGain();                       // v8.4: 动态响度包络
            main.postDelayed(this, 200);
        }
    };

    public void setListener(Listener l) { this.listener = l; }

    /** v3.3: loop short clips (default) or stop at the end (live rooms). */
    public void setLooping(boolean b) { looping = b; try { if (player != null) player.setLooping(b); } catch (Throwable ignored) {} }

    /** v3.5: start the next source at this position (ms) instead of 0 — used when resuming after a link refresh. */
    public void setStartPositionMs(int ms) { this.startPosMs = ms < 0 ? 0 : ms; }

    /** v6.7: 当前视频的 key（缓存响度归一结果用）；在 setSource 之前调用。 */
    public void setClipKey(String key) { clipKey = key == null ? "" : key; }

    private boolean launchHold = false;   // 启动页期间只允许 prepare/预加载，禁止真正 start 播放

    public void setLaunchHold(boolean hold) {
        launchHold = hold;
        if (hold) {
            wantPlay = false;
            try { if (player != null && prepared && player.isPlaying()) player.pause(); } catch (Throwable ignored) {}
        }
        // 解除 hold 不在这里自动播放，由 FeedPage 在启动页视图完全移除后调用 play()
    }

    public void setSource(String url, Map<String, String> headers) {
        this.url = url;
        this.headers = headers;
        prepared = false; frameFired = false; videoW = 0; videoH = 0;
        resetZoom();                    // every new clip starts back at 1x
        // v4.7: player + Surface are reused across clips (see startPlayer); only stop the old clip's output
        releaseClip();
        wantPlay = !launchHold;         // 启动页 hold 时仍 prepare，但不自动播放
        // NOTE: visibility is intentionally left VISIBLE; the black frameMask in FeedPage
        // covers the old frame until onFirstFrame arrives.
        // v3.2 flash fix: the TextureView keeps the PREVIOUS clip's last buffer until the new
        // player paints. Make the view fully transparent for that window (alpha 0 still receives
        // frames, unlike INVISIBLE/GONE) so a stale frame of another clip can never show up,
        // and let fireFirstFrame() bring it back the moment the new picture is really there.
        setAlpha(0f);
        if (url == null || url.isEmpty()) return;
        if (!surfaceReady) return;   // will be started from onSurfaceTextureAvailable
        startPlayer();
    }

    /** True once the current clip has reported its first frame (or the fallback fired). */
    public boolean hasFrame() { return frameFired; }

    /** True when the loaded clip is a landscape video (wider than tall). False until its size is known. */
    public boolean isLandscape() { return videoW > 0 && videoH > 0 && videoW > videoH; }

    // v5.0: picture size of the clip on screen (0,0 until the player reports it) — used by the landscape reflection
    public int getVideoWidth() { return videoW; }
    public int getVideoHeight() { return videoH; }

    public void play() {
        if (launchHold) { wantPlay = false; return; }
        wantPlay = true;
        if (player == null || !prepared) {
            // surface was recreated (or not ready yet) while this clip is the current one: (re)start it
            if (url != null && surfaceReady && !released && !loading) startPlayer();
            return;
        }
        try { if (prepared && !player.isPlaying()) player.start(); } catch (Throwable ignored) {}
    }

    // ---- v6.3: state probes + recovery (used by FeedPage when the page/app comes back to the foreground) ----
    public boolean hasPlayer() { return player != null; }
    public boolean isPrepared() { return prepared; }
    public boolean isPreparing() { return loading; }
    public boolean hasSurface() { return surfaceReady; }
    public boolean wantsPlay() { return wantPlay; }
    public boolean hasSource() { return url != null && url.length() > 0; }
    public int startPositionMs() { return startPosMs; }

    /**
     * v6.3: continue the CURRENT clip after the page/app came back to the foreground.
     * - player alive + prepared   -> player.start() (keeps the position)
     * - player gone / not ready   -> (re)build it at startPosMs (saved when the surface was destroyed)
     * - prepare in flight / surface not back yet -> returns false now; onPrepared / onSurfaceTextureAvailable
     *   will start it because wantPlay is left true.
     */
    public boolean recover() {
        if (launchHold || released || url == null) return false;
        wantPlay = true;
        if (player != null && prepared) {
            try {
                if (!player.isPlaying()) player.start();
                return true;
            } catch (Throwable t) {
                try { player.start(); return true; } catch (Throwable ignored) {}
            }
        }
        if (loading) return false;          // prepareAsync in flight -> onPrepared starts it (wantPlay=true)
        if (!surfaceReady) return false;    // surface not back yet -> onSurfaceTextureAvailable starts it
        startPlayer();
        return true;
    }

    public void pause() {
        wantPlay = false;
        try { if (player != null && prepared && player.isPlaying()) player.pause(); } catch (Throwable ignored) {}
    }

    public boolean isPlaying() {
        try { return player != null && prepared && player.isPlaying(); } catch (Throwable e) { return false; }
    }

    /** v5.6: per-frame callback (every onSurfaceTextureUpdated) — drives the live reflection. */
    public void setFrameListener(Runnable r) { this.frameTick = r; }

    /** Called on the main thread roughly every 200 ms while this clip is loaded. */
    public void setProgressListener(Runnable tick) { this.progressTick = tick; }

    public int getDurationMs() {
        try { return player != null && prepared ? player.getDuration() : 0; } catch (Throwable e) { return 0; }
    }

    public int getPositionMs() {
        try { return player != null && prepared ? player.getCurrentPosition() : 0; } catch (Throwable e) { return 0; }
    }

    /** v4.4: jump to a position (drag-to-seek). Ignored while nothing is prepared. */
    public void seekToMs(int ms) {
        if (ms < 0) ms = 0;
        startPosMs = ms;
        try { if (player != null && prepared) player.seekTo(ms); } catch (Throwable ignored) {}
    }

    /** v4.4: playback speed (2.5x while the picture is held, back to 1x on release). */
    public void setSpeed(float speed) {
        if (speed <= 0f) speed = 1f;
        try {
            if (player != null && prepared && android.os.Build.VERSION.SDK_INT >= 23) {
                android.media.PlaybackParams pp = player.getPlaybackParams();
                if (pp == null) pp = new android.media.PlaybackParams();
                pp.setSpeed(speed);
                player.setPlaybackParams(pp);
            }
        } catch (Throwable ignored) {}
    }

    public void stop() {
        wantPlay = false;
        releasePlayer();
        prepared = false; frameFired = false; videoW = 0; videoH = 0;
    }

    private boolean loading = false;     // v4.7: prepareAsync is in flight for the current source

    /** v4.7: full teardown — only for stop(), surface loss and destroy(). */
    private void releasePlayer() {
        releaseWarm();                   // v8.2: 一并丢掉预热播放器
        loading = false;
        prepared = false;               // v6.3: a released player can never be 'prepared' (stale flag blocked surface rebuilds)
        final MediaPlayer p = player;
        player = null;
        final android.media.audiofx.LoudnessEnhancer e = enhancer; enhancer = null;
        final android.media.audiofx.DynamicsProcessing d = dynProc; dynProc = null;
        audioGen++;
        main.removeCallbacks(fallbackFrame);
        main.removeCallbacks(tick);
        if (p != null) { detachFromSurfaceSync(p); clearListeners(p); }
        disposeAsync(p, e, d);           // 后台释放，不卡调用线程
        final Surface s = surface;
        surface = null;
        if (s != null) { try { s.release(); } catch (Throwable ignored) {} }
    }

    private static void clearListeners(MediaPlayer p) {
        try { p.setOnPreparedListener(null); p.setOnErrorListener(null); p.setOnInfoListener(null); p.setOnVideoSizeChangedListener(null); p.setOnBufferingUpdateListener(null); p.setOnCompletionListener(null); } catch (Throwable ignored) {}
    }

    // 切条时旧 MediaPlayer / 音效器的 reset/release 放到单线程后台串行做，主线程只做摘引用。
    // 实测主线程同步 reset()+release() 旧播放器会等解码器/AudioFlinger 退出，卡住 3 秒左右。
    private static final java.util.concurrent.ExecutorService disposePool = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<Runnable>(),
            new java.util.concurrent.ThreadFactory() { @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "mp-dispose"); t.setDaemon(true); return t;
            }});

    private static void disposeAsync(final MediaPlayer p, final android.media.audiofx.LoudnessEnhancer e,
                                     final android.media.audiofx.DynamicsProcessing d) {
        if (p == null && e == null && d == null) return;
        disposePool.execute(new Runnable() { @Override public void run() {
            if (e != null) { try { e.setEnabled(false); } catch (Throwable ignored) {} try { e.release(); } catch (Throwable ignored) {} }
            if (d != null) { try { d.setEnabled(false); } catch (Throwable ignored) {} try { d.release(); } catch (Throwable ignored) {} }
            if (p != null) {
                try { p.reset(); } catch (Throwable ignored) {}
                try { p.release(); } catch (Throwable ignored) {}
            }
        }});
    }

    // 在主线程轻量解绑旧播放器（静音 + 脱离共享 Surface + 暂停），保证新播放器 setSurface 之前
    // 旧播放器已不再往同一个 Surface 解码（双播放端共用 Surface 会直接报 -38 INVALID_OPERATION）。
    // 重型的 reset/release 仍交给后台 disposePool。
    private static void detachFromSurfaceSync(MediaPlayer p) {
        if (p == null) return;
        try { p.setVolume(0f, 0f); } catch (Throwable ignored) {}
        try { p.setSurface(null); } catch (Throwable ignored) {}
        try { p.pause(); } catch (Throwable ignored) {}
    }

    /**
     * v4.7: per-clip switch WITHOUT releasing the player or the Surface.
     * The SurfaceTexture is owned by this TextureView and survives for the whole page, so the old code that
     * released the Surface and created a new MediaPlayer for every swipe only added allocation + surface
     * binding work on the critical path. Now the same MediaPlayer is reset() and re-pointed at the next
     * source, and the same Surface is handed back to it.
     */
    private void releaseClip() {
        loading = false;
        prepAtMs = 0; stallStartAt = 0; stallTotalMs = 0; stallCount = 0; stallActive = false; warmTag = "none";
        main.removeCallbacks(fallbackFrame);
        main.removeCallbacks(tick);
        // 旧播放器与旧音效器直接摘下来交给后台释放；主线程绝不再同步 reset/release。
        final MediaPlayer p = player; player = null;
        final android.media.audiofx.LoudnessEnhancer e = enhancer; enhancer = null;
        final android.media.audiofx.DynamicsProcessing d = dynProc; dynProc = null;
        audioGen++;
        appliedBoostMb = 0; appliedVolume = 1f; loudAppliedGen = -1;
        envGain = null; envActive = false; envAppliedDb = 0f;
        if (p != null) { detachFromSurfaceSync(p); clearListeners(p); }
        disposeAsync(p, e, d);
        prepared = false;
    }

    /** v6.0: back to a neutral volume (1.0, no enhancer). Every clip starts from here so no gain can leak over. */
    private void resetAudioLevel(boolean restorePlayerVolume) {
        audioGen++;
        final android.media.audiofx.LoudnessEnhancer e = enhancer;
        final android.media.audiofx.DynamicsProcessing d = dynProc; dynProc = null;
        enhancer = null;
        appliedBoostMb = 0;
        appliedVolume = 1f;
        loudAppliedGen = -1;
        envGain = null; envActive = false; envAppliedDb = 0f;
        if (e != null || d != null) disposeAsync(null, e, d);
        if (restorePlayerVolume && player != null) {
            try { player.setVolume(1f, 1f); } catch (Throwable ignored) {}
        }
    }

    /** v7.6: 缓存里已有这一条的增益 → 在第一帧出声之前就应用（预取/预热阶段通常已经算好）。 */
    private void applyCachedLoudness(MediaPlayer m) {
        if (m == null) return;
        final String u = url;
        if (u == null || u.isEmpty()) return;
        final String ck = clipKey == null || clipKey.isEmpty() ? u : clipKey;
        final com.sanhe.sv.media.LoudnessProbe.Result cached = com.sanhe.sv.media.LoudnessProbe.cacheGet(ck);
        if (cached != null) applyLoudness(m, audioGen, u, cached, "pre");
    }

    /** v6.0/v7.6: ask the background probe for this clip's loudness, then apply it only if the same clip is still loaded. */
    private void startLoudnessProbe(final MediaPlayer m, final String u, final Map<String, String> hd) {
        if (u == null || u.isEmpty()) return;
        final int gen = audioGen;
        final String ck = clipKey == null || clipKey.isEmpty() ? u : clipKey;   // v6.7: 按视频 key 缓存
        // v8.5: 直播流（m3u8 / flv）系统提取器读不了，直接跳过响度探测 —— 以前每次都失败报 "Failed to instantiate extractor"
        if (ck.contains("m3u8") || ck.contains(".flv") || u.contains(".m3u8") || u.contains(".flv")) {
            try { com.sanhe.sv.diag.Diag.dlog("audio", "skip", "key=" + ck + " src=live(hls/flv) 跳过响度探测"); } catch (Throwable ignored) {}
            return;
        }
        final com.sanhe.sv.media.LoudnessProbe.Result cached = com.sanhe.sv.media.LoudnessProbe.cacheGet(ck);
        if (cached != null) { applyLoudness(m, gen, u, cached, "cache"); return; }
        // 远程响度分析会开 MediaExtractor 读取媒体流；延后到起播之后，避免与首帧争抢网络和解码器。
        main.postDelayed(new Runnable() { @Override public void run() {
            if (gen != audioGen || player != m || !prepared) return;
            try {
                com.sanhe.sv.media.LoudnessProbe.submit(getContext(), ck, u, hd, new com.sanhe.sv.media.LoudnessProbe.Callback() {
                    @Override public void done(final com.sanhe.sv.media.LoudnessProbe.Result r) {
                        main.post(new Runnable() { @Override public void run() {
                            if (gen != audioGen || player != m || !prepared) return;
                            applyLoudness(m, gen, u, r, "async");
                        } });
                    }
                });
            } catch (Throwable ignored) {}
        }}, 1200L);
    }

    /**
     * v7.6: 应用增益。
     *   gain<0（太响）：MediaPlayer.setVolume 衰减；
     *   gain>0（太轻）：LoudnessEnhancer（挂在这个 MediaPlayer 的 audioSessionId 上）提升，并回读 getTargetGain/getEnabled 写日志确认。
     * 同一路音频（gen）只应用一次（pre/cache/async 谁先到谁生效）。
     */
    // v15.4: DynamicsProcessing 实时压缩+限幅，响的压下去、轻的靠 postGain 抬起来
    private void startDynProc(MediaPlayer m) {
        try {
            if (dynProc != null) { android.media.audiofx.DynamicsProcessing od = dynProc; dynProc = null; disposeAsync(null, null, od); }
            android.media.audiofx.DynamicsProcessing.Config cfg =
                new android.media.audiofx.DynamicsProcessing.Config.Builder(
                    android.media.audiofx.DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION,
                    2, false, 0, true, 1, false, 0, true).build();
            dynProc = new android.media.audiofx.DynamicsProcessing(0, m.getAudioSessionId(), cfg);
            android.media.audiofx.DynamicsProcessing.Mbc mbc = dynProc.getMbcByChannelIndex(0);
            android.media.audiofx.DynamicsProcessing.MbcBand band = mbc.getBand(0);
            band.setEnabled(true); band.setAttackTime(5f); band.setReleaseTime(120f);
            band.setRatio(4f); band.setThreshold(-24f); band.setKneeWidth(6f);
            band.setPreGain(0f); band.setPostGain(8f);
            mbc.setBand(0, band); mbc.setEnabled(true);
            dynProc.setMbcAllChannelsTo(mbc);
            android.media.audiofx.DynamicsProcessing.Limiter lim = dynProc.getLimiterByChannelIndex(0);
            lim.setEnabled(true); lim.setAttackTime(2f); lim.setReleaseTime(80f);
            lim.setRatio(12f); lim.setThreshold(-3f); lim.setPostGain(0f);
            dynProc.setLimiterAllChannelsTo(lim);
            dynProc.setEnabled(true);
            try { com.sanhe.sv.diag.Diag.log("Audio", "dynProc on=" + dynProc.getEnabled()); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { com.sanhe.sv.diag.Diag.log("Audio", "dynProc err " + t); } catch (Throwable ignored) {}
        }
    }

    private void applyLoudness(MediaPlayer m, int gen, String u, com.sanhe.sv.media.LoudnessProbe.Result r, String src) {
        if (gen != audioGen) return;
        if (loudAppliedGen == gen) return;
        final String ck = clipKey == null || clipKey.isEmpty() ? u : clipKey;
        startDynProc(m);
        if (r == null || !r.ok) {
            try { com.sanhe.sv.diag.Diag.dlog("audio", "skip", "key=" + ck + " src=" + src + " note=" + (r == null ? "null" : r.note) + " (保持原音量)"); } catch (Throwable ignored) {}
            return;
        }
        try {
            float vol = r.volume <= 0f ? 1f : (r.volume > 1f ? 1f : r.volume);
            m.setVolume(vol, vol);              // 1.0 = 原音量；<1 = 衰减
            appliedVolume = vol;
        } catch (Throwable ignored) {}
        float enhGot = -1f; boolean enhOn = false; String enhErr = "";
        float[] env = r.envGainDb;
        boolean envPos = false;
        if (env != null && env.length > 1) {
            for (int i = 0; i < env.length; i++) { if (env[i] > 0.05f) { envPos = true; break; } }
        }
        if (r.boostMb > 0 || envPos) {
            try {
                if (enhancer != null) { try { enhancer.release(); } catch (Throwable ignored) {} enhancer = null; }
                enhancer = new android.media.audiofx.LoudnessEnhancer(m.getAudioSessionId());
                enhancer.setTargetGain(r.boostMb);
                enhancer.setEnabled(true);
                appliedBoostMb = r.boostMb;
                try { enhGot = enhancer.getTargetGain(); } catch (Throwable ignored) {}
                try { enhOn = enhancer.getEnabled(); } catch (Throwable ignored) {}
            } catch (Throwable t) { enhErr = " enhancerErr=" + t; appliedBoostMb = 0; }
        }
        envGain = null; envActive = false; envAppliedDb = 0f;
        if (env != null && env.length > 1) {
            // v8.4: 动态包络：先应用位置 0 的增益，之后由 tick 随位置平滑跟随
            envGain = env;
            envStepMs = r.envStepMs > 0 ? r.envStepMs : 100;
            envOffsetMs = r.envOffsetMs;
            envActive = true;
            envAppliedDb = envGainAt(0);
            applyEnvGain(m, envAppliedDb);
        }
        loudAppliedGen = gen;
        float emin = 0f, emax = 0f;
        if (env != null && env.length > 0) {
            emin = env[0]; emax = env[0];
            for (int i = 1; i < env.length; i++) { if (env[i] < emin) emin = env[i]; if (env[i] > emax) emax = env[i]; }
        }
        try {
            com.sanhe.sv.diag.Diag.dlog("audio", "loud", "APPLIED key=" + ck + " src=" + src
                    + " lufs=" + fmtDb(r.lufsDb) + " rms=" + fmtDb(r.rmsDb) + " peak=" + fmtDb(r.peakDb)
                    + " -> gain=" + fmtDb(r.gainDb) + "dB boost=" + appliedBoostMb + "mB vol=" + fmt2(appliedVolume)
                    + (r.boostMb > 0 ? (" enhTarget=" + fmtDb(enhGot) + "mB enhEnabled=" + enhOn) : "")
                    + " sampled=" + r.sampledMs + "ms segs=" + r.segments + " took=" + r.tookMs + "ms"
                    + (envActive ? (" env=" + env.length + " envRange=" + fmtDb(emin) + ".." + fmtDb(emax) + "dB") : "")
                    + (r.note.isEmpty() ? "" : " note=" + r.note) + enhErr);
        } catch (Throwable ignored) {}
    }

    /** v8.4: 包络在播放位置 posMs 处的目标增益（dB）；节点间线性插值，两端保持不变。 */
    private float envGainAt(int posMs) {
        float[] g = envGain;
        if (g == null || g.length == 0) return 0f;
        float x = (posMs - envOffsetMs) / (float) envStepMs;
        if (x <= 0f) return g[0];
        int i = (int) x;
        if (i >= g.length - 1) return g[g.length - 1];
        float f = x - i;
        return g[i] + (g[i + 1] - g[i]) * f;
    }

    /** 应用一个增益值：正 → LoudnessEnhancer 提升（音量 1）；负 → setVolume 衰减（enhancer 目标 0）。 */
    private void applyEnvGain(MediaPlayer m, float db) {
        if (m == null) return;
        int mb = 0;
        float vol = 1f;
        if (db > 0.05f) { mb = Math.round(db * 100f); }
        else if (db < -0.05f) { float c = db < -20f ? -20f : db; vol = (float) Math.pow(10.0, c / 20.0); }
        try { if (enhancer != null) enhancer.setTargetGain(mb); } catch (Throwable ignored) {}
        appliedBoostMb = mb;
        try {
            if (Math.abs(vol - appliedVolume) > 0.004f) { m.setVolume(vol, vol); appliedVolume = vol; }
        } catch (Throwable ignored) {}
    }

    /** v8.4: 每 200ms 一次，向包络目标值平滑靠近（每步最多 1.2 dB，避免音量台阶）。 */
    private void stepEnvGain() {
        if (!envActive || envGain == null || player == null || !prepared) return;
        float tgt = envGainAt(getPositionMs());
        float d = tgt - envAppliedDb;
        if (d > 1.2f) d = 1.2f; else if (d < -1.2f) d = -1.2f;
        if (Math.abs(d) < 0.01f) return;
        envAppliedDb += d;
        applyEnvGain(player, envAppliedDb);
    }

    private static String fmtDb(float v) { try { return String.format(java.util.Locale.US, "%.1f", v); } catch (Throwable t) { return "" + v; } }
    private static String fmt2(float v) { try { return String.format(java.util.Locale.US, "%.2f", v); } catch (Throwable t) { return "" + v; } }

    // ---------------- v8.2: 下一条「预热播放器」：本地文件预取完成后提前 prepare，滑过去直接开播 ----------------
    private MediaPlayer warmMp = null;
    private String warmUrl = null;
    private boolean warmPrepared = false;
    private boolean warmError = false;

    private static String shortName(String u) {
        if (u == null) return "";
        int i = u.lastIndexOf('/');
        return i >= 0 ? u.substring(i + 1) : u;
    }

    /**
     * v8.2: 给即将上屏的下一条提前把 MediaPlayer prepare 好（只 prepare，不 start、不占屏、不渲染）。
     * 同一地址重复调用无操作；u 为空 或 换了一条 -> 释放旧的预热。
     */
    private String warmFailedUrl = "";
    private long warmRetryAfter = 0L;

    public void prewarm(String u) {
        if (released) return;
        if (u == null || u.isEmpty()) { if (warmMp != null) releaseWarm(); return; }
        long nowW = android.os.SystemClock.uptimeMillis();
        if (u.equals(warmFailedUrl) && nowW < warmRetryAfter) return;
        if (warmMp != null && u.equals(warmUrl) && !warmError) return;
        releaseWarm();
        try {
            MediaPlayer mp = new MediaPlayer();
            warmMp = mp; warmUrl = u; warmPrepared = false; warmError = false;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setLooping(looping);
            mp.setDataSource(getContext(), Uri.parse(u));
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    if (m != warmMp) return;
                    warmPrepared = true;
                    try { com.sanhe.sv.diag.Diag.log("Play", "prewarm ready " + shortName(warmUrl) + " w=" + m.getVideoWidth() + " h=" + m.getVideoHeight()); } catch (Throwable ignored) {}
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    if (m == warmMp) {
                        warmError = true;
                        warmFailedUrl = u;
                        warmRetryAfter = android.os.SystemClock.uptimeMillis() + 5000L;
                        releaseWarm();
                    }
                    return true;
                }
            });
            mp.prepareAsync();
            try { com.sanhe.sv.diag.Diag.log("Play", "prewarm start " + shortName(u)); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            releaseWarm();
        }
    }

    private void releaseWarm() {
        final MediaPlayer p = warmMp;
        warmMp = null; warmUrl = null; warmPrepared = false; warmError = false;
        if (p != null) {
            clearListeners(p);
            disposeAsync(p, null, null);   // 预热播放器也后台释放，避免切条卡顿
        }
    }

    private MediaPlayer lastErrorMp = null;   // 同一 MediaPlayer 实例的错误只上报一次，防止回调连发触发连环重试

    private void startPlayer() {
        if (released || url == null || !surfaceReady) return;
        loading = false;
        prepared = false; frameFired = false;
        MediaPlayer mp = null;
        try {
            boolean adopted = false;
            boolean readyNow = false;
            if (warmMp != null && warmUrl != null && warmUrl.equals(url) && !warmError) {
                // v8.2: 用已经预热好的播放器：prepare 早已完成（或正在收尾），直接接管并开播
                mp = warmMp; warmMp = null; warmUrl = null;
                adopted = true; readyNow = warmPrepared;
                warmPrepared = false;
                clearListeners(mp);
                final MediaPlayer old = player;
                if (old != null && old != mp) {
                    detachFromSurfaceSync(old);
                    clearListeners(old);
                    disposeAsync(old, null, null);
                }
                player = mp;
                resetAudioLevel(true);
                mp.setLooping(looping);
                warmTag = readyNow ? "hit" : "pending";
                try { com.sanhe.sv.diag.Diag.log("Play", "warm adopt " + shortName(url) + " prepared=" + readyNow); } catch (Throwable ignored) {}
            } else {
                warmTag = warmMp != null ? "miss" : "none";
                if (warmMp != null) releaseWarm();     // 预热的是别的片子：丢掉
                // releaseClip 已把旧 player 摘空，这里直接新建一个干净实例，不再在主线程重复 reset。
                mp = new MediaPlayer(); player = mp;
                resetAudioLevel(true);       // v6.0: every clip starts neutral, then gets its own gain in onPrepared
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
                mp.setLooping(looping);
                if (headers != null && !headers.isEmpty()) mp.setDataSource(getContext(), Uri.parse(url), headers);
                else mp.setDataSource(getContext(), Uri.parse(url));
            }
            // v4.7: one Surface for the lifetime of the surface texture (released in releasePlayer)
            if (surface == null) {
                SurfaceTexture st = getSurfaceTexture();
                if (st != null) surface = new Surface(st);
            }
            if (surface != null) mp.setSurface(surface);
            attachPlayerListeners(mp);
            if (adopted) {
                if (readyNow) handlePrepared(mp);     // 已 prepare：立刻 start，第一帧几乎马上出来
                else loading = true;                  // 预热还在 prepare 中：等 onPrepared 回调
            } else {
                loading = true;
                mp.prepareAsync();
            }
        } catch (Throwable t) {
            // 半初始化失败的实例立刻摘干净并后台释放，避免留在 player 字段里污染后续 play()/重试。
            loading = false; prepared = false;
            if (player == mp) player = null;
            if (mp != null) { clearListeners(mp); disposeAsync(mp, null, null); }
            if (listener != null) listener.onError("视频播放出错：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }
    }

    private void attachPlayerListeners(final MediaPlayer m) {
        m.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
            @Override public void onVideoSizeChanged(MediaPlayer mp, int w, int h) {
                if (mp != player) return;
                if (w <= 0 || h <= 0) return;
                videoW = w; videoH = h; applyCrop();
                if (listener != null) listener.onVideoSize(w, h);
            }
        });
        m.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) { handlePrepared(mp); }
        });
        m.setOnInfoListener(new MediaPlayer.OnInfoListener() {
            @Override public boolean onInfo(MediaPlayer mp, int what, int extra) {
                if (mp != player) return false;
                long now = android.os.SystemClock.elapsedRealtime();
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    if (!stallActive) { stallActive = true; stallStartAt = now; }
                    try { com.sanhe.sv.diag.Diag.dlog("app", "stall", "BUFFERING_START key=" + stallKey() + " pos=" + getPositionMs() + "ms total=" + stallTotalMs + "ms count=" + stallCount); } catch (Throwable ignored) {}
                    if (listener != null) listener.onBuffering(true);
                } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    if (stallActive) {
                        long d = now - stallStartAt; stallActive = false; stallCount++; stallTotalMs += d;
                        try { com.sanhe.sv.diag.Diag.dlog("app", "stall", "BUFFERING_END dur=" + d + "ms " + (d > 300 ? "STALL" : "ok") + " pos=" + getPositionMs() + "ms total=" + stallTotalMs + "ms count=" + stallCount); } catch (Throwable ignored) {}
                    }
                    if (listener != null) listener.onBuffering(false);
                } else if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    fireFirstFrame();
                }
                return false;
            }
        });
        m.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) {
                if (mp != player || looping) return;
                if (listener != null) listener.onCompletion();
            }
        });
        m.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                if (mp != player) return true;
                if (mp == lastErrorMp) return true;   // 同一播放器实例只报一次错误
                lastErrorMp = mp;
                loading = false;
                prepared = false;
                main.removeCallbacks(tick);
                main.removeCallbacks(fallbackFrame);
                try { com.sanhe.sv.diag.Diag.dlog("app", "stall", "ERROR key=" + stallKey() + " what=" + what + " extra=" + extra + " pos=" + getPositionMs() + "ms warm=" + warmTag); } catch (Throwable ignored) {}
                if (listener != null) listener.onError("视频播放出错 (" + what + "/" + extra + ")");
                return true;
            }
        });
    }

    /** v8.2: prepared（无论是普通 prepareAsync 还是预热接管）之后的统一处理：起播 + 音量归一 + 首帧兜底。 */
    private void handlePrepared(MediaPlayer m) {
        if (m != player) return;
        loading = false;
        prepared = true;
        prepAtMs = android.os.SystemClock.elapsedRealtime();
        try { if (m.getVideoWidth() > 0) { videoW = m.getVideoWidth(); videoH = m.getVideoHeight(); } } catch (Throwable ignored) {}
        applyCrop();
        if (videoW > 0 && videoH > 0 && listener != null) listener.onVideoSize(videoW, videoH);
        if (startPosMs > 0) {        // v3.5: resume where the expired link left off
            try { m.seekTo(startPosMs); } catch (Throwable ignored) {}
        }
        applyCachedLoudness(m);                // v7.6: 增益已知就赶在第一帧出声前应用
        if (wantPlay && !launchHold) { try { m.start(); } catch (Throwable ignored) {} }
        startLoudnessProbe(m, url, headers);   // v6.0/v7.6: loudness normalisation (background, never blocks playback)
        // Safety net: if the rendering callback never arrives shortly after start,
        // reveal the surface anyway so the UI can never stay stuck on the spinner.
        main.removeCallbacks(fallbackFrame);
        if (wantPlay) main.postDelayed(fallbackFrame, FIRST_FRAME_FALLBACK_MS);
        main.removeCallbacks(tick);
        main.post(tick);
        if (listener != null) listener.onReady();
    }

    private void fireFirstFrame() {
        if (frameFired) return;
        frameFired = true;
        long ff = prepAtMs > 0 ? (android.os.SystemClock.elapsedRealtime() - prepAtMs) : -1;
        try { com.sanhe.sv.diag.Diag.dlog("app", "stall", "FIRSTFRAME key=" + stallKey() + " afterPrepare=" + ff + "ms " + (ff > 300 ? "SLOW " : "") + "warm=" + warmTag + " dur=" + getDurationMs() + "ms size=" + videoW + "x" + videoH + " loop=" + looping + " size=" + getWidth() + "x" + getHeight()); } catch (Throwable ignored) {}
        setAlpha(1f);                 // v3.2: reveal the surface only now that the new clip is on it
        main.removeCallbacks(fallbackFrame);
        if (listener != null) listener.onFirstFrame();
    }

    private void applyCrop() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || videoW <= 0 || videoH <= 0) return;
        // Fit inside the screen (letterbox): never crop the picture.
        // Portrait clips fit by height, landscape clips fit by width; the rest of the
        // screen stays black so the whole frame is visible.
        float sx = (float) w / videoW, sy = (float) h / videoH;
        float s = Math.min(sx, sy);
        Matrix m = new Matrix();
        m.setScale(videoW * s / w, videoH * s / h, w / 2f, h / 2f);
        setTransform(m);              // letterbox fit only — the pinch zoom is applied on the view (applyZoomProps)
    }

    /** Current pinch zoom factor (1 = original size, up to 5). */
    public float getZoom() { return zoom; }

    public boolean isZoomed() { return zoom > MIN_ZOOM + 0.001f; }

    /** v7.8: push the current zoom state onto the view as scale/translation (GPU RenderNode properties). */
    private void applyZoomProps() {
        if (zoom <= MIN_ZOOM + 0.0001f) {
            if (getScaleX() != 1f) setScaleX(1f);
            if (getScaleY() != 1f) setScaleY(1f);
            if (getTranslationX() != 0f) setTranslationX(0f);
            if (getTranslationY() != 0f) setTranslationY(0f);
            return;
        }
        setScaleX(zoom); setScaleY(zoom);
        setTranslationX(zoomTx); setTranslationY(zoomTy);
    }

    /** v7.8: coalesce to one property update per frame (touch events can arrive faster than the display refreshes). */
    private void scheduleZoomApply() {
        if (zoomApplyPosted) return;
        zoomApplyPosted = true;
        postOnAnimation(zoomApplyRun);
    }

    /** Keep the zoomed picture covering the whole view: no blank edges while panning. */
    private void clampZoomPan() {
        int w = getWidth(), h = getHeight();
        if (w > 0) {
            float minX = w * (1f - zoom);
            if (zoomTx > 0f) zoomTx = 0f;
            if (zoomTx < minX) zoomTx = minX;
        }
        if (h > 0) {
            float minY = h * (1f - zoom);
            if (zoomTy > 0f) zoomTy = 0f;
            if (zoomTy < minY) zoomTy = minY;
        }
    }

    private void cancelZoomAnim() {
        if (zoomAnim != null) { try { zoomAnim.cancel(); } catch (Throwable ignored) {} zoomAnim = null; }
    }

    /**
     * v7.8: one pinch step — scale the picture about the focal point (view coordinates, px) without
     * any layout pass. factor > 1 zooms in, < 1 zooms out; clamped to [1x, 5x].
     */
    public void zoomAbout(float focusX, float focusY, float factor) {
        if (zoomAnim != null) cancelZoomAnim();
        if (!(factor > 0f) || Float.isNaN(factor) || Float.isInfinite(factor)) return;
        float target = zoom * factor;
        if (target < MIN_ZOOM) target = MIN_ZOOM;
        if (target > MAX_ZOOM) target = MAX_ZOOM;
        float df = target / zoom;
        if (Math.abs(df - 1f) < 0.00001f) return;
        // the content point under the focus stays under the focus:  t' = f + df * (t - f)
        zoomTx = focusX + df * (zoomTx - focusX);
        zoomTy = focusY + df * (zoomTy - focusY);
        zoom = target;
        if (zoom <= MIN_ZOOM + 0.0001f) { zoom = MIN_ZOOM; zoomTx = 0f; zoomTy = 0f; }
        else clampZoomPan();
        scheduleZoomApply();
    }

    /** v7.8: two-finger drag while zoomed — move the picture with the fingers. No-op at 1x. */
    public void panZoomBy(float dx, float dy) {
        if (zoom <= MIN_ZOOM + 0.0001f) return;
        if (dx == 0f && dy == 0f) return;
        if (zoomAnim != null) cancelZoomAnim();
        zoomTx += dx; zoomTy += dy;
        clampZoomPan();
        scheduleZoomApply();
    }

    private void animateZoomTo(float toZoom, float toTx, float toTy, long durMs) {
        cancelZoomAnim();
        final float z0 = zoom, x0 = zoomTx, y0 = zoomTy;
        if (Math.abs(toZoom - z0) < 0.0005f && Math.abs(toTx - x0) < 0.5f && Math.abs(toTy - y0) < 0.5f) {
            zoom = toZoom; zoomTx = toTx; zoomTy = toTy; applyZoomProps();
            return;
        }
        final android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(durMs);
        va.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(android.animation.ValueAnimator an) {
                if (zoomAnim != an) return;
                float t = ((Float) an.getAnimatedValue()).floatValue();
                zoom = z0 + (toZoom - z0) * t;
                zoomTx = x0 + (toTx - x0) * t;
                zoomTy = y0 + (toTy - y0) * t;
                if (zoom <= MIN_ZOOM + 0.0001f) { zoom = MIN_ZOOM; zoomTx = 0f; zoomTy = 0f; }
                applyZoomProps();
            }
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (zoomAnim == va) zoomAnim = null;
            }
        });
        zoomAnim = va;
        va.start();
    }

    /** v7.8: fingers lifted — a barely-there zoom (below 1.03x) eases back to the fitted size, a real zoom stays. */
    public void settleZoom() {
        if (zoomAnim != null) return;
        if (zoom > MIN_ZOOM + 0.0001f && zoom < 1.03f) animateZoomTo(MIN_ZOOM, 0f, 0f, 130L);
    }

    /** Back to the original fitted size (immediately — used when the clip changes). */
    public void resetZoom() {
        cancelZoomAnim();
        boolean had = zoom != MIN_ZOOM || zoomTx != 0f || zoomTy != 0f || getScaleX() != 1f || getTranslationX() != 0f || getTranslationY() != 0f;
        zoom = MIN_ZOOM; zoomTx = 0f; zoomTy = 0f;
        if (had) applyZoomProps();
    }

    private String stallKey() {
        String k = clipKey != null && !clipKey.isEmpty() ? clipKey : url;
        if (k == null) return "";
        try { if (k.startsWith("http")) return com.sanhe.sv.diag.Diag.urlForLog(k); } catch (Throwable ignored) {}
        return k.length() > 60 ? k.substring(0, 60) : k;
    }

    /**
     * v8.4: 当前画面（视频内容本身，不含黑边）在这个 view 坐标里的矩形。
     * 用于横竖屏切换动画：把新布局下的画面矩形从旧布局的位置/大小平滑过渡到新位置。
     */
    public android.graphics.RectF getPictureRect() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || videoW <= 0 || videoH <= 0) return null;
        float s = Math.min((float) w / videoW, (float) h / videoH);
        float pw = videoW * s, ph = videoH * s;
        float l = (w - pw) / 2f, t = (h - ph) / 2f;
        return new android.graphics.RectF(l, t, l + pw, t + ph);
    }

    /** v8.4: 横竖屏切换过渡期间临时施加的缩放/位移（pivot 在 0,0，与捏合缩放同一套映射）。 */
    public void setTransientTransform(float sx, float tx, float ty) {
        setScaleX(sx); setScaleY(sx); setTranslationX(tx); setTranslationY(ty);
    }

    /** v8.4: 过渡结束，回到正常状态（有捏合缩放则按缩放状态，否则 1x 无位移）。 */
    public void clearTransientTransform() {
        applyZoomProps();
    }

    /** v7.8: the 「还原」 button — glide back to the fitted size instead of snapping. */
    public void animateResetZoom() {
        if (zoom > MIN_ZOOM + 0.0001f) animateZoomTo(MIN_ZOOM, 0f, 0f, 190L);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyCrop();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
        surfaceReady = true;
        if (surface == null && surfaceTexture != null) {
            try { surface = new Surface(surfaceTexture); } catch (Throwable ignored) {}
        }
        boolean start = url != null && !prepared && !loading && wantPlay;
        try { com.sanhe.sv.diag.Diag.dlog("play", "surface", "available start=" + start + " hasUrl=" + (url != null) + " prepared=" + prepared + " loading=" + loading + " wantPlay=" + wantPlay + " startPos=" + startPosMs); } catch (Throwable ignored) {}
        if (start) startPlayer();
        else applyCrop();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) { applyCrop(); }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
        // v6.3: remember where the clip was so the rebuilt player resumes there (not from 0)
        int keep = 0;
        try { if (player != null && prepared) keep = player.getCurrentPosition(); } catch (Throwable ignored) {}
        if (keep > 0) startPosMs = keep;
        try { com.sanhe.sv.diag.Diag.dlog("play", "surface", "destroyed pos=" + keep + "ms startPos=" + startPosMs + " wantPlay=" + wantPlay + " loading=" + loading); } catch (Throwable ignored) {}
        surfaceReady = false;
        releasePlayer();
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
        // Any buffer update while a prepared player exists proves frames are being drawn.
        if (!frameFired && player != null && prepared) fireFirstFrame();
        if (frameTick != null && player != null && prepared) { try { frameTick.run(); } catch (Throwable ignored) {} }
    }

    public void destroy() {
        released = true;
        wantPlay = false;
        cancelZoomAnim();
        progressTick = null;
        frameTick = null;
        main.removeCallbacks(tick);
        main.removeCallbacks(fallbackFrame);
        releasePlayer();
    }
}
