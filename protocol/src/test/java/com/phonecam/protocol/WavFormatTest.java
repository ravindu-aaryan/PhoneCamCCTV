package com.phonecam.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

final class WavFormatTest {

    private WavFormatTest() {
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("WavFormat: " + msg);
    }

    static void run() {
        try {
            runAll();
        } catch (IOException e) {
            throw new AssertionError("WavFormat: unexpected " + e);
        }
    }

    private static void runAll() throws IOException {
        for (int rate : Protocol.AUDIO_FALLBACK_RATES) {
            byte[] h = WavFormat.header(rate);
            check(h.length == WavFormat.HEADER_SIZE, "size");
            ByteArrayInputStream in = new ByteArrayInputStream(concat(h, new byte[]{1, 2, 3, 4}));
            WavFormat.Info info = WavFormat.readHeader(in);
            check(info.sampleRate == rate, "rate " + rate);
            check(info.channels == 1 && info.bitsPerSample == 16, "format");
            check(in.read() == 1, "positioned at first PCM byte");
        }

        // A header with an extra LIST chunk (odd size, padded) between fmt and data.
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] h = WavFormat.header(44100);
        o.write(h, 0, 36);
        o.write(new byte[]{'L', 'I', 'S', 'T', 3, 0, 0, 0, 9, 9, 9, 0});
        o.write(h, 36, 8);
        o.write(42);
        ByteArrayInputStream in = new ByteArrayInputStream(o.toByteArray());
        check(WavFormat.readHeader(in).sampleRate == 44100, "LIST chunk skipped");
        check(in.read() == 42, "positioned after LIST");

        expectFail(new byte[0], "empty");
        expectFail(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'A', 'V', 'I', ' '}, "not WAVE");
        byte[] bad = WavFormat.header(16000);
        bad[20] = 3; // IEEE float, not PCM
        expectFail(bad, "non-PCM");
        byte[] cut = new byte[30];
        System.arraycopy(WavFormat.header(16000), 0, cut, 0, 30);
        expectFail(cut, "truncated");
    }

    private static void expectFail(byte[] data, String what) {
        try {
            WavFormat.readHeader(new ByteArrayInputStream(data));
        } catch (IOException e) {
            return;
        }
        throw new AssertionError("WavFormat: expected failure for " + what);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
