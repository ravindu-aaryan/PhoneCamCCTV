package com.phonecam.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

/** Plain-main style tests for MjpegStreamReader; called from SelfTest. */
public final class MjpegStreamReaderTest {
    private MjpegStreamReaderTest() {
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("MjpegStreamReaderTest: " + msg);
    }

    /** A fake JPEG: SOI, APP0, an APP1 holding a fake thumbnail with its own EOI, SOS, data, EOI. */
    private static byte[] jpeg(int seed, int size) {
        Random r = new Random(seed);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0xFF); o.write(0xD8);
        o.write(0xFF); o.write(0xE0); o.write(0); o.write(6); o.write(1); o.write(2); o.write(3); o.write(4);
        o.write(0xFF); o.write(0xE1); o.write(0); o.write(8);
        o.write(0xFF); o.write(0xD8); o.write(0xFF); o.write(0xD9); o.write(7); o.write(8); // thumbnail
        o.write(0xFF); o.write(0xDA); o.write(0); o.write(4); o.write(0); o.write(0);
        for (int i = 0; i < size; i++) {
            int b = r.nextInt(256);
            o.write(b);
            if (b == 0xFF) o.write(0); // byte stuffing
        }
        o.write(0xFF); o.write(0xD0); // RST
        o.write(0xFF); o.write(0xD9);
        return o.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    private static byte[] partCl(String boundary, byte[] j) {
        return cat(ascii("--" + boundary + "\r\nContent-Type: image/jpeg\r\nContent-Length: " + j.length + "\r\n\r\n"),
                j, ascii("\r\n"));
    }

    private static byte[] partNoCl(String boundary, byte[] j) {
        return cat(ascii("--" + boundary + "\r\nContent-Type: image/jpeg\r\n\r\n"), j, ascii("\r\n"));
    }

    /** InputStream that returns at most a few bytes per read, to exercise buffer edges. */
    private static InputStream dribble(byte[] d, int max) {
        return new ByteArrayInputStream(d) {
            private final Random r = new Random(5);

            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1 + r.nextInt(max)));
            }
        };
    }

    public static void run() {
        try {
            runAll();
        } catch (IOException e) {
            throw new AssertionError("MjpegStreamReaderTest: unexpected " + e);
        }
    }

    private static void expectFrames(InputStream in, byte[]... frames) throws IOException {
        MjpegStreamReader r = new MjpegStreamReader(in);
        for (int i = 0; i < frames.length; i++) {
            byte[] f = r.readFrame();
            check(f != null, "frame " + i + " null");
            check(Arrays.equals(f, frames[i]), "frame " + i + " differs");
        }
        check(r.readFrame() == null, "expected clean EOF");
        check(r.readFrame() == null, "EOF is sticky");
    }

    private static void runAll() throws IOException {
        byte[] a = jpeg(1, 3000), b = jpeg(2, 200000), c = jpeg(3, 10);

        // Content-Length frames, whole and dribbled
        byte[] cl = cat(partCl("phonecamframe", a), partCl("phonecamframe", b), partCl("phonecamframe", c));
        expectFrames(new ByteArrayInputStream(cl), a, b, c);
        expectFrames(dribble(cl, 7), a, b, c);
        expectFrames(dribble(cl, 5000), a, b, c);

        // No Content-Length (SOI/EOI scan), including EXIF thumbnail with inner EOI
        byte[] nocl = cat(partNoCl("phonecamframe", a), partNoCl("phonecamframe", b), partNoCl("phonecamframe", c));
        expectFrames(new ByteArrayInputStream(nocl), a, b, c);
        expectFrames(dribble(nocl, 3), a, b, c);

        // Different boundary, odd header case, no Content-Type, lowercase, LF only
        byte[] odd = cat(
                ascii("--myboundary\r\ncontent-length: " + a.length + "\r\n\r\n"), a, ascii("\r\n"),
                ascii("--myboundary\r\nCONTENT-LENGTH:" + b.length + "\r\n\r\n"), b, ascii("\r\n"),
                ascii("--myboundary\nContent-Length: " + c.length + "\n\n"), c, ascii("\n"));
        expectFrames(new ByteArrayInputStream(odd), a, b, c);

        // Extra blank lines and preamble junk, leading CRLFs
        byte[] extra = cat(ascii("\r\n\r\nsome preamble\r\n\r\n"), partCl("x", a), ascii("\r\n\r\n\r\n"),
                partNoCl("x", b), ascii("\r\n\r\n"), partCl("x", c));
        expectFrames(new ByteArrayInputStream(extra), a, b, c);

        // Closing delimiter ends the stream
        expectFrames(new ByteArrayInputStream(cat(partCl("q", a), ascii("--q--\r\n"))), a);

        // Empty stream and garbage-only stream: clean EOF
        expectFrames(new ByteArrayInputStream(new byte[0]));
        expectFrames(new ByteArrayInputStream(ascii("hello\r\nworld\r\n")));

        // Truncated last frame -> IOException (after earlier frames were delivered)
        byte[] full = cat(partCl("phonecamframe", a), partCl("phonecamframe", b));
        byte[] cut = Arrays.copyOf(full, full.length - 1000);
        MjpegStreamReader r = new MjpegStreamReader(new ByteArrayInputStream(cut));
        check(Arrays.equals(r.readFrame(), a), "first frame before truncation");
        try {
            r.readFrame();
            check(false, "truncated Content-Length frame should throw");
        } catch (IOException expected) {
            // documented behaviour
        }
        byte[] full2 = cat(partNoCl("phonecamframe", a), partNoCl("phonecamframe", b));
        r = new MjpegStreamReader(new ByteArrayInputStream(Arrays.copyOf(full2, full2.length - 1000)));
        check(Arrays.equals(r.readFrame(), a), "first scanned frame before truncation");
        try {
            r.readFrame();
            check(false, "truncated scanned frame should throw");
        } catch (IOException expected) {
            // documented behaviour
        }

        // Oversized frame -> IOException (declared length, and via scan)
        byte[] huge = ascii("--b\r\nContent-Length: " + (MjpegStreamReader.MAX_FRAME_BYTES + 1) + "\r\n\r\n");
        try {
            new MjpegStreamReader(new ByteArrayInputStream(huge)).readFrame();
            check(false, "oversized declared length should throw");
        } catch (IOException expected) {
            // ok
        }
        byte[] big = new byte[MjpegStreamReader.MAX_FRAME_BYTES + 100];
        big[0] = (byte) 0xFF;
        big[1] = (byte) 0xD8;
        try {
            new MjpegStreamReader(new ByteArrayInputStream(cat(ascii("--b\r\n\r\n"), big))).readFrame();
            check(false, "oversized scanned frame should throw");
        } catch (IOException expected) {
            // ok
        }
        System.out.println("MjpegStreamReaderTest passed");
    }

    public static void main(String[] args) {
        run();
    }
}
