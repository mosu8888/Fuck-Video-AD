package com.sanhe.sv.data;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * v17.4: B站 DASH 合成工具。
 *
 * B站最高清（1080P）只在 DASH 里给，视频轨和音频轨是两条独立文件；
 * 这里把它们各自下到临时文件，再用 MediaMuxer 合成一个普通的 mp4（带音轨）。
 * 播放器、下载都只需要这一个成品文件。
 */
public final class DashMux {
    private DashMux() {}

    /** v17.7: 带 Cookie 的下载（B站 CDN 校验 Referer + Cookie，缺 Cookie 会 403）。 */
    public static int fetch(String url, File file, String ua, String referer, String cookie) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Referer", referer);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Origin", "https://www.bilibili.com");
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (cookie != null && !cookie.isEmpty()) c.setRequestProperty("Cookie", cookie);
            int code = c.getResponseCode();
            if (code != 200) { c.disconnect(); return code; }
            InputStream in = c.getInputStream();
            FileOutputStream out = new FileOutputStream(file);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while (!com.sanhe.sv.SvApp.IN_BACKGROUND && (n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { out.close(); } catch (Exception ignored) {}
            }
            return 200;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Exception ignored) {}
        }
    }

    /** 依次试 urls（备用线路），成功返回 200。 */
    public static int fetchAny(List<String> urls, File file, String ua, String referer, String cookie) throws IOException {
        int last = -1;
        for (String u : urls) {
            try { last = fetch(u, file, ua, referer, cookie); } catch (IOException e) { last = -1; continue; }
            if (last == 200 && file.length() > 0) return 200;
        }
        return last;
    }

    /** 兼容旧签名（不带 Cookie）。 */
    public static int fetchAny(List<String> urls, File file, String ua, String referer) throws IOException {
        return fetchAny(urls, file, ua, referer, null);
    }

    /** 把独立的视频轨与音频轨合成一个 mp4。成功返回 true。 */
    public static boolean mux(File vf, File af, File out) {
        MediaExtractor ve = null, ae = null;
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            ve = new MediaExtractor(); ve.setDataSource(vf.getAbsolutePath());
            ae = new MediaExtractor(); ae.setDataSource(af.getAbsolutePath());
            int vTrack = -1, aTrack = -1;
            for (int i = 0; i < ve.getTrackCount(); i++) {
                MediaFormat f = ve.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { vTrack = i; break; }
            }
            for (int i = 0; i < ae.getTrackCount(); i++) {
                MediaFormat f = ae.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { aTrack = i; break; }
            }
            if (vTrack < 0 || aTrack < 0) return false;
            ve.selectTrack(vTrack);
            ae.selectTrack(aTrack);
            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int vFmt = muxer.addTrack(ve.getTrackFormat(vTrack));
            int aFmt = muxer.addTrack(ae.getTrackFormat(aTrack));
            muxer.start();
            started = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
            while (true) {
                int sz = ve.readSampleData(buf, 0);
                if (sz < 0) break;
                info.offset = 0; info.size = sz;
                info.presentationTimeUs = ve.getSampleTime();
                info.flags = ve.getSampleFlags();
                muxer.writeSampleData(vFmt, buf, info);
                ve.advance();
            }
            while (true) {
                int sz = ae.readSampleData(buf, 0);
                if (sz < 0) break;
                info.offset = 0; info.size = sz;
                info.presentationTimeUs = ae.getSampleTime();
                info.flags = ae.getSampleFlags();
                muxer.writeSampleData(aFmt, buf, info);
                ae.advance();
            }
            muxer.stop();
            started = false;
            return out.length() > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (started) muxer.stop(); } catch (Throwable ignored) {}
            try { if (muxer != null) muxer.release(); } catch (Throwable ignored) {}
            try { if (ve != null) ve.release(); } catch (Throwable ignored) {}
            try { if (ae != null) ae.release(); } catch (Throwable ignored) {}
        }
    }
}
