package com.phonecam.cctv;

import java.util.ArrayDeque;
import java.util.Timer;
import java.util.TimerTask;

/**
 * Ring of recent PCM chunks for /audio listeners (pure Java, no Android classes).
 * The capture thread publishes; each HTTP thread reads with {@link #await}. A reader
 * that is more than 0.5 s behind skips ahead to the newest chunks.
 * The hub also counts listeners and tells its callback when capture should run.
 */
public final class AudioHub {

    /** Called (never concurrently) when capture should start (true) or stop (false). */
    public interface Callback {
        void onCaptureWanted(boolean wanted);
    }

    public static final class Chunk {
        public final byte[] pcm;
        public final long seq;

        Chunk(byte[] pcm, long seq) {
            this.pcm = pcm;
            this.seq = seq;
        }
    }

    /** What a listener gets when it joins. */
    public static final class Session {
        public final int generation;
        public final long seq;

        Session(int generation, long seq) {
            this.generation = generation;
            this.seq = seq;
        }
    }

    private static final int MAX_CHUNKS = 50;          // about 2 s of 40 ms chunks
    private static final long MAX_BEHIND_MS = 500;
    private static final long KEEP_WHEN_SKIPPING_MS = 120;
    private static final long GRACE_MS = 2000;

    private final Object cbLock = new Object();
    private final ArrayDeque<Chunk> ring = new ArrayDeque<>();
    private final long graceMs;

    private Callback callback;
    private Timer timer;
    private long seq;
    private int listeners;
    private int generation;
    private int sampleRate;
    private boolean active;     // capture is wanted (some listener, or in the grace period)
    private boolean applied;    // what the callback was last told
    private boolean failed;
    private boolean shutdown;
    private long graceToken;

    public AudioHub() {
        this(GRACE_MS);
    }

    public AudioHub(long graceMs) {
        this.graceMs = graceMs;
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    public synchronized void setCallback(Callback cb) {
        callback = cb;
    }

    /** Optional: told the listener count after every join/leave (called outside the lock). */
    public interface CountObserver {
        void onCount(int listeners);
    }

    private volatile CountObserver observer;

    public void setListenerObserver(CountObserver o) {
        observer = o;
    }

    private void notifyCount(int n) {
        CountObserver o = observer;
        if (o != null) o.onCount(n);
    }

    // ------------------------------------------------------------ capture side

    public synchronized void publish(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        seq++;
        ring.addLast(new Chunk(pcm, seq));
        while (ring.size() > MAX_CHUNKS) ring.removeFirst();
        notifyAll();
    }

    /** Capture is running at this rate; waiting listeners may now send their header. */
    public synchronized void setSampleRate(int rate) {
        sampleRate = rate;
        failed = false;
        notifyAll();
    }

    /** Capture could not start or died: close all listeners; the next listener retries. */
    public synchronized void captureFailed() {
        failed = true;
        active = false;
        applied = false;
        sampleRate = 0;
        graceToken++;
        generation++;
        notifyAll();
    }

    /** 0 until capture has started. */
    public synchronized int sampleRate() {
        return sampleRate;
    }

    // ---------------------------------------------------------- listener side

    /** Registers a listener. Starts capture when it is not already wanted. */
    public Session join() {
        Session s;
        int n;
        synchronized (this) {
            listeners++;
            graceToken++;
            if (!active && !shutdown) {
                active = true;
                failed = false;
            }
            s = new Session(generation, seq);
            n = listeners;
        }
        notifyCount(n);
        syncCapture();
        return s;
    }

    public void leave() {
        int n;
        synchronized (this) {
            if (listeners > 0) listeners--;
            n = listeners;
            if (listeners == 0 && active && !shutdown) {
                final long token = ++graceToken;
                if (timer == null) timer = new Timer("audio-grace", true);
                timer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        graceExpired(token);
                    }
                }, graceMs);
            }
        }
        notifyCount(n);
    }

    private void graceExpired(long token) {
        synchronized (this) {
            if (token != graceToken || listeners > 0) return;
            active = false;
        }
        syncCapture();
    }

    public synchronized int listenerCount() {
        return listeners;
    }

    public synchronized int generation() {
        return generation;
    }

    /** Waits until capture reports its rate. Returns 0 on timeout, failure or closure. */
    public synchronized int awaitSampleRate(int gen, long timeoutMs) throws InterruptedException {
        long end = nowMs() + timeoutMs;
        while (sampleRate <= 0) {
            if (failed || generation != gen || shutdown) return 0;
            long left = end - nowMs();
            if (left <= 0) return 0;
            wait(left);
        }
        return generation == gen ? sampleRate : 0;
    }

    /**
     * Waits for the next chunk after lastSeq. Returns null on timeout or when the listener's
     * generation was closed (check {@link #generation()}). Skips ahead if too far behind.
     */
    public synchronized Chunk await(long lastSeq, int gen, long timeoutMs)
            throws InterruptedException {
        long end = nowMs() + timeoutMs;
        while (true) {
            if (generation != gen || shutdown) return null;
            if (!ring.isEmpty() && ring.peekLast().seq > lastSeq) {
                return next(lastSeq);
            }
            long left = end - nowMs();
            if (left <= 0) return null;
            wait(left);
        }
    }

    private Chunk next(long lastSeq) {
        int rate = sampleRate > 0 ? sampleRate : 16000;
        long behindBytes = 0;
        Chunk first = null;
        for (Chunk c : ring) {
            if (c.seq > lastSeq) {
                if (first == null) first = c;
                behindBytes += c.pcm.length;
            }
        }
        long behindMs = behindBytes * 1000L / (2L * rate);
        if (behindMs <= MAX_BEHIND_MS) return first;
        // Too far behind: jump to the newest ~KEEP_WHEN_SKIPPING_MS of audio.
        long keepBytes = 0;
        Chunk pick = ring.peekLast();
        java.util.Iterator<Chunk> it = ring.descendingIterator();
        while (it.hasNext()) {
            Chunk c = it.next();
            keepBytes += c.pcm.length;
            pick = c;
            if (keepBytes * 1000L / (2L * rate) >= KEEP_WHEN_SKIPPING_MS) break;
        }
        return pick;
    }

    public synchronized long currentSeq() {
        return seq;
    }

    // ------------------------------------------------------------ closing

    /** Closes every current /audio connection (new ones may join afterwards). */
    public synchronized void closeAll() {
        generation++;
        notifyAll();
    }

    /** audio=0: close all listeners and stop capture now. */
    public void forceStop() {
        synchronized (this) {
            generation++;
            active = false;
            graceToken++;
            notifyAll();
        }
        syncCapture();
    }

    /** Service is going away. */
    public void shutdown() {
        synchronized (this) {
            shutdown = true;
            generation++;
            active = false;
            graceToken++;
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
            notifyAll();
        }
        syncCapture();
    }

    private void syncCapture() {
        synchronized (cbLock) {
            boolean want;
            boolean call;
            Callback cb;
            synchronized (this) {
                want = active;
                call = want != applied;
                applied = want;
                cb = callback;
            }
            if (call && cb != null) cb.onCaptureWanted(want);
        }
    }
}
