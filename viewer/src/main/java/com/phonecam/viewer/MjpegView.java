package com.phonecam.viewer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;

import com.phonecam.protocol.MjpegStreamReader;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Shows an MJPEG stream. Call setSource() then start(); call stop() in onPause/onStop.
 * Listener callbacks are always delivered on the main thread and never after stop().
 */
public class MjpegView extends View {

    public static final int STATE_CONNECTING = 0;
    public static final int STATE_LIVE = 1;
    public static final int STATE_AUTH_FAILED = 2;
    public static final int STATE_ERROR = 3;

    public interface Listener {
        void onStateChanged(int state, String message);

        void onFps(float fps);
    }

    public static final int SCALE_FIT = 0;
    public static final int SCALE_FILL = 1;

    private static final long[] BACKOFF_MS = {1000, 2000, 4000, 5000};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Object bitmapLock = new Object();

    private String url;
    private String authHeader;
    private Listener listener;
    private boolean wantRunning;      // main thread only
    private Worker worker;            // main thread only
    private volatile int rotation;    // quarter turns 0..3
    private volatile int scaleMode = SCALE_FIT;
    private Bitmap bitmap;            // guarded by bitmapLock
    private volatile byte[] latestJpeg;

    public MjpegView(Context context) {
        super(context);
    }

    public MjpegView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    // ---- public API ----

    public void setSource(String url, String authHeader) {
        boolean restart = worker != null;
        if (restart) stopWorker();
        this.url = url;
        this.authHeader = authHeader;
        if (restart) startWorker();
    }

    public void start() {
        wantRunning = true;
        if (worker == null) startWorker();
    }

    public void stop() {
        wantRunning = false;
        stopWorker();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setFrameRotation(int quarterTurns) {
        rotation = ((quarterTurns % 4) + 4) % 4;
        postInvalidate();
    }

    public void setScaleMode(int mode) {
        scaleMode = mode == SCALE_FILL ? SCALE_FILL : SCALE_FIT;
        postInvalidate();
    }

    public int getScaleMode() {
        return scaleMode;
    }

    /**
     * Where the rotated frame lands in a view of vw x vh: {left, top, right, bottom}.
     * FIT letterboxes inside the view; FILL covers it fully (edges cropped, centred).
     * The frame's aspect is taken after rotation (odd quarter turns swap width/height).
     */
    static float[] destRect(int bw, int bh, int quarterTurns, int vw, int vh, int mode) {
        boolean odd = (quarterTurns & 1) == 1;
        float rw = odd ? bh : bw;
        float rh = odd ? bw : bh;
        float sx = vw / rw;
        float sy = vh / rh;
        float scale = mode == SCALE_FILL ? Math.max(sx, sy) : Math.min(sx, sy);
        float w = rw * scale;
        float h = rh * scale;
        float l = (vw - w) / 2f;
        float t = (vh - h) / 2f;
        return new float[]{l, t, l + w, t + h};
    }

    /** Displayed quarter turns = camera-reported rotation (degrees) plus manual offset. */
    static int combineRotation(int statusDegrees, int manualQuarterTurns) {
        int q = (((statusDegrees / 90) % 4) + 4) % 4;
        return (((q + manualQuarterTurns) % 4) + 4) % 4;
    }

    public int getFrameRotation() {
        return rotation;
    }

    /** Copy of the raw bytes of the last decoded frame, or null. */
    public byte[] getLatestJpeg() {
        byte[] j = latestJpeg;
        return j == null ? null : j.clone();
    }

    // ---- lifecycle ----

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (wantRunning && worker == null) startWorker();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopWorker();
        synchronized (bitmapLock) {
            if (bitmap != null) {
                bitmap.recycle();
                bitmap = null;
            }
        }
        super.onDetachedFromWindow();
    }

    private void startWorker() {
        if (url == null) return;
        Worker w = new Worker(url, authHeader);
        worker = w;
        Thread t = new Thread(w, "MjpegView");
        t.setDaemon(true);
        w.thread = t;
        t.start();
    }

    private void stopWorker() {
        Worker w = worker;
        worker = null;
        if (w != null) w.cancel();
    }

    // ---- drawing ----

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.BLACK);
        synchronized (bitmapLock) {
            Bitmap b = bitmap;
            if (b == null || b.isRecycled()) return;
            int q = rotation;
            float bw = b.getWidth();
            float bh = b.getHeight();
            float rw = (q & 1) == 0 ? bw : bh;
            float rh = (q & 1) == 0 ? bh : bw;
            float vw = getWidth();
            float vh = getHeight();
            if (vw <= 0 || vh <= 0 || rw <= 0 || rh <= 0) return;
            float scale = scaleMode == SCALE_FILL ? Math.max(vw / rw, vh / rh)
                    : Math.min(vw / rw, vh / rh);
            canvas.save();
            canvas.translate(vw / 2f, vh / 2f);
            canvas.rotate(90f * q);
            canvas.scale(scale, scale);
            canvas.translate(-bw / 2f, -bh / 2f);
            canvas.drawBitmap(b, 0f, 0f, paint);
            canvas.restore();
        }
    }

    // ---- worker ----

    private final class Worker implements Runnable {
        final String url;
        final String auth;
        volatile boolean cancelled;
        volatile HttpURLConnection conn;
        Thread thread;
        private final Object sleepLock = new Object();

        Worker(String url, String auth) {
            this.url = url;
            this.auth = auth;
        }

        void cancel() {
            cancelled = true;
            final HttpURLConnection c = conn;
            if (c != null) {
                // disconnect off the caller's thread (may be the UI thread)
                Thread d = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            c.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                });
                d.setDaemon(true);
                d.start();
            }
            synchronized (sleepLock) {
                sleepLock.notifyAll();
            }
        }

        private void postState(final int state, final String msg) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (worker != Worker.this || cancelled) return;
                    Listener l = listener;
                    if (l != null) l.onStateChanged(state, msg);
                }
            });
        }

        private void postFps(final float fps) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (worker != Worker.this || cancelled) return;
                    Listener l = listener;
                    if (l != null) l.onFps(fps);
                }
            });
        }

        @Override
        public void run() {
            int attempt = 0;
            while (!cancelled) {
                postState(STATE_CONNECTING, "Connecting");
                String error = "Camera unreachable";
                boolean connected = false;
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    conn = c;
                    if (cancelled) {
                        c.disconnect();
                        return;
                    }
                    c.setConnectTimeout(5000);
                    c.setReadTimeout(10000);
                    c.setUseCaches(false);
                    if (auth != null) c.setRequestProperty("Authorization", auth);
                    int code = c.getResponseCode();
                    if (cancelled) return;
                    if (code == 401) {
                        postState(STATE_AUTH_FAILED, "Wrong password");
                        return;
                    }
                    if (code != 200) {
                        error = "Camera error (HTTP " + code + ")";
                        throw new IOException("HTTP " + code);
                    }
                    connected = true;
                    InputStream in = c.getInputStream();
                    MjpegStreamReader reader = new MjpegStreamReader(in);
                    boolean live = false;
                    long windowStart = System.currentTimeMillis();
                    int frames = 0;
                    while (!cancelled) {
                        byte[] jpeg = reader.readFrame();
                        if (jpeg == null) break;
                        if (!decodeAndPublish(jpeg)) continue;
                        if (!live) {
                            live = true;
                            attempt = 0;
                            postState(STATE_LIVE, "Live");
                            windowStart = System.currentTimeMillis();
                            frames = 0;
                        }
                        frames++;
                        long now = System.currentTimeMillis();
                        if (now - windowStart >= 1000) {
                            postFps(frames * 1000f / (now - windowStart));
                            windowStart = now;
                            frames = 0;
                        }
                    }
                    error = "Connection lost";
                } catch (IOException e) {
                    String m = e.getMessage();
                    if (!cancelled && m != null && m.contains("401")) {
                        postState(STATE_AUTH_FAILED, "Wrong password");
                        return;
                    }
                    if (connected) error = "Connection lost";
                } catch (RuntimeException e) {
                    if (connected) error = "Connection lost";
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
                postState(STATE_ERROR, error);
                long delay = BACKOFF_MS[Math.min(attempt, BACKOFF_MS.length - 1)];
                attempt++;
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

        /** Decodes on this thread and hands over the newest bitmap. False if the JPEG was bad. */
        private boolean decodeAndPublish(byte[] jpeg) {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
                if (o.outWidth <= 0 || o.outHeight <= 0) return false;
                int vw = getWidth();
                int vh = getHeight();
                if ((rotation & 1) == 1) {
                    int t = vw;
                    vw = vh;
                    vh = t;
                }
                int sample = 1;
                if (vw > 0 && vh > 0) {
                    while (o.outWidth / sample > 2 * vw && o.outHeight / sample > 2 * vh) {
                        sample *= 2;
                    }
                }
                BitmapFactory.Options d = new BitmapFactory.Options();
                d.inSampleSize = sample;
                Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, d);
                if (b == null) return false;
                if (cancelled) return false;
                synchronized (bitmapLock) {
                    if (cancelled) return false;
                    bitmap = b; // old one is left to the GC: it may still be mid-draw
                }
                latestJpeg = jpeg;
                postInvalidate();
                return true;
            } catch (RuntimeException | OutOfMemoryError e) {
                return false;
            }
        }
    }
}
