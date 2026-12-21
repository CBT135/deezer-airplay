package com.cells.deezerairplay.core;

/**
 * Encodes 16-bit stereo PCM into an "uncompressed" ALAC frame, which every
 * AirPlay (RAOP) receiver accepts. Input: little-endian interleaved L/R.
 */
public final class AlacEncoder {

    private AlacEncoder() {}

    /** @param pcm FRAMES*4 bytes of little-endian stereo PCM. */
    public static byte[] encode(byte[] pcm, int frames) {
        int bits = 3 + 4 + 12 + 1 + 2 + 1 + frames * 32 + 3;
        byte[] out = new byte[(bits + 7) / 8];
        BitWriter w = new BitWriter(out);
        w.write(1, 3);   // channels - 1 (stereo)
        w.write(0, 4);   // unused
        w.write(0, 12);  // unused
        w.write(0, 1);   // has size: no, size comes from the fmtp (352)
        w.write(0, 2);   // unused
        w.write(1, 1);   // is not compressed
        for (int i = 0; i < frames; i++) {
            int o = i * 4;
            // left then right, each written big-endian
            w.write(pcm[o + 1] & 0xff, 8);
            w.write(pcm[o] & 0xff, 8);
            w.write(pcm[o + 3] & 0xff, 8);
            w.write(pcm[o + 2] & 0xff, 8);
        }
        w.write(7, 3);   // end tag
        return out;
    }

    private static final class BitWriter {
        private final byte[] buf;
        private int pos; // bit position

        BitWriter(byte[] buf) { this.buf = buf; }

        void write(int value, int n) {
            for (int i = n - 1; i >= 0; i--) {
                if (((value >> i) & 1) != 0) {
                    buf[pos >> 3] |= (byte) (0x80 >> (pos & 7));
                }
                pos++;
            }
        }
    }
}
