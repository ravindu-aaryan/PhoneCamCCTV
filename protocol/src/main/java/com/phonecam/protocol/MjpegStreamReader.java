package com.phonecam.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Reads JPEG frames from a multipart/x-mixed-replace (MJPEG) body.
 *
 * The stream must be positioned right after the HTTP response headers. Any boundary name is
 * accepted: a part starts at any line beginning with "--". Per part, headers are read up to the
 * blank line; with Content-Length exactly that many bytes are read, otherwise the JPEG is
 * delimited by walking its marker structure from SOI (FFD8) to EOI (FFD9), which is not fooled
 * by an EXIF thumbnail that contains its own EOI.
 *
 * Not thread safe. End of stream between frames gives null; end of stream inside a frame (or
 * inside part headers) throws IOException("truncated ...").
 */
public final class MjpegStreamReader {
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;
    private static final int MAX_LINE = 8192;

    private final InputStream in;
    private final byte[] buf = new byte[64 * 1024];
    private int pos;
    private int lim;
    private boolean eof;
    private boolean finished;

    private final byte[] line = new byte[MAX_LINE];
    private int lineLen;
    private byte[] scan = new byte[128 * 1024];
    private int scanLen;

    public MjpegStreamReader(InputStream in) {
        this.in = in;
    }

    /** Next complete JPEG, or null at clean end of stream. */
    public byte[] readFrame() throws IOException {
        if (finished) return null;
        while (true) {
            // 1. find a boundary line
            while (true) {
                if (!readLine()) {
                    finished = true;
                    return null;
                }
                if (lineLen >= 2 && line[0] == '-' && line[1] == '-') break;
            }
            if (lineLen >= 4 && line[lineLen - 1] == '-' && line[lineLen - 2] == '-'
                    && lineLen > 4) {
                // closing delimiter "--boundary--"
                finished = true;
                return null;
            }
            // 2. part headers
            int contentLength = -1;
            while (true) {
                if (!readLine()) throw new IOException("truncated part headers");
                if (lineLen == 0) break;
                int colon = -1;
                for (int i = 0; i < lineLen; i++) {
                    if (line[i] == ':') {
                        colon = i;
                        break;
                    }
                }
                if (colon == 14 && regionEqualsIgnoreCase(line, "content-length", 14)) {
                    contentLength = parseLong(colon + 1);
                }
            }
            // 3. body
            if (contentLength >= 0) {
                if (contentLength > MAX_FRAME_BYTES) {
                    throw new IOException("frame too large: " + contentLength);
                }
                if (contentLength == 0) continue;
                byte[] out = new byte[contentLength];
                readFully(out, 0, contentLength);
                return out;
            }
            if (readScanned()) return Arrays.copyOf(scan, scanLen);
            // no SOI found before next boundary: loop to next part
        }
    }

    // ---- JPEG delimiting without Content-Length ----

    /** Returns true if a frame is in scan[0..scanLen). */
    private boolean readScanned() throws IOException {
        scanLen = 0;
        // skip to SOI
        int skipped = 0;
        int prev = -1;
        while (true) {
            int c = read();
            if (c < 0) throw new IOException("truncated: end of stream before JPEG start");
            if (prev == 0xFF && c == 0xD8) break;
            prev = c;
            if (++skipped > MAX_FRAME_BYTES) throw new IOException("no JPEG start found");
        }
        append(0xFF);
        append(0xD8);
        while (true) {
            int c = read();
            if (c < 0) throw new IOException("truncated frame");
            append(c);
            if (c != 0xFF) {
                copyUntilFF();
                continue;
            }
            int m;
            do {
                m = read();
                if (m < 0) throw new IOException("truncated frame");
                append(m);
            } while (m == 0xFF);
            if (m == 0xD9) return true;
            if (m == 0 || m == 0x01 || m == 0xD8 || (m >= 0xD0 && m <= 0xD7)) continue;
            int hi = read();
            int lo = read();
            if (hi < 0 || lo < 0) throw new IOException("truncated frame");
            append(hi);
            append(lo);
            int segLen = (hi << 8 | lo) - 2;
            while (segLen > 0) {
                if (!fill()) throw new IOException("truncated frame");
                int n = Math.min(segLen, lim - pos);
                appendFromBuf(n);
                segLen -= n;
            }
        }
    }

    private void ensureScan(int extra) throws IOException {
        long need = (long) scanLen + extra;
        if (need > MAX_FRAME_BYTES) throw new IOException("frame too large");
        if (need > scan.length) {
            scan = Arrays.copyOf(scan, (int) Math.min(MAX_FRAME_BYTES, Math.max(need, scan.length * 2L)));
        }
    }

    private void append(int b) throws IOException {
        ensureScan(1);
        scan[scanLen++] = (byte) b;
    }

    private void appendFromBuf(int n) throws IOException {
        ensureScan(n);
        System.arraycopy(buf, pos, scan, scanLen, n);
        scanLen += n;
        pos += n;
    }

    /** Copies buffered bytes up to (not including) the next 0xFF into scan. */
    private void copyUntilFF() throws IOException {
        if (pos >= lim) return; // next read() refills
        int i = pos;
        while (i < lim && buf[i] != (byte) 0xFF) i++;
        appendFromBuf(i - pos);
    }

    // ---- buffered primitives ----

    private boolean fill() throws IOException {
        if (pos < lim) return true;
        if (eof) return false;
        int n;
        do {
            n = in.read(buf, 0, buf.length);
        } while (n == 0);
        if (n < 0) {
            eof = true;
            return false;
        }
        pos = 0;
        lim = n;
        return true;
    }

    private int read() throws IOException {
        if (pos >= lim && !fill()) return -1;
        return buf[pos++] & 0xFF;
    }

    private void readFully(byte[] dst, int off, int len) throws IOException {
        while (len > 0) {
            if (!fill()) throw new IOException("truncated frame");
            int n = Math.min(len, lim - pos);
            System.arraycopy(buf, pos, dst, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    /**
     * Reads one line (CRLF, LF or CR terminated) into line[0..lineLen) without the terminator.
     * Over-long lines are truncated. Returns false only if EOF hit with no bytes read.
     */
    private boolean readLine() throws IOException {
        lineLen = 0;
        boolean any = false;
        while (true) {
            int c = read();
            if (c < 0) return any;
            any = true;
            if (c == '\n') return true;
            if (c == '\r') {
                if (pos < lim || fill()) {
                    if (buf[pos] == '\n') pos++;
                }
                return true;
            }
            if (lineLen < MAX_LINE) line[lineLen++] = (byte) c;
        }
    }

    private static boolean regionEqualsIgnoreCase(byte[] b, String s, int n) {
        for (int i = 0; i < n; i++) {
            int c = b[i];
            if (c >= 'A' && c <= 'Z') c += 32;
            if (c != s.charAt(i)) return false;
        }
        return true;
    }

    private int parseLong(int from) {
        long v = -1;
        for (int i = from; i < lineLen; i++) {
            int c = line[i];
            if (c >= '0' && c <= '9') {
                v = (v < 0 ? 0 : v) * 10 + (c - '0');
                if (v > Integer.MAX_VALUE) return Integer.MAX_VALUE;
            } else if (c != ' ' && c != '\t') {
                if (v >= 0) break;
                return -1;
            }
        }
        return (int) v;
    }
}
