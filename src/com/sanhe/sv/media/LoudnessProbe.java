package com.sanhe.sv.media;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * v6.7: 响度归一（重做）。
 *
 * v6.0 只解码开头最多 6 秒的音频、按整体 RMS 直接算增益（小声音最高 +12dB、大声音最多压 -6dB），
 * 结果：开头是安静片头 / 说话的片子整条被错误拉高或压低，听起来还是忽大忽小。
 *
 * 这一版：
 *   1) 长视频在音轨上均匀取 4 段（15% / 40% / 65% / 85% 处各最多 2 秒）解码 PCM，短视频整条采样；
 *   2) 按 400ms 分块算能量，用门限平均（比最响的块低 10dB 以上的块不计入）得到「主体响度」，
 *      同时记录整条音频的峰值；
 *   3) 增益 = 目标 -16dBFS − 主体响度，范围 [-18dB, +6dB]：大声音往下压，小声音最多补 6dB，
 *      补的时候再按峰值不超过 -1dBFS 收一次，避免破音；
 *   4) 结果按视频 key（没有 key 就用 url）缓存在内存里，同一视频再次播到直接用缓存。
 * 背景单线程执行，从不阻塞播放；分析失败返回 ok=false，播放器保持原音量。
 */
public final class LoudnessProbe {
    private LoudnessProbe() {}

    public static final float TARGET_RMS_DB = -16f;
    public static final float MAX_BOOST_DB = 6f;
    public static final float MAX_CUT_DB = -18f;
    public static final float PEAK_CEIL_DB = -1f;
    private static final int SEG_MAX_MS = 2000;
    private static final int SHORT_CLIP_MS = 20000;
    private static final long WALL_BUDGET_MS = 2400L;

    public interface Callback { void done(Result r); }

    public static final class Result {
        public boolean ok;
        public float rmsDb;
        public float peakDb;
        public float gainDb;     // >0 = 提升，<0 = 衰减
        public int boostMb;      // LoudnessEnhancer.setTargetGain 用（毫贝），0 = 不用
        public float volume;     // MediaPlayer.setVolume 用（0..1），1 = 不衰减
        public int sampledMs;
        public int segments;
        public long tookMs;
        public String note = "";
    }

    private static ExecutorService exec;
    private static volatile int latest = 0;
    private static final LinkedHashMap<String, Result> CACHE = new LinkedHashMap<String, Result>(48, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Result> e) { return size() > 48; }
    };

    public static Result cacheGet(String key) {
        if (key == null || key.isEmpty()) return null;
        synchronized (CACHE) { return CACHE.get(key); }
    }

    public static void clearCache() { synchronized (CACHE) { CACHE.clear(); } }

    /**
     * @param key     缓存键（视频 key，例如 "dy:123" 或 url）
     * @param url     实际给 MediaExtractor 的地址（可能是本地缓存文件 / 代理流）
     */
    public static void submit(final Context ctx, final String key, final String url, final Map<String, String> headers, final Callback cb) {
        if (url == null || url.isEmpty()) return;
        final String ck = (key == null || key.isEmpty()) ? url : key;
        Result hit = cacheGet(ck);
        if (hit != null && cb != null) { cb.done(hit); return; }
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
                Result hit2 = cacheGet(ck);
                if (hit2 != null) { if (cb != null) cb.done(hit2); return; }
                if (ticket != latest) {                    // a newer clip was requested meanwhile: skip decoding this one
                    Result r = new Result(); r.note = "skipped(stale)"; r.volume = 1f;
                    if (cb != null) cb.done(r);
                    return;
                }
                Result r = analyze(ctx.getApplicationContext(), url, headers);
                synchronized (CACHE) { CACHE.put(ck, r); }
                if (cb != null) cb.done(r);
            } });
        } catch (Throwable t) {
            Result r = new Result(); r.note = "submit failed " + t; r.volume = 1f;
            if (cb != null) cb.done(r);
        }
    }

    private static final class Acc {
        double sumSq = 0, peak = 0;
        long n = 0;
        double blockSq = 0;
        long blockN = 0;
        long blockSamples;
        final ArrayList<Double> blocks = new ArrayList<>();   // 每块的平均能量（满刻度 1.0 的平方均值）
        Acc(long blockSamples) { this.blockSamples = blockSamples; }
        void add(double v) {
            sumSq += v * v;
            double a = v < 0 ? -v : v;
            if (a > peak) peak = a;
            n++;
            blockSq += v * v;
            blockN++;
            if (blockN >= blockSamples) { blocks.add(blockSq / blockN); blockSq = 0; blockN = 0; }
        }
        void flushBlock() {
            if (blockN >= blockSamples / 4) { blocks.add(blockSq / blockN); }
            blockSq = 0; blockN = 0;
        }
    }

    public static Result analyze(Context ctx, String url, Map<String, String> headers) {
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
            if (track < 0 || fmt == null) { r.note = "no audio track"; r.tookMs = SystemClock.elapsedRealtime() - t0; return r; }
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
            final long blockSamples = Math.max(1L, (long) sampleRate * channels * 400L / 1000L);
            final Acc acc = new Acc(blockSamples);

            // 采样区间（微秒）：短视频整条从 0 开始；长视频在 15% / 40% / 65% / 85% 各取 SEG_MAX_MS
            long[][] segs;
            if (durUs <= 0 || durUs <= SHORT_CLIP_MS * 1000L) {
                segs = new long[][] { { 0L, Math.min(durUs > 0 ? durUs : 8000000L, 8000000L) } };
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
                if (SystemClock.elapsedRealtime() - t0 > WALL_BUDGET_MS) { r.note = "budget"; break; }
                long sUs = segs[si][0], eUs = segs[si][1];
                if (eUs - sUs < 150000L) continue;
                try {
                    if (sUs > 0) { ex.seekTo(sUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC); dec.flush(); }
                } catch (Throwable ignored) {}
                boolean inDone = false, outDone = false;
                long segSamples = 0;
                while (!outDone) {
                    if (SystemClock.elapsedRealtime() - t0 > WALL_BUDGET_MS) { r.note = "budget"; break; }
                    if (!inDone) {
                        int inIdx = dec.dequeueInputBuffer(6000);
                        if (inIdx >= 0) {
                            ByteBuffer ib = dec.getInputBuffer(inIdx);
                            int sz = ex.readSampleData(ib, 0);
                            long ts = sz < 0 ? 0 : ex.getSampleTime();
                            if (sz < 0 || ts >= eUs) {
                                dec.queueInputBuffer(inIdx, 0, 0, ts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else {
                                dec.queueInputBuffer(inIdx, 0, sz, ts, 0);
                                ex.advance();
                            }
                        }
                    }
                    int outIdx = dec.dequeueOutputBuffer(info, 6000);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        try {
                            MediaFormat of = dec.getOutputFormat();
                            if (of != null && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEnc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        } catch (Throwable ignored) {}
                    } else if (outIdx >= 0) {
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (info.size > 0) {
                            ByteBuffer ob = dec.getOutputBuffer(outIdx);
                            if (ob != null) {
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                if (pcmEnc == 4) {
                                    FloatBuffer fb = ob.asFloatBuffer();
                                    int cnt = fb.remaining();
                                    for (int i = 0; i < cnt; i++) acc.add(fb.get());
                                    segSamples += cnt;
                                } else {
                                    ShortBuffer sb = ob.asShortBuffer();
                                    int cnt = sb.remaining();
                                    for (int i = 0; i < cnt; i++) acc.add(sb.get() / 32768.0);
                                    segSamples += cnt;
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false);
                        if (eos) outDone = true;
                        if (info.presentationTimeUs >= eUs && segSamples > 0) outDone = true;
                    }
                }
                if (segSamples >= 1024) { segDone++; acc.flushBlock(); }
            }
            r.tookMs = SystemClock.elapsedRealtime() - t0;
            r.segments = segDone;
            if (acc.n < 2048 || acc.blocks.isEmpty()) { r.note = "too few samples " + acc.n; return r; }

            // 门限平均：先找最响块，再平均所有「不比最响低 10dB 以上」的块
            double maxSq = 0;
            for (double b : acc.blocks) if (b > maxSq) maxSq = b;
            double gate = maxSq * 0.1;              // -10dB
            double sum = 0; int cnt = 0;
            for (double b : acc.blocks) { if (b >= gate) { sum += b; cnt++; } }
            double rmsSq = cnt > 0 ? sum / cnt : (acc.sumSq / acc.n);
            double rms = Math.sqrt(rmsSq);
            if (rms < 1e-5) rms = 1e-5;
            double pk = Math.max(acc.peak, 1e-5);
            r.rmsDb = (float) (20.0 * Math.log10(rms));
            r.peakDb = (float) (20.0 * Math.log10(pk));
            r.sampledMs = (int) (acc.n * 1000L / ((long) sampleRate * channels));
            float gainDb = TARGET_RMS_DB - r.rmsDb;
            if (gainDb > MAX_BOOST_DB) gainDb = MAX_BOOST_DB;
            if (gainDb < MAX_CUT_DB) gainDb = MAX_CUT_DB;
            if (gainDb > 0) {
                float byPeak = PEAK_CEIL_DB - r.peakDb;        // 提升后峰值不超过 -1 dBFS，避免破音
                if (gainDb > byPeak) gainDb = byPeak;
                if (gainDb < 0) gainDb = 0;
            }
            r.gainDb = gainDb;
            if (gainDb > 0) {
                r.boostMb = Math.round(gainDb * 100f);
                r.volume = 1f;
            } else {
                r.boostMb = 0;
                r.volume = (float) Math.pow(10.0, gainDb / 20.0);
                if (r.volume > 1f) r.volume = 1f;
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
