package com.sanhe.sv.sign;

import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * Douyin web a_bogus signature, ported to Java from MyDouyin internal/sign/abogus.go
 * (Apache-2.0) which itself ports Evil0ctal/Douyin_TikTok_Download_API bdms.js.
 */
public final class ABogus {
    private static final String SALT = "dhzx";
    private static final int PAYLOAD_KEY = 0xD3;
    private static final int PAGE_ID = 6241;
    private static final int AID = 6383;
    private static final long FORTNIGHT_EPOCH = 1_721_836_800_000L;
    private static final String ALPHABET_S3 = "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe";
    private static final String ALPHABET_S4 = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe";
    public static final String DEFAULT_BROWSER_INFO = "1920|947|1920|1032|1920|1032|1920|1080|Win32";
    private static final byte[] NOISE_MASKS = {(byte) 0x91, 0x42, 0x2C};
    private static final byte[] DATA_MASKS = {0x6E, (byte) 0xBD, (byte) 0xD3};
    private static final int[] FIELD_ORDER = {
        34, 44, 56, 61, 73, 29, 70, 45, 35, 49, 38, 66, 51, 68, 28, 48, 64, 47, 30, 71,
        26, 55, 31, 69, 59, 40, 62, 63, 27, 72, 41, 74, 57, 52, 42, 39, 33, 67, 53, 43,
        65, 46, 36, 24, 60, 32, 79, 80, 84, 85
    };

    private final String userAgent;
    private final Random rng = new Random();
    public String browserInfo = DEFAULT_BROWSER_INFO;

    public ABogus(String userAgent) { this.userAgent = userAgent; }

    public synchronized String sign(String query, String body) {
        return sign(query, body, System.currentTimeMillis());
    }

    synchronized String sign(String query, String body, long now) {
        int[] f = fields(query, body, now);
        byte[] version = concat(maskPair(1, 0, -1, -1), maskPair(1, 0, probeNoise(), rng.nextInt(255) & 0x4D | 0xB2));
        byte checksum = 0;
        for (byte b : version) checksum ^= b;
        java.io.ByteArrayOutputStream plain = new java.io.ByteArrayOutputStream();
        for (int n : FIELD_ORDER) { checksum ^= (byte) f[n]; plain.write(f[n] & 0xFF); }
        byte[] info = jsBytes(browserInfo);
        plain.write(info, 0, info.length);
        byte[] tail = jsBytes(itoa((now + 3) & 0xFF) + ",");
        plain.write(tail, 0, tail.length);
        plain.write(checksum & 0xFF);
        byte[] header = maskPair(3, 82, -1, rng.nextInt(40));
        byte[] frame = expandNoise(plain.toByteArray());
        byte[] sealed = rc4(new byte[]{(byte) PAYLOAD_KEY}, concat(version, frame));
        return b64(concat(header, sealed), ALPHABET_S4);
    }

    private int[] fields(String query, String body, long now) {
        byte[] qd = digestTwice(query);
        byte[] bd = digestTwice(body);
        byte[] ud = SM3.hash(b64(rc4(new byte[]{0, 1, 14}, jsBytes(userAgent.trim())), ALPHABET_S3).getBytes(StandardCharsets.UTF_8));
        int[] f = new int[96];
        f[24] = 41;
        f[26] = (int) ((now - FORTNIGHT_EPOCH) / (1000L * 60 * 60 * 24 * 14)) & 0xFF;
        f[27] = 6; f[28] = 3; f[35] = 1; f[36] = 0; f[38] = 0x21; f[39] = 0; f[66] = 3;
        byte[] info = jsBytes(browserInfo);
        f[79] = info.length & 0xFF; f[80] = (info.length >> 8) & 0xFF;
        byte[] tail = jsBytes(itoa((now + 3) & 0xFF) + ",");
        f[84] = tail.length & 0xFF; f[85] = (tail.length >> 8) & 0xFF;
        le(f, 29, now, 6);
        le(f, 44, 14, 4);
        le(f, 40, 0, 4);
        le(f, 60, now - 1, 6);
        le(f, 67, PAGE_ID, 4);
        le(f, 71, AID, 4);
        chain(f, qd, new int[]{48, 49, 51}, 9, 18, new int[]{3, 11, 12});
        chain(f, bd, new int[]{52, 53, 55}, 10, 19, new int[]{4, 8, 9});
        chain(f, ud, new int[]{56, 57, 59}, 11, 21, new int[]{5, 12, 13});
        return f;
    }

    private static void chain(int[] f, byte[] d, int[] slots, int i0, int i1, int[] canary) {
        f[slots[0]] = d[i0] & 0xFF;
        f[slots[1]] = d[i1] & 0xFF;
        f[slots[2]] = canaryOf(d, canary[1], canary[0], canary[2]) & 0xFF;
    }

    private static byte canaryOf(byte[] d, int sentinel, int offset, int fallback) {
        for (int i = offset; i < d.length; i++) if ((d[i] & 0xFF) != sentinel) return d[i];
        return (byte) fallback;
    }

    private static void le(int[] f, int first, long v, int n) {
        for (int i = 0; i < n; i++) f[first + i] = (int) ((v >>> (8 * i)) & 0xFF);
    }

    private static byte[] digestTwice(String text) {
        byte[] d = SM3.hash((text + SALT).getBytes(StandardCharsets.UTF_8));
        return SM3.hash(d);
    }

    static byte[] jsBytes(String s) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char u = s.charAt(i);
            if ((u & 0xFF00) != 0) out.write((u >> 8) & 0xFF);
            out.write(u & 0xFF);
        }
        return out.toByteArray();
    }

    private byte probeNoise() {
        int v = rng.nextInt(240);
        if (v > 109) v += v % 2 + 1;
        return (byte) v;
    }

    private byte[] maskPair(int a, int b, int low, int high) {
        int noise = rng.nextInt(65535);
        if (low < 0) low = noise & 0xFF;
        if (high < 0) high = (noise >> 8) & 0xFF;
        int l = low, h = high;
        return new byte[]{
            (byte) (l & 0xAA | a & 0x55), (byte) (l & 0x55 | a & 0xAA),
            (byte) (h & 0xAA | b & 0x55), (byte) (h & 0x55 | b & 0xAA)
        };
    }

    private byte[] expandNoise(byte[] body) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int off = 0; off < body.length; off += 3) {
            int len = Math.min(3, body.length - off);
            if (len < 3) {
                out.write(body[off]);
                if (len > 1 && body[off + 1] != 0) out.write(body[off + 1]);
                continue;
            }
            int noise = rng.nextInt(1000);
            for (int i = 0; i < 3; i++) out.write(noise & NOISE_MASKS[i] | body[off + i] & DATA_MASKS[i]);
            out.write(body[off] & NOISE_MASKS[0] | body[off + 1] & NOISE_MASKS[1] | body[off + 2] & NOISE_MASKS[2]);
        }
        return out.toByteArray();
    }

    static byte[] rc4(byte[] key, byte[] data) {
        int[] box = new int[256];
        for (int i = 0; i < 256; i++) box[255 - i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j * box[i] + j + (key[i % key.length] & 0xFF)) % 256;
            int t = box[i]; box[i] = box[j]; box[j] = t;
        }
        byte[] out = new byte[data.length];
        int i = 0; j = 0;
        for (int n = 0; n < data.length; n++) {
            i = (i + 1) % 256;
            j = (j + box[i]) % 256;
            int t = box[i]; box[i] = box[j]; box[j] = t;
            out[n] = (byte) (data[n] ^ box[(box[i] + box[j]) % 256]);
        }
        return out;
    }

    static String b64(byte[] data, String alphabet) {
        StringBuilder out = new StringBuilder();
        for (int off = 0; off < data.length; off += 3) {
            int len = Math.min(3, data.length - off);
            int b0 = data[off] & 0xFF;
            int b1 = len > 1 ? data[off + 1] & 0xFF : 0;
            int b2 = len > 2 ? data[off + 2] & 0xFF : 0;
            int v = b0 << 16 | b1 << 8 | b2;
            int[] shifts = {18, 12, 6, 0};
            for (int k = 0; k < 4; k++) if (k <= len) out.append(alphabet.charAt((v >> shifts[k]) & 0x3F));
        }
        while (out.length() % 4 != 0) out.append('=');
        return out.toString();
    }

    private static String itoa(long n) { return Long.toString(n); }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
