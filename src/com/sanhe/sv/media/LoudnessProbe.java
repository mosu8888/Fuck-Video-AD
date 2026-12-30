package com.sanhe.sv.media;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * v6.0: 响度归一 —— 对每条视频的音频轨解码出前几秒 PCM，量出平均响度（RMS dBFS）和峰值（peak dBFS），
 * 再算出一个增益：
 *   - 偏小声的：增益为正 → 播放器挂 LoudnessEnhancer 按目标增益提升（上限 +12 dB，并且保证峰值不超过 -1 dBFS）；
 *   - 偏大声的：增益为负 → 用 MediaPlayer.setVolume 做温和衰减（最多 -6 dB，避免把正常的视频压得太小声）。
 * 目标是把大多数视频拉到 TARGET_RMS_DB 左右（听感接近），只采样最多 6 秒音频 / 最多 1.5 秒墙钟时间。
 * 全程只在后台单线程执行，不阻塞播放；解码失败 / 没音轨时返回 ok=false，调用方保持原音量（不影响播放）。
 */
public final class LoudnessProbe {
    private LoudnessProbe() {}

    public static final float TARGET_RMS_DB = -18f;
    public static final float MAX_BOOST_DB = 12f;
    public static final float MAX_CUT_DB = -6f;
    public static final float PEAK_CEIL_DB = -1f;
    private static final int SAMPLE_MAX_MS = 6000;
    private static final long WALL_BUDGET_MS = 1500L;

    public interface Callback { void done(Result r); }

    public static final class Result {
        public boolean ok;
        public float rmsDb;
        public float peakDb;
        public float gainDb;     // >0 = 提升，<0 = 衰减
        public int boostMb;      // LoudnessEnhancer.setTargetGain 用（毫贝），0 = 不用
        public float volume;     // MediaPlayer.setVolume 用（0..1），1 = 不衰减
        public int sampledMs;
        public long tookMs;
        public String note = "";
    }

    private static ExecutorService exec;
    private static volatile int latest = 0;
    private static final LinkedHashMap<String, Result> CACHE = new LinkedHashMap<String, Result>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Result> e) { return size() > 24; }
    };

    public static Result cacheGet(String key) {
        if (key == null) return null;
        synchronized (CACHE) { return CACHE.get(key); }
    }

    /** Runs the analysis on a shared single background thread; only the newest request is actually decoded. */
    public static void submit(final Context ctx, final String url, final Map<String, String> headers, final Callback cb) {
        if (url == null || url.isEmpty()) return;
        final int ticket;
        synchronized (LoudnessProbe.class) {
            latest++;
            ticket = latest;
            if (exec == null) {
                exec = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "loud-probe");
                        t.setDaemon(true);
                        return t;
                    }
                });
            }
        }
        try {
            exec.submit(new Runnable() { @Override public void run() {
                Result r;
                if (ticket != latest) {
                    r = new Result(); r.note = "skipped(stale)"; r.volume = 1f;
                } else if (cacheGet(url) != null) {
                    r = cacheGet(url);
                } else {
                    r = analyze(ctx.getApplicationContext(), url, headers);
                    synchronized (CACHE) { CACHE.put(url, r); }
                }
                if (cb != null) cb.done(r);
            } });
        } catch (Throwable t) {
            Result r = new Result(); r.note = "submit failed " + t; r.volume = 1f;
            if (cb != null) cb.done(r);
        }
    }

    public static Result analyze(Context ctx, String url, Map<String, String> headers) {
        long t0 = SystemClock.elapsedRealtime();
        Result r = new Result();
        r.volume = 1f;
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            if (headers != null && !headers.isEmpty()) ex.setDataSource(ctx, Uri.parse(url), headers);
            else ex.setDataSource(ctx, Uri.parse(url), (Map<String, String>) null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f == null ? null : f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0 || fmt == null) { r.note = "no audio track"; r.tookMs = SystemClock.elapsedRealtime() - t0; return r; }
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            int sampleRate = 44100, channels = 2, pcmEnc = 2;
            try { if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); } catch (Throwable ignored) {}
            try { if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT); } catch (Throwable ignored) {}
            if (channels < 1) channels = 1;
            double sumSq = 0;      // normalized (full-scale = 1.0)
            double peak = 0;
            long n = 0, decoded = 0;
            long maxSamples = (long) sampleRate * SAMPLE_MAX_MS / 1000L * channels;
            while (!outDone) {
                if (SystemClock.elapsedRealtime() - t0 > WALL_BUDGET_MS) { r.note = "budget"; break; }
                if (!inDone) {
                    int inIdx = dec.dequeueInputBuffer(8000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(inIdx);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = dec.dequeueOutputBuffer(info, 8000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try {
                        MediaFormat of = dec.getOutputFormat();
                        if (of != null) {
                            if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEnc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        }
                    } catch (Throwable ignored) {}
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        ByteBuffer ob = dec.getOutputBuffer(outIdx);
                        if (ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            if (pcmEnc == 4) {              // ENCODING_PCM_FLOAT (API 24+)
                                FloatBuffer fb = ob.asFloatBuffer();
                                int cnt = fb.remaining();
                                for (int i = 0; i < cnt; i++) {
                                    float v = fb.get();
                                    sumSq += (double) v * v;
                                    double a = v < 0 ? -v : v;
                                    if (a > peak) peak = a;
                                }
                                n += cnt; decoded += cnt;
                            } else {                         // 16-bit PCM
                                ShortBuffer sb = ob.asShortBuffer();
                                int cnt = sb.remaining();
                                for (int i = 0; i < cnt; i++) {
                                    int v = sb.get();
                                    sumSq += (double) v * v;
                                    int a = v < 0 ? -v : v;
                                    if (a > peak) peak = a;
                                }
                                n += cnt; decoded += cnt;
                            }
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                    if (decoded >= maxSamples) break;
                }
            }
            r.tookMs = SystemClock.elapsedRealtime() - t0;
            if (n < 512) { r.note = "too few samples " + n; return r; }
            double rms, pk;
            if (pcmEnc == 4) { rms = Math.sqrt(sumSq / n); pk = peak; }
            else { rms = Math.sqrt(sumSq / n) / 32768.0; pk = peak / 32768.0; }
            if (rms < 1e-5) rms = 1e-5;
            if (pk < 1e-5) pk = 1e-5;
            r.rmsDb = (float) (20.0 * Math.log10(rms));
            r.peakDb = (float) (20.0 * Math.log10(pk));
            r.sampledMs = (int) (decoded * 1000L / ((long) sampleRate * channels));
            float gainDb = TARGET_RMS_DB - r.rmsDb;
            if (gainDb > 0) {
                float byPeak = PEAK_CEIL_DB - r.peakDb;        // 提升后峰值不超过 -1 dBFS，避免破音
                if (gainDb > byPeak) gainDb = byPeak;
                if (gainDb > MAX_BOOST_DB) gainDb = MAX_BOOST_DB;
                if (gainDb < 0) gainDb = 0;
                r.gainDb = gainDb;
                r.boostMb = Math.round(gainDb * 100f);
                r.volume = 1f;
            } else {
                if (gainDb < MAX_CUT_DB) gainDb = MAX_CUT_DB;
                r.gainDb = gainDb;
                r.boostMb = 0;
                r.volume = (float) Math.pow(10.0, gainDb / 20.0);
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
