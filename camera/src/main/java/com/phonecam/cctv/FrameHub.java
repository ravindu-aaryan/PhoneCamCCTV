package com.phonecam.cctv;

import java.util.concurrent.atomic.AtomicInteger;

/** Holds the most recent JPEG frame and lets viewer threads wait for the next one. */
public final class FrameHub {

    public static final class Frame {
        public final byte[] jpeg;
        public final long seq;

        Frame(byte[] jpeg, long seq) {
            this.jpeg = jpeg;
            this.seq = seq;
        }
    }

    private final AtomicInteger viewers = new AtomicInteger();
    private volatile long snapshotWantedUntilMs;
    private byte[] latest;
    private long seq;

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    public synchronized void publish(byte[] jpeg) {
        latest = jpeg;
        seq++;
        notifyAll();
    }

    /** Waits for a frame newer than lastSeq. Returns null on timeout. */
    public synchronized Frame await(long lastSeq, long timeoutMs) throws InterruptedException {
        long end = nowMs() + timeoutMs;
        while (latest == null || seq == lastSeq) {
            long left = end - nowMs();
            if (left <= 0) return null;
            wait(left);
        }
        return new Frame(latest, seq);
    }

    public synchronized long currentSeq() {
        return seq;
    }

    public synchronized Frame latest() {
        return latest == null ? null : new Frame(latest, seq);
    }

    public void viewerJoined() {
        viewers.incrementAndGet();
    }

    public void viewerLeft() {
        viewers.decrementAndGet();
    }

    public int viewerCount() {
        return viewers.get();
    }

    public void requestSnapshot() {
        snapshotWantedUntilMs = nowMs() + 3000;
    }

    /** True when somebody is watching, so the camera thread should encode frames. */
    public boolean framesWanted() {
        return viewers.get() > 0 || nowMs() < snapshotWantedUntilMs;
    }
}
