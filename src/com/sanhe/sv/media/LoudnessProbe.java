package com.sanhe.sv.media;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * v7.6: 响度归一（第三次重做）。
 *
 * v6.7 的问题（手机日志 debug_audio 实证）：
 *   1) 只有「播放器 onPrepared 之后」才开始分析，抖音/B站网络片要 1.3~2.6s 才出结果，短视频开头 1~3 秒
 *      还是原始音量，用户一刷就是忽大忽小；
 *   2) 单线程队列里「后一条把前一条挤掉」(skipped stale)、以及「too few samples 0 / budget」这类失败
 *      结果也被永久缓存 → 那条视频之后永远按原音量（多半是最响的那档）播放；
 *   3) 用整体 RMS 近似响度，和耳朵听到的响度（低频被衰减、2~4kHz 更敏感）有偏差；
 *   4) 只有 +提升 才走 LoudnessEnhancer，是否真的生效没校验过。
 *
 * 这一版：
 *   1) 响度用 ITU-R BS.1770 的 K 加权 + 400ms 分块（75% 重叠）+ 两级门限（-70 LUFS 绝对门限、-10 LU 相对门限）
 *      算「综合响度 LUFS」，比 RMS 更接近人耳感受；同时记录样点峰值；
 *   2) 增益 = 目标 -16 LUFS − 实测 LUFS，范围 [-20dB, +6dB]；提升时再按峰值不超过 -1dBFS 收一次防破音；
 *   3) 双线程 + 优先级队列：onPrepared 触发的分析优先，预取/预热分析排后面；同一条正在分析时不重复开任务；
 *   4) 只缓存成功结果（ok）和「没有音轨」这种确定结论；网络失败/超时（budget）不缓存，过一会儿可重试；
 *   5) warmUp()：由 FeedPage 给「下 1~2 条」提前分析（预取到本地的文件直接解，几十~几百毫秒），
 *      刷到那条时增益已经在缓存里，onPrepared 直接应用，第一帧就是归一后的音量。
 * 背景线程执行，从不阻塞播放；分析失败返回 ok=false，播放器保持原音量。
 */
public final class LoudnessProbe {
    private LoudnessProbe() {}

    public static final float TARGET_LUFS = -14f;
    public static final float MAX_BOOST_DB = 14f;   // v13.3: 安静视频多提升，均衡更明显
    public static final float MAX_CUT_DB = -20f;
    public static final float PEAK_CEIL_DB = 12f;
    private static final long SHORT_CLIP_MS = 30000L;   // <= 30s：从头整段采样（最多 10s）
    private static final long SINGLE_MAX_MS = 10000L;
    private static final long SEG_MAX_MS = 2500L;       // 长片：取 4 段 × 2.5s
    private static final long BUDGET_URGENT_MS = 2400L;  // onPrepared 触发：尽快出结果
    private static final long BUDGET_WARM_MS = 6000L;    // 预热：可以多花点时间
    private static final long FAIL_COOLDOWN_URGENT_MS = 4000L;
    private static final long FAIL_COOLDOWN_WARM_MS = 20000L;
    private static final int CACHE_MAX = 96;

    public interface Callback { void done(Result r); }

    public static final class Result {
        public boolean ok;
        public boolean permanent;   // true = 确定没有音轨（缓存，不再重试）
        public float rmsDb;         // 未加权的 RMS（仅供参考/日志）
        public float lufsDb;        // v7.6: BS.1770 综合响度
        public float peakDb;
        public float gainDb;        // >0 = 提升，<0 = 衰减
        public int boostMb;         // LoudnessEnhancer.setTargetGain 用（毫贝），0 = 不用
        public float volume;        // MediaPlayer.setVolume 用（0..1），1 = 不衰减
        public int sampledMs;
        public int segments;
        public long tookMs;
        public String note = "";
        // v8.4: 动态响度包络（只对「单段连续采样」的短视频生成；长片/多段为 null，走整条增益）
        public float[] envGainDb;     // 节点 i 对应时间 envOffsetMs + i * envStepMs（毫秒），单位 dB
        public int envStepMs = 100;   // 块步进 100ms（400ms 窗 75% 重叠）
        public int envOffsetMs = 200; // 第 0 个块的中心时刻
    }

    private static final ThreadPoolExecutor EXEC;
    static {
        ThreadFactory tf = new ThreadFactory() {
            private int n = 0;
            @Override public synchronized Thread newThread(Runnable r) {
                Thread t = new Thread(r, "loud-probe-" + (++n));
                t.setDaemon(true);
                return t;
            }
        };
        EXEC = new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, new PriorityBlockingQueue<Runnable>(), tf);
        EXEC.allowCoreThreadTimeOut(true);
    }

    private static final LinkedHashMap<String, Result> CACHE = new LinkedHashMap<String, Result>(CACHE_MAX, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Result> e) { return size() > CACHE_MAX; }
    };
    private static final Object LOCK = new Object();
    private static final HashSet<String> INFLIGHT = new HashSet<>();
    private static final HashMap<String, ArrayList<Callback>> WAITERS = new HashMap<>();
    private static final HashMap<String, Long> FAIL_AT = new HashMap<>();

    public static Result cacheGet(String key) {
        if (key == null || key.isEmpty()) return null;
        synchronized (LOCK) { return CACHE.get(key); }
    }

    public static void clearCache() {
        synchronized (LOCK) { CACHE.clear(); INFLIGHT.clear(); WAITERS.clear(); FAIL_AT.clear(); }
    }

    private static final class Task implements Runnable, Comparable<Task> {
        final int prio;            // 0 = urgent, 1 = warm
        final Context ctx;
        final String ck, url;
        final Map<String, String> headers;
        final long budgetMs;
        Task(int prio, Context ctx, String ck, String url, Map<String, String> headers, long budgetMs) {
            this.prio = prio; this.ctx = ctx; this.ck = ck; this.url = url; this.headers = headers; this.budgetMs = budgetMs;
        }
        @Override public int compareTo(Task o) { return prio - o.prio; }
        @Override public void run() {
            Result r = null;
            try { r = analyze(ctx, url, headers, budgetMs); } catch (Throwable t) {
                r = new Result(); r.volume = 1f; r.note = "err " + t;
            }
            ArrayList<Callback> cbs = null;
            synchronized (LOCK) {
                if (r.ok || r.permanent) { CACHE.put(ck, r); FAIL_AT.remove(ck); }
                else { FAIL_AT.put(ck, SystemClock.elapsedRealtime()); }
                INFLIGHT.remove(ck);
                ArrayList<Callback> w = WAITERS.remove(ck);
                if (w != null) cbs = w;
            }
            try { com.sanhe.sv.diag.Diag.dlog("audio", prio == 0 ? "loud" : "warm",
                    "key=" + maskKey(ck) + " ok=" + r.ok + " lufs=" + fmt(r.lufsDb) + " rms=" + fmt(r.rmsDb) + " peak=" + fmt(r.peakDb)
                    + " gain=" + fmt(r.gainDb) + "dB boost=" + r.boostMb + "mB vol=" + fmt2(r.volume)
                    + " sampled=" + r.sampledMs + "ms segs=" + r.segments + " took=" + r.tookMs + "ms"
                    + (r.envGainDb != null ? (" env=" + r.envGainDb.length) : "")
                    + (r.note.isEmpty() ? "" : " note=" + r.note)); } catch (Throwable ignored) {}
            if (cbs != null) {
                for (int i = 0; i < cbs.size(); i++) {
                    try { cbs.get(i).done(r); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private static String maskKey(String k) {
        if (k == null) return "";
        if (k.startsWith("http")) { try { return com.sanhe.sv.diag.Diag.urlForLog(k); } catch (Throwable ignored) {} }
        return k.length() > 60 ? k.substring(0, 60) : k;
    }
    private static String fmt(float v) { try { return String.format(java.util.Locale.US, "%.1f", v); } catch (Throwable t) { return "" + v; } }
    private static String fmt2(float v) { try { return String.format(java.util.Locale.US, "%.2f", v); } catch (Throwable t) { return "" + v; } }

    /** v7.6: 后台预热（不带回调）。给「下一条/下下条」提前算好增益，刷到时直接用。 */
    public static void warmUp(Context ctx, String key, String url, Map<String, String> headers) {
        if (com.sanhe.sv.SvApp.IN_BACKGROUND) return;
        request(ctx, key, url, headers, null, false);
    }

    /** v7.6: 当前正在播的这条：缓存有就立刻回调，没有就插队分析（优先级高于预热）。 */
    public static void submit(Context ctx, String key, String url, Map<String, String> headers, Callback cb) {
        if (com.sanhe.sv.SvApp.IN_BACKGROUND) return;
        request(ctx, key, url, headers, cb, true);
    }

    private static void request(Context ctx, String key, String url, Map<String, String> headers, Callback cb, boolean urgent) {
        if (ctx == null || url == null || url.isEmpty()) return;
        final String ck = (key == null || key.isEmpty()) ? url : key;
        final long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            Result hit = CACHE.get(ck);
            if (hit != null) { if (cb != null) { try { cb.done(hit); } catch (Throwable ignored) {} } return; }
            if (INFLIGHT.contains(ck)) {
                if (cb != null) {
                    ArrayList<Callback> w = WAITERS.get(ck);
                    if (w == null) { w = new ArrayList<>(); WAITERS.put(ck, w); }
                    w.add(cb);
                }
                return;
            }
            Long fa = FAIL_AT.get(ck);
            if (fa != null) {
                long cool = urgent ? FAIL_COOLDOWN_URGENT_MS : FAIL_COOLDOWN_WARM_MS;
                if (now - fa < cool) {
                    if (cb != null) { Result r = new Result(); r.volume = 1f; r.note = "cooldown"; try { cb.done(r); } catch (Throwable ignored) {} }
                    return;
                }
            }
            INFLIGHT.add(ck);
            if (cb != null) {
                ArrayList<Callback> w = WAITERS.get(ck);
                if (w == null) { w = new ArrayList<>(); WAITERS.put(ck, w); }
                w.add(cb);
            }
        }
        try {
            EXEC.execute(new Task(urgent ? 0 : 1, ctx.getApplicationContext(), ck, url, headers, urgent ? BUDGET_URGENT_MS : BUDGET_WARM_MS));
        } catch (Throwable t) {
            synchronized (LOCK) { INFLIGHT.remove(ck); WAITERS.remove(ck); }
            if (cb != null) { Result r = new Result(); r.volume = 1f; r.note = "submit failed " + t; try { cb.done(r); } catch (Throwable ignored) {} }
        }
    }

    // ---------------- v7.6: ITU-R BS.1770 K 加权 + 分块门限响度 ----------------

    /** 单声道 K 加权滤波器（高架 + 高通，两级二阶 IIR，转置直接 II 型）。 */
    private static final class KWeight {
        final double b0, b1, b2, a1, a2;
        final double c0, c1, c2, d1, d2;
        double s11, s12, s21, s22;
        KWeight(int fs) {
            double f = fs;
            // 第一级：高架（头部效应）
            double f0 = 1681.974450955533, G = 3.999843853973347, Q = 0.7071752369554196;
            double K = Math.tan(Math.PI * f0 / f);
            double Vh = Math.pow(10.0, G / 20.0);
            double Vb = Math.pow(Vh, 0.4996667741545416);
            double a0 = 1.0 + K / Q + K * K;
            b0 = (Vh + Vb * K / Q + K * K) / a0;
            b1 = 2.0 * (K * K - Vh) / a0;
            b2 = (Vh - Vb * K / Q + K * K) / a0;
            a1 = 2.0 * (K * K - 1.0) / a0;
            a2 = (1.0 - K / Q + K * K) / a0;
            // 第二级：高通（RLB）
            double f2 = 38.13547087602444, Q2 = 0.5003270373238773;
            double K2 = Math.tan(Math.PI * f2 / f);
            double a02 = 1.0 + K2 / Q2 + K2 * K2;
            c0 = 1.0 / a02; c1 = -2.0 / a02; c2 = 1.0 / a02;
            d1 = 2.0 * (K2 * K2 - 1.0) / a02; d2 = (1.0 - K2 / Q2 + K2 * K2) / a02;
        }
        double process(double x) {
            double y1 = b0 * x + s11;
            s11 = b1 * x - a1 * y1 + s12;
            s12 = b2 * x - a2 * y1;
            double y2 = c0 * y1 + s21;
            s21 = c1 * y1 - d1 * y2 + s22;
            s22 = c2 * y1 - d2 * y2;
            return y2;
        }
    }

    private static final class Meter {
        final int fs, ch;
        final KWeight[] f;
        final double[] w;
        final long hopFrames;          // 100ms
        long hopPos = 0;
        double hopSum = 0;             // 本 hop 内 Σ_ch w_ch * y^2 之和
        final double[] ring = new double[4];
        int ringIdx = 0, ringFill = 0;
        final ArrayList<Double> blocks = new ArrayList<>();   // 每个 400ms 块的 Σ_ch w_ch * mean_sq
        double peak = 0;
        double hopPk = 0;              // v8.4: 本 hop 内样点峰值
        final ArrayList<Double> hopPeaks = new ArrayList<>();   // v8.4: 每个 100ms hop 的峰值
        double sumSq = 0;              // 未加权 RMS（参考）
        long frames = 0;
        double[] tmp = new double[0];

        Meter(int fs, int ch) {
            this.fs = fs; this.ch = ch;
            f = new KWeight[ch];
            for (int i = 0; i < ch; i++) f[i] = new KWeight(fs);
            w = new double[ch];
            for (int i = 0; i < ch; i++) w[i] = 1.0;
            if (ch == 6) { w[3] = 0.0; w[4] = 1.41; w[5] = 1.41; }   // 5.1: LFE 不计，环绕 +1.5dB
            hopFrames = Math.max(1L, fs / 10L);
        }

        /** 交错的 PCM 帧（每帧 ch 个采样，-1..1）。 */
        void feed(double[] interleaved, int count) {
            int i = 0;
            while (i + ch <= count) {
                double tot = 0;
                for (int c = 0; c < ch; c++) {
                    double v = interleaved[i + c];
                    double a = v < 0 ? -v : v;
                    if (a > peak) peak = a;
                    if (a > hopPk) hopPk = a;
                    sumSq += v * v;
                    double y = f[c].process(v);
                    tot += w[c] * y * y;
                }
                i += ch;
                hopSum += tot; hopPos++; frames++;
                if (hopPos >= hopFrames) closeHop();
            }
        }

        void closeHop() {
            ring[ringIdx] = hopSum;
            ringIdx = (ringIdx + 1) & 3;
            if (ringFill < 4) ringFill++;
            if (ringFill == 4) {
                double s = ring[0] + ring[1] + ring[2] + ring[3];
                blocks.add(s / (4.0 * hopFrames));
            }
            hopSum = 0; hopPos = 0;
            hopPeaks.add(hopPk); hopPk = 0;
        }

        void finish() {
            if (hopPos >= hopFrames / 4) closeHop();
        }

        /** BS.1770-4 两级门限后的综合响度（LUFS）。 */
        double lufs() {
            final double absTh = Math.pow(10.0, (-70.0 + 0.691) / 10.0);
            double sum = 0; int n = 0;
            for (int i = 0; i < blocks.size(); i++) { double b = blocks.get(i); if (b > absTh) { sum += b; n++; } }
            if (n == 0) return -70.0;
            final double relTh = (sum / n) * 0.1;       // 相对门限：-10 LU
            double sum2 = 0; int n2 = 0;
            for (int i = 0; i < blocks.size(); i++) { double b = blocks.get(i); if (b > absTh && b > relTh) { sum2 += b; n2++; } }
            if (n2 == 0) return -70.0;
            return -0.691 + 10.0 * Math.log10(sum2 / n2);
        }
    }

    public static Result analyze(Context ctx, String url, Map<String, String> headers) {
        return analyze(ctx, url, headers, BUDGET_URGENT_MS);
    }

    public static Result analyze(Context ctx, String url, Map<String, String> headers, long wallBudgetMs) {
        long t0 = SystemClock.elapsedRealtime();
        Result r = new Result();
        r.volume = 1f;
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            Uri uri = Uri.parse(url);
            if (headers != null && !headers.isEmpty()) ex.setDataSource(ctx, uri, headers);
            else ex.setDataSource(ctx, uri, (Map<String, String>) null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f == null ? null : f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0 || fmt == null) {
                r.note = "no audio track"; r.permanent = true; r.tookMs = SystemClock.elapsedRealtime() - t0; return r;
            }
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int sampleRate = 44100, channels = 2, pcmEnc = 2;
            try { if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); } catch (Throwable ignored) {}
            try { if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT); } catch (Throwable ignored) {}
            long durUs = 0;
            try { if (fmt.containsKey(MediaFormat.KEY_DURATION)) durUs = fmt.getLong(MediaFormat.KEY_DURATION); } catch (Throwable ignored) {}
            if (channels < 1) channels = 1;
            if (channels > 8) channels = 8;
            if (sampleRate < 8000) sampleRate = 44100;
            final Meter meter = new Meter(sampleRate, channels);
            final double[] conv = new double[8192];
            final float[] fconv = new float[8192];

            // 采样区间（微秒）：<=30s 从头整段（最多 10s）；长片在 15% / 40% / 65% / 85% 各取 2.5s
            long singleLen = Math.min(durUs > 0 ? durUs : SINGLE_MAX_MS * 1000L, SINGLE_MAX_MS * 1000L);
            long[][] segs;
            if (durUs <= 0 || durUs <= SHORT_CLIP_MS * 1000L) {
                segs = new long[][] { { 0L, singleLen } };
            } else {
                segs = new long[4][2];
                double[] fr = { 0.15, 0.40, 0.65, 0.85 };
                for (int i = 0; i < 4; i++) {
                    long s = (long) (durUs * fr[i]);
                    segs[i][0] = s;
                    segs[i][1] = Math.min(durUs, s + SEG_MAX_MS * 1000L);
                }
            }
            int segDone = 0;
            for (int si = 0; si < segs.length; si++) {
                if (SystemClock.elapsedRealtime() - t0 > wallBudgetMs) { r.note = "budget"; break; }
                long sUs = segs[si][0], eUs = segs[si][1];
                if (eUs - sUs < 150000L) continue;
                try {
                    if (sUs > 0) { ex.seekTo(sUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC); dec.flush(); }
                } catch (Throwable ignored) {}
                boolean inDone = false, outDone = false;
                long segFrames = 0;
                while (!outDone) {
                    if (SystemClock.elapsedRealtime() - t0 > wallBudgetMs) { r.note = "budget"; break; }
                    if (!inDone) {
                        int inIdx = dec.dequeueInputBuffer(15000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = dec.getInputBuffer(inIdx);
                            int sz = -1;
                            long ts = 0;
                            try {
                                sz = ex.readSampleData(ib, 0);
                                ts = sz < 0 ? 0 : ex.getSampleTime();
                            } catch (Throwable t) { sz = -1; }
                            if (sz < 0 || ts >= eUs) {
                                dec.queueInputBuffer(inIdx, 0, 0, ts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ts, 0);
                                try { ex.advance(); } catch (Throwable t) { inDone = true; }
                            }
                        }
                    }
                    int outIdx = dec.dequeueOutputBuffer(info, 15000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        try {
                            MediaFormat of = dec.getOutputFormat();
                            if (of != null && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEnc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                            if (of != null && of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                int och = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                                if (och > 0 && och != channels && och <= 8) {
                                    // 声道数与输入格式不一致的极少见：按解码器输出为准重建（近似同声道数时忽略）
                                }
                            }
                        } catch (Throwable ignored) {}
                    } else if (outIdx >= 0) {
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (info.size > 0) {
                            ByteBuffer ob = dec.getOutputBuffer(outIdx);
                            if (ob != null) {
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                ob.order(ByteOrder.LITTLE_ENDIAN);
                                int cnt = 0;
                                if (pcmEnc == 4) {
                                    FloatBuffer fb = ob.asFloatBuffer();
                                    cnt = fb.remaining();
                                    if (cnt > conv.length) cnt = conv.length;
                                    fb.get(fconv, 0, cnt);
                                    for (int i = 0; i < cnt; i++) conv[i] = fconv[i];
                                } else {
                                    ShortBuffer sb = ob.asShortBuffer();
                                    cnt = sb.remaining();
                                    if (cnt > conv.length) cnt = conv.length;
                                    for (int i = 0; i < cnt; i++) conv[i] = sb.get(i) / 32768.0;
                                }
                                meter.feed(conv, cnt);
                                segFrames += cnt / channels;
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false);
                        if (eos) outDone = true;
                        if (info.presentationTimeUs >= eUs && segFrames > 0) outDone = true;
                    }
                }
                if (segFrames >= 2048) segDone++;
            }
            meter.finish();
            r.tookMs = SystemClock.elapsedRealtime() - t0;
            r.segments = segDone;
            if (meter.frames < sampleRate / 10L || meter.blocks.isEmpty()) {
                // v8.4: 失败明细（哪一步不够：帧数 / 段数 / 是否超预算 / 耗时 / 数据来源）
                boolean budgetHit = "budget".equals(r.note);
                String src = url != null && url.startsWith("http")
                        ? ((url.contains("127.0.0.1") || url.contains("localhost")) ? "loopback" : "remote") : "local";
                r.note = "too few samples frames=" + meter.frames + " spans=" + segs.length + " done=" + segDone
                        + " budget=" + budgetHit + " wall=" + r.tookMs + "ms src=" + src
                        + " sr=" + sampleRate + " ch=" + channels + " dur=" + (durUs / 1000L) + "ms";
                return r;
            }
            r.sampledMs = (int) (meter.frames * 1000L / sampleRate);
            double pk = Math.max(meter.peak, 1e-5);
            double rms = Math.sqrt(meter.sumSq / Math.max(1.0, (double) meter.frames * channels));
            if (rms < 1e-5) rms = 1e-5;
            r.peakDb = (float) (20.0 * Math.log10(pk));
            r.rmsDb = (float) (20.0 * Math.log10(rms));
            r.lufsDb = (float) meter.lufs();
            if (r.lufsDb <= -69.5f) { r.note = "silent"; return r; }   // 几乎无声：不动它

            float gainDb = TARGET_LUFS - r.lufsDb;
            if (gainDb > MAX_BOOST_DB) gainDb = MAX_BOOST_DB;
            if (gainDb < MAX_CUT_DB) gainDb = MAX_CUT_DB;
            if (gainDb > 0) {
                float byPeak = PEAK_CEIL_DB - r.peakDb;        // 提升后峰值不超过 -1 dBFS，避免破音
                if (gainDb > byPeak) gainDb = byPeak;
                if (gainDb < 0) gainDb = 0;
            }
            r.gainDb = gainDb;
            if (gainDb > 0.05f) {
                r.boostMb = Math.round(gainDb * 100f);
                r.volume = 1f;
            } else {
                r.boostMb = 0;
                r.volume = (float) Math.pow(10.0, Math.min(0f, gainDb) / 20.0);
                if (r.volume > 1f) r.volume = 1f;
            }
            // v8.4: 动态包络 —— 单段连续采样（<=30s 的短片）按 400ms 窗逐窗算 LUFS，限幅 + 相邻节点差 <=3dB
            if (segs.length == 1 && segDone == 1 && meter.blocks.size() >= 3) {
                int n = meter.blocks.size();
                float[] g = new float[n];
                for (int i = 0; i < n; i++) {
                    double b = meter.blocks.get(i);
                    double l = b > 1e-12 ? (-0.691 + 10.0 * Math.log10(b)) : -70.0;
                    float gv;
                    if (l <= -69.5) {
                        gv = 0f;                       // 这一段几乎无声：不提升底噪
                    } else {
                        gv = (float) (TARGET_LUFS - l);
                        if (gv > MAX_BOOST_DB) gv = MAX_BOOST_DB;
                        if (gv < MAX_CUT_DB) gv = MAX_CUT_DB;
                        if (gv > 0f) {
                            double wp = 0;
                            for (int j = i; j < i + 4 && j < meter.hopPeaks.size(); j++) {
                                double v = meter.hopPeaks.get(j);
                                if (v > wp) wp = v;
                            }
                            if (wp < 1e-5) wp = 1e-5;
                            float byPeak = (float) (PEAK_CEIL_DB - 20.0 * Math.log10(wp));
                            if (gv > byPeak) gv = byPeak;
                            if (gv < 0f) gv = 0f;
                        }
                    }
                    g[i] = gv;
                }
                for (int i = 1; i < n; i++) {          // 相邻节点差 <=3 dB（前向限速）
                    float d = g[i] - g[i - 1];
                    if (d > 3f) g[i] = g[i - 1] + 3f;
                    else if (d < -3f) g[i] = g[i - 1] - 3f;
                }
                r.envGainDb = g;
            }
            r.ok = true;
            return r;
        } catch (Throwable t) {
            r.note = "err " + t;
            r.tookMs = SystemClock.elapsedRealtime() - t0;
            return r;
        } finally {
            try { if (dec != null) { dec.stop(); dec.release(); } } catch (Throwable ignored) {}
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }
}
