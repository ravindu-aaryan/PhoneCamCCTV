package com.phonecam.cctv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * Keeps the camera and the web server alive while the screen is off.
 * Uses the classic Camera API on purpose: it works on every old phone.
 */
@SuppressWarnings("deprecation")
public class CameraService extends Service implements Camera.PreviewCallback, MjpegServer.Controls {

    public static final String ACTION_STOP = "com.phonecam.cctv.STOP";
    public static final String PREFS = "cfg";
    public static final String KEY_PORT = "port";
    public static final String KEY_PASSWORD = "password";
    public static final String KEY_FRONT = "front";
    public static final String KEY_HEIGHT = "height";

    public static volatile boolean running;
    public static volatile String lastError;

    private static final String TAG = "PhoneCamCCTV";
    private static final String CHANNEL = "camera";
    private static final int NOTIFICATION_ID = 1;
    private static final long MIN_FRAME_INTERVAL_MS = 66; // about 15 frames per second
    private static final int JPEG_QUALITY = 70;

    private final FrameHub hub = new FrameHub();
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(256 * 1024);

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private MjpegServer server;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    // Only touched on the camera thread.
    private Camera camera;
    private SurfaceTexture texture;
    private int frameWidth;
    private int frameHeight;
    private long lastEncodeMs;
    private boolean torchOn;
    private boolean stopped;

    private boolean useFront;
    private int targetHeight;
    private boolean started;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) return START_NOT_STICKY;
        started = true;
        lastError = null;

        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Exception e) {
            fail("Could not start in the background: " + e.getMessage());
            return START_NOT_STICKY;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int port = prefs.getInt(KEY_PORT, 8080);
        String password = prefs.getString(KEY_PASSWORD, "");
        useFront = prefs.getBoolean(KEY_FRONT, false);
        targetHeight = prefs.getInt(KEY_HEIGHT, 720);

        server = new MjpegServer(port, password, hub, this);
        try {
            server.start();
        } catch (Exception e) {
            fail("Port " + port + " is not available. Choose another port.");
            return START_NOT_STICKY;
        }

        acquireLocks();

        cameraThread = new HandlerThread("camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        cameraHandler.post(this::openCamera);

        running = true;
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (server != null) server.stop();
        if (cameraHandler != null) {
            cameraHandler.post(() -> {
                stopped = true;
                releaseCamera();
            });
            cameraThread.quitSafely();
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }

    private void fail(String message) {
        Log.e(TAG, message);
        lastError = message;
        running = false;
        stopSelf();
    }

    // ---------------------------------------------------------------- camera

    private void openCamera() {
        if (stopped) return;
        try {
            int id = findCameraId(useFront);
            camera = Camera.open(id);
            Camera.Parameters p = camera.getParameters();

            Camera.Size size = chooseSize(p.getSupportedPreviewSizes(), targetHeight);
            p.setPreviewSize(size.width, size.height);
            p.setPreviewFormat(ImageFormat.NV21);
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);

            frameWidth = size.width;
            frameHeight = size.height;

            // The old Camera API needs somewhere to send its preview; an off-screen
            // texture lets it run without anything visible on the display.
            texture = new SurfaceTexture(10);
            camera.setPreviewTexture(texture);

            int bufferSize = frameWidth * frameHeight * 3 / 2;
            camera.addCallbackBuffer(new byte[bufferSize]);
            camera.addCallbackBuffer(new byte[bufferSize]);
            camera.setPreviewCallbackWithBuffer(this);
            camera.setErrorCallback((error, cam) -> {
                Log.w(TAG, "Camera error " + error + ", restarting");
                restartCameraSoon();
            });
            camera.startPreview();
            if (torchOn) applyTorch(true);
            lastError = null;
        } catch (Exception e) {
            Log.e(TAG, "Could not open camera", e);
            lastError = "Camera is busy or unavailable. Retrying…";
            restartCameraSoon();
        }
    }

    private void restartCameraSoon() {
        releaseCamera();
        if (!stopped) cameraHandler.postDelayed(this::openCamera, 3000);
    }

    private void releaseCamera() {
        if (camera != null) {
            try {
                camera.setPreviewCallbackWithBuffer(null);
                camera.stopPreview();
            } catch (Exception ignored) {
            }
            try {
                camera.release();
            } catch (Exception ignored) {
            }
            camera = null;
        }
        if (texture != null) {
            texture.release();
            texture = null;
        }
    }

    private static int findCameraId(boolean front) {
        int wanted = front ? Camera.CameraInfo.CAMERA_FACING_FRONT
                : Camera.CameraInfo.CAMERA_FACING_BACK;
        Camera.CameraInfo info = new Camera.CameraInfo();
        int count = Camera.getNumberOfCameras();
        for (int i = 0; i < count; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == wanted) return i;
        }
        return 0; // fall back to whatever the phone has
    }

    private static Camera.Size chooseSize(List<Camera.Size> sizes, int targetHeight) {
        Camera.Size best = sizes.get(0);
        for (Camera.Size s : sizes) {
            int d = Math.abs(s.height - targetHeight);
            int bestD = Math.abs(best.height - targetHeight);
            if (d < bestD || (d == bestD && s.width > best.width)) best = s;
        }
        return best;
    }

    /** Called on the camera thread for every preview frame. */
    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        if (data == null) return;
        long now = SystemClock.elapsedRealtime();
        // Only spend CPU (and battery) on encoding when someone is watching.
        if (hub.framesWanted() && now - lastEncodeMs >= MIN_FRAME_INTERVAL_MS
                && data.length >= frameWidth * frameHeight * 3 / 2) {
            lastEncodeMs = now;
            try {
                jpegOut.reset();
                YuvImage image = new YuvImage(data, ImageFormat.NV21, frameWidth, frameHeight, null);
                image.compressToJpeg(new Rect(0, 0, frameWidth, frameHeight), JPEG_QUALITY, jpegOut);
                hub.publish(jpegOut.toByteArray());
            } catch (Exception e) {
                Log.w(TAG, "Frame encode failed", e);
            }
        }
        cam.addCallbackBuffer(data);
    }

    // ------------------------------------------------------------ flashlight

    @Override
    public boolean setTorch(final boolean on) {
        if (cameraHandler == null) return false;
        final boolean[] result = new boolean[1];
        final Object done = new Object();
        synchronized (done) {
            cameraHandler.post(() -> {
                boolean ok = applyTorch(on);
                if (ok) torchOn = on;
                synchronized (done) {
                    result[0] = ok;
                    done.notifyAll();
                }
            });
            try {
                done.wait(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return result[0];
    }

    private boolean applyTorch(boolean on) {
        if (camera == null) return false;
        try {
            Camera.Parameters p = camera.getParameters();
            List<String> modes = p.getSupportedFlashModes();
            if (modes == null || !modes.contains(Camera.Parameters.FLASH_MODE_TORCH)) return false;
            p.setFlashMode(on ? Camera.Parameters.FLASH_MODE_TORCH
                    : Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(p);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------- staying awake

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCamCCTV:camera");
            wakeLock.acquire();
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "PhoneCamCCTV:wifi");
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not take wake locks", e);
        }
    }

    private Notification buildNotification() {
        int immutable = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), immutable);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CameraService.class).setAction(ACTION_STOP), immutable);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Camera running",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_stat_cam)
                .setContentTitle("PhoneCam CCTV is on")
                .setContentText("The camera is being shared on your Wi-Fi")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_stat_cam, "Stop", stop).build());
        return b.build();
    }
}
