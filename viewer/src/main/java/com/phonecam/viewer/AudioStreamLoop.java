package com.phonecam.viewer;

import com.phonecam.protocol.WavFormat;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executor;

/**
 * Network + parsing + latency control for the live sound stream, independent of Android.
 * {@link AudioPlayer} plugs in an AudioTrack sink; tests plug in a fake one.
 */
final class AudioStreamLoop implements Runnable {

    /** Where decoded PCM goes. All methods are called from the worker thread only. */
    interface Sink {
        /** Frames written to the device but not yet played. */
        long pendingFrames();

        /** Writes whole frames of 16-bit little-endian PCM; may block briefly. */
        void write(byte[] data, int off, int len) throws IOException;

        void play();

        void release();
    }

    interface SinkFactory {
        Sink open(int sampleRate, int channels) throws IOException;
    }

    interface Events {
        void onAudioState(int state, String message);
    }

    static final long[] BACKOFF_MS = {1000, 2000, 4000, 5000};
    static final long UNAVAILABLE_RETRY_MS = 5000;
    static final int MAX_PENDING_MS = 300;
    static final int START_BUFFER_MS = 100;
    static final int READ_BYTES = 2048;

    private final String url;
    private final String auth;
    private final SinkFactory factory;
    private final Executor poster;
    private final Events events;
    private final Object sleepLock = new Object();
    private volatile boolean cancelled;
    private volatile HttpURLConnection conn;

    // statistics (read by tests)
    volatile long framesAccepted;
    volatile long framesDropped;
    volatile int lastSampleRate;

    AudioStreamLoop(String url, String auth, SinkFactory factory, Executor poster, Events events) {
        this.url = url;
        this.auth = auth;
        this.factory = factory;
        this.poster = poster;
        this.events = events;
    }

    // ---- pure helpers (JVM-testable) ----

    /** Frames still queued: written minus played, tolerant of the 32-bit head position wrapping. */
    static long pendingFrames(long framesWritten, int headPosition) {
        long p = (framesWritten - (headPosition & 0xFFFFFFFFL)) & 0xFFFFFFFFL;
        return p > 0x7FFFFFFFL ? 0 : p;
    }

    /** True when more than {@link #MAX_PENDING_MS} of audio is already queued. */
    static boolean shouldDrop(long pendingFrames, int sampleRate) {
        return pendingFrames * 1000L > (long) MAX_PENDING_MS * sampleRate;
    }

    /** Largest multiple of frameBytes not above have. */
    static int alignedLength(int have, int frameBytes) {
        return have - have % frameBytes;
    }

    static int framesForMs(int ms, int sampleRate) {
        return (int) ((long) ms * sampleRate / 1000L);
    }

    // ---- control ----

    void cancel() {
        cancelled = true;
        final HttpURLConnection c = conn;
        if (c != null) {
            Thread d = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }, "audio-disconnect");
            d.setDaemon(true);
            d.start();
        }
        synchronized (sleepLock) {
            sleepLock.notifyAll();
        }
    }

    boolean isCancelled() {
        return cancelled;
    }

    private void emit(final int state, final String msg) {
        if (cancelled) return;
        try {
            poster.execute(new Runnable() {
                @Override
                public void run() {
                    if (!cancelled) events.onAudioState(state, msg);
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    // ---- worker ----

    @Override
    public void run() {
        int attempt = 0;
        while (!cancelled) {
            emit(AudioPlayer.CONNECTING, "Connecting");
            long delay = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
            attempt++;
            String error = "Sound connection failed";
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                conn = c;
                if (cancelled) return;
                c.setConnectTimeout(5000);
                c.setReadTimeout(10000);
                c.setUseCaches(false);
                if (auth != null) c.setRequestProperty("Authorization", auth);
                int code = c.getResponseCode();
                if (cancelled) return;
                if (code == 401) {
                    emit(AudioPlayer.AUTH_FAILED, "Wrong password");
                    return;
                }
                if (code == 503) {
                    emit(AudioPlayer.UNAVAILABLE, "Sound is off at the camera");
                    delay = UNAVAILABLE_RETRY_MS;
                    error = null;
                } else if (code != 200) {
                    error = "Camera error (HTTP " + code + ")";
                } else {
                    boolean played = stream(c.getInputStream());
                    if (played) {
                        attempt = 1;
                        delay = BACKOFF_MS[0];
                    }
                    error = "Sound connection lost";
                }
            } catch (IOException e) {
                String m = e.getMessage();
                if (!cancelled && m != null && m.contains("401")) {
                    emit(AudioPlayer.AUTH_FAILED, "Wrong password");
                    return;
                }
            } catch (RuntimeException e) {
                // bad data or platform hiccup: retry
            } finally {
                conn = null;
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (cancelled) return;
            if (error != null) emit(AudioPlayer.ERROR, error);
            long end = System.currentTimeMillis() + delay;
            synchronized (sleepLock) {
                while (!cancelled) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    try {
                        sleepLock.wait(left);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }
    }

    /** Reads the WAV stream until it ends or fails. Returns true if audio was played. */
    private boolean stream(InputStream in) throws IOException {
        WavFormat.Info info = WavFormat.readHeader(in);
        if (info.bitsPerSample != 16 || info.channels < 1 || info.channels > 2
                || info.sampleRate < 4000 || info.sampleRate > 48000) {
            throw new IOException("Unsupported audio format");
        }
        lastSampleRate = info.sampleRate;
        if (cancelled) return false;
        final int rate = info.sampleRate;
        final int frameBytes = 2 * info.channels;
        Sink sink = factory.open(rate, info.channels);
        boolean playing = false;
        try {
            if (cancelled) return false;
            byte[] buf = new byte[READ_BYTES - READ_BYTES % frameBytes + frameBytes];
            int carry = 0;
            long written = 0;
            int startFrames = framesForMs(START_BUFFER_MS, rate);
            while (!cancelled) {
                int n = in.read(buf, carry, buf.length - carry);
                if (n < 0) break;
                if (n == 0) continue;
                int total = carry + n;
                int usable = alignedLength(total, frameBytes);
                carry = total - usable;
                if (usable > 0) {
                    int frames = usable / frameBytes;
                    if (shouldDrop(sink.pendingFrames(), rate)) {
                        framesDropped += frames;
                    } else {
                        sink.write(buf, 0, usable);
                        written += frames;
                        framesAccepted += frames;
                        if (!playing && written >= startFrames) {
                            sink.play();
                            playing = true;
                            emit(AudioPlayer.PLAYING, "Playing");
                        }
                    }
                }
                if (carry > 0) System.arraycopy(buf, usable, buf, 0, carry);
            }
        } finally {
            try {
                sink.release();
            } catch (RuntimeException ignored) {
            }
        }
        return playing;
    }
}
