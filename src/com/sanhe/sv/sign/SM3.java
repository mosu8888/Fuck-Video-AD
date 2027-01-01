package com.sanhe.sv.sign;

/** GB/T 32905-2016 SM3, ported from MyDouyin internal/sign/sm3.go (Apache-2.0). */
public final class SM3 {
    private SM3() {}

    private static int rotl(int x, int n) { return Integer.rotateLeft(x, n); }

    public static byte[] hash(byte[] msg) {
        int[] state = {0x7380166F, 0x4914B2B9, 0x172442D7, 0xDA8A0600, 0xA96F30BC, 0x163138AA, 0xE38DEE4D, 0xB0FB0E4E};
        int padLen = 64 - ((msg.length + 9) % 64);
        if (padLen == 64) padLen = 0;
        byte[] padded = new byte[msg.length + 1 + padLen + 8];
        System.arraycopy(msg, 0, padded, 0, msg.length);
        padded[msg.length] = (byte) 0x80;
        long bits = (long) msg.length * 8L;
        for (int i = 0; i < 8; i++) padded[padded.length - 8 + i] = (byte) (bits >>> (56 - 8 * i));
        int[] w = new int[68];
        for (int off = 0; off < padded.length; off += 64) {
            for (int i = 0; i < 16; i++) {
                int p = off + 4 * i;
                w[i] = ((padded[p] & 0xFF) << 24) | ((padded[p + 1] & 0xFF) << 16) | ((padded[p + 2] & 0xFF) << 8) | (padded[p + 3] & 0xFF);
            }
            for (int j = 16; j < 68; j++) {
                int x = w[j - 16] ^ w[j - 9] ^ rotl(w[j - 3], 15);
                int p1 = x ^ rotl(x, 15) ^ rotl(x, 23);
                w[j] = p1 ^ rotl(w[j - 13], 7) ^ w[j - 6];
            }
            int a = state[0], b = state[1], c = state[2], d = state[3], e = state[4], f = state[5], g = state[6], h = state[7];
            for (int j = 0; j < 64; j++) {
                int t, ff, gg;
                if (j < 16) { t = 0x79CC4519; ff = a ^ b ^ c; gg = e ^ f ^ g; }
                else { t = 0x7A879D8A; ff = (a & b) | (a & c) | (b & c); gg = (e & f) | (~e & g); }
                int ss1 = rotl(rotl(a, 12) + e + rotl(t, j), 7);
                int ss2 = ss1 ^ rotl(a, 12);
                int tt1 = ff + d + ss2 + (w[j] ^ w[j + 4]);
                int tt2 = gg + h + ss1 + w[j];
                d = c; c = rotl(b, 9); b = a; a = tt1;
                h = g; g = rotl(f, 19); f = e;
                e = tt2 ^ rotl(tt2, 9) ^ rotl(tt2, 17);
            }
            state[0] ^= a; state[1] ^= b; state[2] ^= c; state[3] ^= d;
            state[4] ^= e; state[5] ^= f; state[6] ^= g; state[7] ^= h;
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 8; i++) {
            out[4 * i] = (byte) (state[i] >>> 24);
            out[4 * i + 1] = (byte) (state[i] >>> 16);
            out[4 * i + 2] = (byte) (state[i] >>> 8);
            out[4 * i + 3] = (byte) state[i];
        }
        return out;
    }
}
