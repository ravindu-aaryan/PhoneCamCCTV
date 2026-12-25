package com.phonecam.cctv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.view.OrientationEventListener;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.Manifest;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
    public static final String KEY_FPS = "fps";
    public static final String KEY_NAME = "name";
    public static final String KEY_AUDIO = "audio";
    public static final String KEY_ORIENTATION = "orientation";

    public static volatile boolean running;
    public static volatile String lastError;
    public static final String KEY_AUTOSTART = "autostart";
    public static final String KEY_WAS_RUNNING = "was_running";
    static final String KEY_LAST_CRASH_TIME = "last_crash_time";
    static final String KEY_LAST_CRASH = "last_crash";
    static final String KEY_RESTARTS = "restart_times";
    static final String KEY_RESTART_BLOCKED = "restart_blocked";
    /** Set on the start intent when nobody pressed Start (boot, crash restart). */
    static final String EXTRA_AUTO = "auto";

    /** An automatic start runs but Android gives it no picture: opening the app fixes it. */
    static volatile boolean cameraBlocked;
    /** Number of open /audio connections, for the settings screen. */
    public static volatile int audioListeners;

    private static final String TAG = "PhoneCamCCTV";
    private static final String CHANNEL = "camera";
    private static final int NOTIFICATION_ID = 1;
    private static final int JPEG_QUALITY = 70;
    private static final long WATCHDOG_MS = 10_000;
    private static final long NETWORK_DEBOUNCE_MS = 3_000;
    private static final long NO_PICTURE_ALERT_MS = 30_000;

    private final FrameHub hub = new FrameHub();
    private final AudioHub audioHub = new AudioHub();
    private final Object audioLock = new Object();
    private AudioCapture audioCapture;
    private volatile boolean audioOn = true;
    private volatile String servicePassword = "";
    private volatile RemoteAccess remote;
    private long lastRemoteFrameMs;
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(256 * 1024);

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MjpegServer server;
    private DiscoveryResponder discovery;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    // Only touched on the camera thread.
    private Camera camera;
    private SurfaceTexture texture;
    private long lastEncodeMs;
    private boolean stopped;

    // Written on the camera thread, read from HTTP threads (status).
    private volatile int frameWidth;
    private volatile int frameHeight;
    private volatile boolean torchOn;
    private volatile boolean torchSupported;
    private volatile boolean zoomSupported;
    private volatile int maxZoom;
    private volatile int zoom;
    private volatile boolean paused;
    private volatile boolean useFront;
    private volatile int targetHeight = 720;
    private volatile int fps = 15;
    private volatile long minFrameIntervalMs = 66;

    private volatile String orientationMode = Protocol.ORIENTATION_AUTO;
    private volatile int deviceRotation;
    private volatile int sensorOrientation;
    private volatile boolean openFront;
    private OrientationEventListener orientationListener;

    private boolean started;
    private String cameraName = "";
    private boolean hasBack;
    private boolean hasFront;

    // Watchdog, network and heat state (main thread unless volatile).
    private Thread watchdog;
    private int servicePort;
    private boolean automaticStart;
    private boolean noPictureAlerted;
    private long remoteErrorSince = HealthRules.NONE;
    private String networkSignature = "";
    private boolean networkLost;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver connectivityReceiver;
    private String notificationText;
    private long startedAtMs;
    private volatile boolean throttled;
    private volatile long lastFrameMs;
    private volatile long openRequestedMs;
    private volatile boolean reopening;
    private volatile long cameraRestartedMs = HealthRules.NONE;
    private volatile long crashRecoveredMs = HealthRules.NONE;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            prefs.edit().putBoolean(KEY_WAS_RUNNING, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) {
            // Every startForegroundService() wants to see startForeground() again.
            try {
                goForeground();
            } catch (Exception e) {
                Log.w(TAG, "Could not refresh the notification", e);
            }
            return START_STICKY;
        }
        // A null intent is Android restarting us after the process was killed.
        boolean auto = intent == null || intent.getBooleanExtra(EXTRA_AUTO, false);
        if (intent == null) {
            if (!prefs.getBoolean(KEY_WAS_RUNNING, false)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            long blocked = System.currentTimeMillis() - prefs.getLong(KEY_RESTART_BLOCKED, 0);
            if (blocked >= 0 && blocked < RestartLimiter.WINDOW_MS) {
                AutoStart.notifyStopped(this);
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        started = true;
        automaticStart = auto;
        lastError = null;
        cameraBlocked = false;
        startedAtMs = SystemClock.elapsedRealtime();
        long crashAge = System.currentTimeMillis() - prefs.getLong(KEY_LAST_CRASH_TIME, 0);
        if (auto && crashAge >= 0 && crashAge < HealthRules.EVENT_WARNING_MS) {
            crashRecoveredMs = startedAtMs - crashAge;
        }

        if (auto && !AutoStart.hasCameraPermission(this)) {
            // Still honour the foreground contract if possible before giving up.
            try {
                goForeground();
            } catch (Exception e) {
                Log.w(TAG, "Foreground start refused", e);
            }
            AutoStart.notifyStopped(this);
            fail("Camera permission is missing");
            return START_NOT_STICKY;
        }
        try {
            goForeground();
        } catch (Exception e) {
            if (auto) AutoStart.notifyStopped(this);
            fail("Could not start in the background: " + e.getMessage());
            return START_NOT_STICKY;
        }

        int port = prefs.getInt(KEY_PORT, 8080);
        String password = prefs.getString(KEY_PASSWORD, "");
        servicePassword = password == null ? "" : password;
        useFront = prefs.getBoolean(KEY_FRONT, false);
        targetHeight = prefs.getInt(KEY_HEIGHT, 720);
        int savedFps = prefs.getInt(KEY_FPS, 15);
        fps = Protocol.isValidFps(savedFps) ? savedFps : 15;
        minFrameIntervalMs = 1000 / fps;
        audioOn = prefs.getBoolean(KEY_AUDIO, true);
        audioHub.setCallback(this::onAudioWanted);
        audioHub.setListenerObserver(n -> audioListeners = n);
        cameraName = prefs.getString(KEY_NAME, "");
        if (cameraName == null || cameraName.trim().isEmpty()) cameraName = Build.MODEL;
        String om = prefs.getString(KEY_ORIENTATION, Protocol.ORIENTATION_AUTO);
        orientationMode = isValidOrientation(om) ? om : Protocol.ORIENTATION_AUTO;
        detectCameras();
        startOrientation();

        server = new MjpegServer(port, password, hub, audioHub, this);
        try {
            server.start();
        } catch (Exception e) {
            if (auto) AutoStart.notifyStopped(this);
            fail("Port " + port + " is not available. Choose another port.");
            return START_NOT_STICKY;
        }

        servicePort = port;
        SharedPreferences.Editor state = prefs.edit().putBoolean(KEY_WAS_RUNNING, true);
        if (!auto) state.remove(KEY_RESTART_BLOCKED);
        state.apply();
        AutoStart.cancelStopped(this);

        acquireLocks();
        startDiscovery(port, !password.isEmpty());

        cameraThread = new HandlerThread("camera");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        openRequestedMs = SystemClock.elapsedRealtime();
        throttled = HealthRules.throttle(false,
                HealthRules.temperature(readBattery()[2]));
        cameraHandler.post(this::openCamera);

        startRemote(prefs);
        running = true;
        networkSignature = currentNetworkSignature();
        startNetworkWatch();
        startWatchdog();
        updateNotification();
        return START_STICKY;
    }

    private void goForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 30) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            if (hasMicPermission()) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(NOTIFICATION_ID, n, type);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        cameraBlocked = false;
        audioListeners = 0;
        if (watchdog != null) {
            watchdog.interrupt();
            watchdog = null;
        }
        stopNetworkWatch();
        main.removeCallbacksAndMessages(null);
        if (orientationListener != null) {
            orientationListener.disable();
            orientationListener = null;
        }
        RemoteAccess r = remote;
        remote = null;
        if (r != null) r.stop();
        RemoteAccess.resetUi();
        if (server != null) server.stop();
        audioHub.shutdown();
        stopDiscovery();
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
        if (stopped || camera != null) return;
        reopening = false;
        openRequestedMs = SystemClock.elapsedRealtime();
        try {
            int id = findCameraId(useFront);
            camera = Camera.open(id);
            Camera.CameraInfo ci = new Camera.CameraInfo();
            Camera.getCameraInfo(id, ci);
            sensorOrientation = ci.orientation;
            openFront = ci.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            Camera.Parameters p = camera.getParameters();

            Camera.Size size = chooseSize(p.getSupportedPreviewSizes(), effectiveHeight());
            p.setPreviewSize(size.width, size.height);
            p.setPreviewFormat(ImageFormat.NV21);
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);

            List<String> flash = p.getSupportedFlashModes();
            torchSupported = flash != null && flash.contains(Camera.Parameters.FLASH_MODE_TORCH);
            zoomSupported = p.isZoomSupported();
            maxZoom = zoomSupported ? p.getMaxZoom() : 0;
            zoom = 0;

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
            openRequestedMs = SystemClock.elapsedRealtime();
            applyFrameInterval();
            if (torchOn) applyTorch(true);
            lastError = null;
        } catch (Exception e) {
            Log.e(TAG, "Could not open camera", e);
            lastError = "Camera is busy or unavailable. Retrying…";
            restartCameraSoon();
        }
    }

    // ------------------------------------------------------------ orientation

    static boolean isValidOrientation(String v) {
        return Protocol.ORIENTATION_AUTO.equals(v) || "0".equals(v) || "90".equals(v)
                || "180".equals(v) || "270".equals(v);
    }

    /**
     * Rounds a physical rotation reading (degrees) to 0/90/180/270. The result only changes
     * from current when the reading is within 30 degrees of another quadrant centre.
     * ORIENTATION_UNKNOWN (-1) or any negative reading keeps current.
     */
    static int roundWithHysteresis(int current, int reading) {
        if (reading < 0) return current;
        int r = reading % 360;
        int q = ((r + 45) / 90 % 4) * 90;
        if (q == current) return current;
        int d = Math.abs(r - q);
        if (d > 180) d = 360 - d;
        return d <= 30 ? q : current;
    }

    /** Clockwise degrees to rotate a frame for upright display (REMOTE.md section 8). */
    static int computeFrameRotation(String mode, int sensor, boolean front, int device) {
        if (mode != null && !Protocol.ORIENTATION_AUTO.equals(mode)) {
            try {
                return ((Integer.parseInt(mode) % 360) + 360) % 360;
            } catch (NumberFormatException e) {
                // fall through to auto
            }
        }
        return front ? (sensor - device + 360) % 360 : (sensor + device) % 360;
    }

    /** Current clockwise rotation viewers must apply to frames. */
    public int frameRotation() {
        return computeFrameRotation(orientationMode, sensorOrientation, openFront, deviceRotation);
    }

    private void startOrientation() {
        try {
            orientationListener = new OrientationEventListener(this) {
                @Override
                public void onOrientationChanged(int degrees) {
                    deviceRotation = roundWithHysteresis(deviceRotation, degrees);
                }
            };
            if (orientationListener.canDetectOrientation()) {
                orientationListener.enable();
            } else {
                deviceRotation = 0;
            }
        } catch (Exception e) {
            Log.w(TAG, "Orientation sensing unavailable", e);
        }
    }

    private void restartCameraSoon() {
        releaseCamera();
        if (!stopped) {
            reopening = true;
            cameraHandler.postDelayed(this::openCamera, 3000);
        }
    }

    private void releaseCamera() {
        frameWidth = 0;
        frameHeight = 0;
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
        lastFrameMs = now;
        // Only spend CPU (and battery) on encoding when someone is watching.
        if (!paused && hub.framesWanted() && now - lastEncodeMs >= minFrameIntervalMs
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
        feedRemote(data, now);
        cam.addCallbackBuffer(data);
    }

    /** Sends the frame to remote viewers (copied; same fps limit). Never throws. */
    private void feedRemote(byte[] data, long now) {
        RemoteAccess r = remote;
        if (r == null || paused || now - lastRemoteFrameMs < minFrameIntervalMs) return;
        if (!r.wantsFrames()) return;
        int w = frameWidth;
        int h = frameHeight;
        if (w <= 0 || h <= 0 || data.length < w * h * 3 / 2) return;
        lastRemoteFrameMs = now;
        r.pushFrame(data, w, h, frameRotation());
    }

    // ----------------------------------------------------------------- sound

    private boolean hasMicPermission() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean audioAvailable() {
        try {
            return hasMicPermission()
                    && getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public boolean audioReady() {
        return audioOn && audioAvailable();
    }

    /** AudioHub callback: start or stop the microphone thread. Never throws. */
    private void onAudioWanted(boolean wanted) {
        try {
            if (wanted) startAudioCapture();
            else stopAudioCapture();
        } catch (Exception e) {
            Log.w(TAG, "Audio control failed", e);
        }
    }

    private void startAudioCapture() {
        AudioCapture old;
        AudioCapture fresh = new AudioCapture();
        synchronized (audioLock) {
            old = audioCapture;
            audioCapture = fresh;
        }
        if (old != null) old.stopAndWait();
        fresh.start();
    }

    private void stopAudioCapture() {
        AudioCapture old;
        synchronized (audioLock) {
            old = audioCapture;
            audioCapture = null;
        }
        if (old != null) old.stopAndWait();
    }

    /** Reads the microphone on its own thread and publishes 40 ms chunks to the AudioHub. */
    private final class AudioCapture implements Runnable {
        private volatile boolean stop;
        private final Thread thread = new Thread(this, "audio-capture");

        void start() {
            thread.setDaemon(true);
            thread.start();
        }

        void stopAndWait() {
            stop = true;
            if (Thread.currentThread() == thread) return;
            try {
                thread.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void run() {
            AudioRecord rec = null;
            boolean failed = true;
            try {
                if (!audioAvailable()) {
                    Log.w(TAG, "Sound: no microphone permission");
                    return;
                }
                int rate = 0;
                int chunkBytes = 0;
                for (int r : Protocol.AUDIO_FALLBACK_RATES) {
                    int min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    if (min <= 0) continue;
                    int chunk = r * Protocol.AUDIO_CHUNK_MS / 1000 * 2;
                    AudioRecord ar = null;
                    try {
                        ar = new AudioRecord(MediaRecorder.AudioSource.MIC, r,
                                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                                Math.max(min, chunk * 4));
                        if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                            rec = ar;
                            rate = r;
                            chunkBytes = chunk;
                            break;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "AudioRecord " + r + " Hz failed", e);
                    }
                    if (ar != null) ar.release();
                }
                if (rec == null) {
                    Log.w(TAG, "Sound: microphone unavailable");
                    return;
                }
                rec.startRecording();
                if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "Sound: microphone is busy");
                    return;
                }
                audioHub.setSampleRate(rate);
                failed = false;
                byte[] buf = new byte[chunkBytes];
                while (!stop) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n > 0) {
                        audioHub.publish(n == buf.length ? buf.clone() : java.util.Arrays.copyOf(buf, n));
                    } else if (n < 0) {
                        Log.w(TAG, "Sound: read error " + n);
                        failed = true;
                        return;
                    } else {
                        Thread.sleep(10);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Sound capture stopped", e);
                failed = true;
            } finally {
                if (rec != null) {
                    try {
                        rec.stop();
                    } catch (Exception ignored) {
                    }
                    rec.release();
                }
                // If we were not asked to stop, tell the hub so listeners are closed.
                if (failed && !stop) audioHub.captureFailed();
            }
        }
    }

    // ------------------------------------------------------------ controls

    /** Runs a task on the camera thread and waits for it. Returns false on timeout. */
    private boolean runOnCameraThread(Runnable task, long timeoutMs) {
        Handler h = cameraHandler;
        if (h == null) return false;
        final boolean[] finished = new boolean[1];
        final Object done = new Object();
        h.post(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Log.w(TAG, "Camera task failed", e);
            }
            synchronized (done) {
                finished[0] = true;
                done.notifyAll();
            }
        });
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (done) {
            while (!finished[0]) {
                long left = end - SystemClock.elapsedRealtime();
                if (left <= 0) return false;
                try {
                    done.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    public boolean setTorch(final boolean on) {
        final boolean[] result = new boolean[1];
        runOnCameraThread(() -> {
            boolean ok = applyTorch(on);
            if (ok) torchOn = on;
            result[0] = ok;
        }, 2000);
        return result[0];
    }

    @Override
    public String apply(final Map<String, String> params) {
        // A slow reopen is not an error: on timeout the viewer simply re-polls the status.
        runOnCameraThread(() -> applyOnCameraThread(params), 8000);
        return null;
    }

    /** Applies validated parameters in the order given by docs/PROTOCOL.md. */
    private void applyOnCameraThread(Map<String, String> params) {
        SharedPreferences.Editor edit = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        boolean reopen = false;
        boolean save = false;

        String cam = params.get(Protocol.P_CAMERA);
        if (cam != null) {
            boolean front = cam.equals(Protocol.CAMERA_FRONT);
            if (front != useFront && (front ? hasFront : hasBack)) {
                useFront = front;
                edit.putBoolean(KEY_FRONT, front);
                save = true;
                reopen = true;
            }
        }
        String quality = params.get(Protocol.P_QUALITY);
        if (quality != null) {
            int q = Integer.parseInt(quality.trim());
            if (q != targetHeight) {
                targetHeight = q;
                edit.putInt(KEY_HEIGHT, q);
                save = true;
                reopen = true;
            }
        }
        String fpsParam = params.get(Protocol.P_FPS);
        if (fpsParam != null) {
            int f = Integer.parseInt(fpsParam.trim());
            fps = f;
            applyFrameInterval();
            edit.putInt(KEY_FPS, f);
            save = true;
        }
        String audioParam = params.get(Protocol.P_AUDIO);
        if (audioParam != null) {
            boolean on = audioParam.equals("1");
            audioOn = on;
            edit.putBoolean(KEY_AUDIO, on);
            save = true;
        }
        String orient = params.get(Protocol.P_ORIENTATION);
        if (orient != null) {
            orientationMode = orient.trim();
            edit.putString(KEY_ORIENTATION, orientationMode);
            save = true;
        }
        if (save) edit.apply();

        if (audioParam != null && !audioOn) audioHub.forceStop();
        if (audioParam != null) {
            RemoteAccess r = remote;
            if (r != null) r.onAudioChanged();
        }
        if (reopen && !stopped) {
            torchOn = false;
            releaseCamera();
            openCamera();
        }

        String torch = params.get(Protocol.P_TORCH);
        if (torch != null) {
            boolean on = torch.equals("1");
            if (applyTorch(on)) torchOn = on;
        }
        String zoomParam = params.get(Protocol.P_ZOOM);
        if (zoomParam != null) applyZoom(Integer.parseInt(zoomParam.trim()));
        String pause = params.get(Protocol.P_PAUSE);
        if (pause != null) paused = pause.equals("1");
    }

    private void applyZoom(int value) {
        if (camera == null || !zoomSupported) return;
        try {
            int z = Math.max(0, Math.min(value, maxZoom));
            Camera.Parameters p = camera.getParameters();
            p.setZoom(z);
            camera.setParameters(p);
            zoom = z;
        } catch (Exception e) {
            Log.w(TAG, "Zoom failed", e);
        }
    }

    @Override
    public JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            JSONArray cams = new JSONArray();
            if (hasBack) cams.put(Protocol.CAMERA_BACK);
            if (hasFront) cams.put(Protocol.CAMERA_FRONT);
            o.put("protocol", Protocol.VERSION);
            o.put("name", cameraName);
            o.put("paused", paused);
            o.put("camera", useFront ? Protocol.CAMERA_FRONT : Protocol.CAMERA_BACK);
            o.put("cameras", cams);
            o.put("quality", targetHeight);
            o.put("width", frameWidth);
            o.put("height", frameHeight);
            o.put("fps", fps);
            o.put("torch", torchOn);
            o.put("torchSupported", torchSupported);
            o.put("zoom", zoom);
            o.put("maxZoom", maxZoom);
            o.put("zoomSupported", zoomSupported);
            o.put("viewers", hub.viewerCount());
            o.put("rotation", frameRotation());
            o.put("orientation", orientationMode);
            o.put("audio", audioOn);
            o.put("audioAvailable", audioAvailable());
            RemoteAccess r = remote;
            o.put("remote", r == null ? "off" : r.state());
            o.put("remoteViewers", r == null ? 0 : r.viewerCount());
            o.put("listeners", audioHub.listenerCount());
            o.put("sampleRate", audioHub.sampleRate());
            int[] battery = readBattery();
            o.put("battery", battery[0]);
            o.put("charging", battery[1] != 0);
            double temp = HealthRules.temperature(battery[2]);
            o.put("temperature", temp);
            o.put("warnings", new JSONArray(warnings(battery)));
            o.put("throttled", throttled);
            o.put("uptime", (SystemClock.elapsedRealtime() - startedAtMs) / 1000);
            String err = lastError;
            o.put("error", err == null ? JSONObject.NULL : err);
        } catch (JSONException e) {
            Log.w(TAG, "Status JSON failed", e);
        }
        return o;
    }

    @Override
    public JSONObject remoteInfo() {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (RemoteSettings.isReady(prefs)) {
                o.put("enabled", true);
                o.put("db", RemoteSettings.normalizeDb(prefs.getString(RemoteSettings.KEY_DB, "")));
                o.put("token", prefs.getString(RemoteSettings.KEY_TOKEN, ""));
                o.put("name", cameraName);
            } else {
                o.put("enabled", false);
            }
        } catch (JSONException e) {
            Log.w(TAG, "Remote info JSON failed", e);
        }
        return o;
    }

    // ----------------------------------------------------------- outside access

    /** Starts outside access if it is switched on and configured. Never throws. */
    private void startRemote(SharedPreferences prefs) {
        try {
            if (!prefs.getBoolean(RemoteSettings.KEY_ENABLED, false)) return;
            String db = RemoteSettings.normalizeDb(prefs.getString(RemoteSettings.KEY_DB, ""));
            String token = prefs.getString(RemoteSettings.KEY_TOKEN, "");
            if (db == null || !Protocol.isValidToken(token)) {
                RemoteAccess.reportConfigError("database address or pairing is missing");
                return;
            }
            RemoteAccess r = new RemoteAccess(new RemoteHost(), db, token,
                    prefs.getString(RemoteSettings.KEY_TURN_ID, ""),
                    prefs.getString(RemoteSettings.KEY_TURN_TOKEN, ""));
            remote = r;
            r.start();
        } catch (Throwable t) {
            Log.w(TAG, "Outside access could not start", t);
            RemoteAccess.reportConfigError("could not start");
        }
    }

    private final class RemoteHost implements RemoteAccess.Host {
        @Override
        public Context context() {
            return getApplicationContext();
        }

        @Override
        public String cameraName() {
            return cameraName;
        }

        @Override
        public String password() {
            return servicePassword;
        }

        @Override
        public JSONObject status() {
            return CameraService.this.status();
        }

        @Override
        public String apply(Map<String, String> params) {
            return CameraService.this.apply(params);
        }

        @Override
        public byte[] snapshot() {
            long before = hub.currentSeq();
            hub.requestSnapshot();
            try {
                FrameHub.Frame f = hub.await(before, 3000);
                if (f == null) f = hub.latest();
                return f == null ? null : f.jpeg;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        @Override
        public int rotation() {
            return frameRotation();
        }

        @Override
        public boolean soundOn() {
            return audioOn;
        }

        @Override
        public boolean micAllowed() {
            return audioAvailable();
        }
    }

    /** Returns {percent or -1, plugged 0|1, temperature in tenths of a degree or -1}. */
    private int[] readBattery() {
        try {
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return new int[]{-1, 0, -1};
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            int temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            int pct = (level < 0 || scale <= 0) ? -1 : Math.max(0, Math.min(100, level * 100 / scale));
            return new int[]{pct, plugged != 0 ? 1 : 0, temp};
        } catch (Exception e) {
            return new int[]{-1, 0, -1};
        }
    }

    private List<String> warnings(int[] battery) {
        return HealthRules.warnings(battery[0], battery[1] != 0,
                HealthRules.temperature(battery[2]), cameraRestartedMs, crashRecoveredMs,
                SystemClock.elapsedRealtime());
    }

    // --------------------------------------------------------- heat protection

    private int effectiveHeight() {
        return throttled ? Math.min(targetHeight, HealthRules.THROTTLED_HEIGHT) : targetHeight;
    }

    private void applyFrameInterval() {
        int f = throttled ? Math.min(fps, HealthRules.THROTTLED_FPS) : fps;
        minFrameIntervalMs = 1000 / f;
    }

    /** Applies or lifts the temporary cap. The user's settings are not changed. Camera thread. */
    private void onThrottleChanged() {
        applyFrameInterval();
        if (stopped || camera == null) return; // the next openCamera() uses the new size
        int oldZoom = zoom;
        releaseCamera();
        openCamera();
        applyZoom(oldZoom);
    }

    // ---------------------------------------------------------------- watchdog

    private void startWatchdog() {
        watchdog = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(WATCHDOG_MS);
                } catch (InterruptedException e) {
                    return;
                }
                // The checks run on the main thread, like start and stop, so they cannot race.
                main.post(this::watchdogTick);
            }
        }, "watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void watchdogTick() {
        if (!running) return;
        guard("camera", this::checkFrames);
        guard("server", this::checkServer);
        guard("remote", this::checkRemote);
        guard("network", () -> {
            if (!currentNetworkSignature().equals(networkSignature)) onNetworkEvent();
        });
        guard("heat", this::checkHeat);
        guard("notification", this::updateNotification);
    }

    private static void guard(String what, Runnable check) {
        try {
            check.run();
        } catch (Throwable t) {
            Log.w(TAG, "Watchdog " + what + " check failed", t);
        }
    }

    private void checkFrames() {
        long now = SystemClock.elapsedRealtime();
        boolean gotPicture = lastFrameMs != 0;
        if (gotPicture) {
            if (noPictureAlerted) AutoStart.cancelStopped(this);
            noPictureAlerted = false;
            cameraBlocked = false;
        } else if (automaticStart && !noPictureAlerted && now - startedAtMs >= NO_PICTURE_ALERT_MS) {
            // Android 11+ may refuse the camera to a service started in the background.
            noPictureAlerted = true;
            cameraBlocked = true;
            AutoStart.notifyStopped(this);
        }
        if (HealthRules.frameStalled(running, reopening, lastFrameMs, openRequestedMs, now)) {
            Log.w(TAG, "No camera frames, reopening");
            openRequestedMs = now;
            cameraRestartedMs = now;
            cameraHandler.post(() -> {
                if (stopped) return;
                try {
                    releaseCamera();
                    openCamera();
                } catch (Exception e) {
                    Log.w(TAG, "Camera restart failed", e);
                }
            });
        }
    }

    private void checkServer() {
        if (server.isAlive()) return;
        Log.w(TAG, "HTTP server stopped, restarting");
        server.stop();
        MjpegServer fresh = new MjpegServer(servicePort, servicePassword, hub, audioHub, this);
        try {
            fresh.start();
            server = fresh;
        } catch (Exception e) {
            Log.w(TAG, "HTTP server restart failed, will retry", e);
        }
    }

    private void checkRemote() {
        RemoteAccess r = remote;
        String state = r != null ? r.state() : RemoteAccess.uiState;
        long now = SystemClock.elapsedRealtime();
        if (!"error".equals(state)) {
            remoteErrorSince = HealthRules.NONE;
        } else if (remoteErrorSince == HealthRules.NONE) {
            remoteErrorSince = now;
        } else if (HealthRules.remoteNeedsRestart(remoteErrorSince, now)) {
            Log.w(TAG, "Outside access stuck in error, restarting");
            remoteErrorSince = HealthRules.NONE;
            remote = null;
            if (r != null) r.stop(false);
            startRemote(getSharedPreferences(PREFS, MODE_PRIVATE));
        }
    }

    private void checkHeat() {
        boolean now = HealthRules.throttle(throttled,
                HealthRules.temperature(readBattery()[2]));
        if (now == throttled) return;
        throttled = now;
        Log.i(TAG, "Heat protection " + (now ? "on" : "off"));
        cameraHandler.post(() -> {
            try {
                onThrottleChanged();
            } catch (Exception e) {
                Log.w(TAG, "Heat protection change failed", e);
            }
        });
    }

    private void updateNotification() {
        int[] battery = readBattery();
        String text = HealthRules.notificationText(warnings(battery), throttled, battery[0],
                HealthRules.temperature(battery[2]));
        if (text == null ? notificationText == null : text.equals(notificationText)) return;
        notificationText = text;
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
    }

    // ---------------------------------------------------------------- network

    private final Runnable networkSettled = () -> {
        if (!running) return;
        try {
            String now = currentNetworkSignature();
            if (!networkLost && now.equals(networkSignature)) return;
            networkLost = false;
            networkSignature = now;
            Log.i(TAG, "Network changed");
            stopDiscovery();
            startDiscovery(servicePort, !servicePassword.isEmpty());
            RemoteAccess r = remote;
            if (r != null) r.reconnectNow();
        } catch (Throwable t) {
            Log.w(TAG, "Network change handling failed", t);
        }
    };

    /** Debounced by 3 s. Main thread. */
    private void onNetworkEvent() {
        main.removeCallbacks(networkSettled);
        main.postDelayed(networkSettled, NETWORK_DEBOUNCE_MS);
    }

    private void startNetworkWatch() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                ConnectivityManager cm =
                        (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                networkCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        main.post(CameraService.this::onNetworkEvent);
                    }

                    @Override
                    public void onLost(Network network) {
                        main.post(() -> {
                            networkLost = true;
                            onNetworkEvent();
                        });
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                        main.post(CameraService.this::onNetworkEvent);
                    }
                };
                cm.registerDefaultNetworkCallback(networkCallback);
            } else {
                connectivityReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        try {
                            if (intent.getBooleanExtra(
                                    ConnectivityManager.EXTRA_NO_CONNECTIVITY, false)) {
                                networkLost = true;
                            }
                            onNetworkEvent();
                        } catch (Exception e) {
                            Log.w(TAG, "Connectivity broadcast failed", e);
                        }
                    }
                };
                registerReceiver(connectivityReceiver,
                        new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot watch the network", e);
        }
    }

    private void stopNetworkWatch() {
        try {
            if (Build.VERSION.SDK_INT >= 24 && networkCallback != null) {
                ((ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE))
                        .unregisterNetworkCallback(networkCallback);
            }
            if (connectivityReceiver != null) unregisterReceiver(connectivityReceiver);
        } catch (Exception e) {
            Log.w(TAG, "Cannot stop watching the network", e);
        }
        networkCallback = null;
        connectivityReceiver = null;
    }

    /** The IPv4 addresses of all interfaces that are up: changes when the network does. */
    private static String currentNetworkSignature() {
        List<String> found = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) {
                        found.add(ni.getName() + "=" + a.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Cannot list network addresses", e);
        }
        Collections.sort(found);
        return found.toString();
    }

    private void detectCameras() {
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) hasFront = true;
                else if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) hasBack = true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not list cameras", e);
        }
        if (!hasBack && !hasFront) hasBack = true;
    }

    // ------------------------------------------------------------- discovery

    private void startDiscovery(int port, boolean passwordSet) {
        try {
            discovery = new DiscoveryResponder(port, passwordSet, cameraName);
            if (!discovery.start()) {
                Log.w(TAG, "UDP discovery port is busy; continuing without it");
                discovery = null;
            }
        } catch (Exception e) {
            Log.w(TAG, "UDP discovery failed", e);
            discovery = null;
        }
        try {
            nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(cameraName);
            info.setServiceType(Protocol.NSD_SERVICE_TYPE);
            info.setPort(port);
            nsdListener = new NsdManager.RegistrationListener() {
                @Override
                public void onServiceRegistered(NsdServiceInfo i) {
                    Log.i(TAG, "NSD registered as " + i.getServiceName());
                }

                @Override
                public void onRegistrationFailed(NsdServiceInfo i, int code) {
                    Log.w(TAG, "NSD registration failed: " + code);
                }

                @Override
                public void onServiceUnregistered(NsdServiceInfo i) {
                }

                @Override
                public void onUnregistrationFailed(NsdServiceInfo i, int code) {
                }
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Exception e) {
            Log.w(TAG, "NSD registration failed", e);
            nsdListener = null;
        }
    }

    private void stopDiscovery() {
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (nsdManager != null && nsdListener != null) {
            try {
                nsdManager.unregisterService(nsdListener);
            } catch (Exception e) {
                Log.w(TAG, "NSD unregister failed", e);
            }
        }
        nsdListener = null;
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
                .setContentText(notificationText != null ? notificationText
                        : "The camera is being shared on your Wi-Fi")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_stat_cam, "Stop", stop).build());
        return b.build();
    }
}
