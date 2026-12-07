package com.phonecam.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Streaming WAV header for the live sound stream: 16-bit signed little-endian PCM, mono.
 * The camera writes {@link #header(int)} once, then raw PCM forever. Sizes are set to
 * 0xFFFFFFFF ("unknown length"), which browsers and the viewer both accept.
 */
public final class WavFormat {

    private WavFormat() {
    }

    public static final int BITS_PER_SAMPLE = 16;
    public static final int CHANNELS = 1;
    public static final int HEADER_SIZE = 44;

    /** A 44-byte RIFF/WAVE header for an endless 16-bit mono PCM stream. */
    public static byte[] header(int sampleRate) {
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate");
        int blockAlign = CHANNELS * BITS_PER_SAMPLE / 8;
        byte[] h = new byte[HEADER_SIZE];
        ascii(h, 0, "RIFF");
        le32(h, 4, 0xFFFFFFFF);
        ascii(h, 8, "WAVE");
        ascii(h, 12, "fmt ");
        le32(h, 16, 16);              // fmt chunk size
        le16(h, 20, 1);               // PCM
        le16(h, 22, CHANNELS);
        le32(h, 24, sampleRate);
        le32(h, 28, sampleRate * blockAlign);
        le16(h, 32, blockAlign);
        le16(h, 34, BITS_PER_SAMPLE);
        ascii(h, 36, "data");
        le32(h, 40, 0xFFFFFFFF);
        return h;
    }

    /** What {@link #readHeader} found. */
    public static final class Info {
        public final int sampleRate;
        public final int channels;
        public final int bitsPerSample;

        Info(int sampleRate, int channels, int bitsPerSample) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitsPerSample = bitsPerSample;
        }
    }

    /**
     * Reads a WAV header from the stream and leaves it positioned at the first PCM byte.
     * Skips unknown chunks (e.g. LIST). Accepts only PCM; throws IOException otherwise.
     */
    public static Info readHeader(InputStream in) throws IOException {
        byte[] b = new byte[12];
        readFully(in, b, 12);
        if (!"RIFF".equals(str(b, 0)) || !"WAVE".equals(str(b, 8))) {
            throw new IOException("Not a WAV stream");
        }
        Info info = null;
        byte[] ch = new byte[8];
        for (int guard = 0; guard < 32; guard++) {
            readFully(in, ch, 8);
            String id = str(ch, 0);
            long size = u32(ch, 4);
            if ("data".equals(id)) {
                if (info == null) throw new IOException("WAV data before fmt");
                return info;
            }
            if (size > 1 << 20) throw new IOException("WAV chunk too large: " + id);
            byte[] body = new byte[(int) size + (int) (size & 1)];
            readFully(in, body, body.length);
            if ("fmt ".equals(id)) {
                if (size < 16) throw new IOException("Bad fmt chunk");
                int format = u16(body, 0);
                if (format != 1) throw new IOException("Not PCM (format " + format + ")");
                info = new Info((int) u32(body, 4), u16(body, 2), u16(body, 14));
            }
        }
        throw new IOException("No WAV data chunk");
    }

    private static void readFully(InputStream in, byte[] b, int n) throws IOException {
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("WAV header truncated");
            off += r;
        }
    }

    private static String str(byte[] b, int off) {
        return new String(b, off, 4, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static void ascii(byte[] h, int off, String s) {
        for (int i = 0; i < 4; i++) h[off + i] = (byte) s.charAt(i);
    }

    private static void le16(byte[] h, int off, int v) {
        h[off] = (byte) v;
        h[off + 1] = (byte) (v >>> 8);
    }

    private static void le32(byte[] h, int off, int v) {
        le16(h, off, v);
        le16(h, off + 2, v >>> 16);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | (b[off + 1] & 0xFF) << 8;
    }

    private static long u32(byte[] b, int off) {
        return (u16(b, off) | (long) u16(b, off + 2) << 16) & 0xFFFFFFFFL;
    }
}
