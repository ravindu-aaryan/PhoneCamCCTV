package com.phonecam.viewer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.AudioManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.phonecam.protocol.Protocol;

import org.webrtc.RendererCommon;
import org.webrtc.SurfaceViewRenderer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full-screen live view of one camera with controls. */
public class ViewerActivity extends Activity {

    private static final long POLL_MS = 2000;
    private static final int REQ_STORAGE = 77;
    private static final String PREFS = "viewer";
    private static final String KEY_SCALE = "scale_mode"; // absent = automatic
    private static final String KEY_SAVER = "data_saver"; // global, default on
    private static final long REMOTE_BUSY_MS = 6000;
    private static final long SWITCH_TICK_MS = 1000;

    private final Handler main = new Handler(Looper.getMainLooper());

    private CameraInfo cam;
    private MjpegView video;
    private SurfaceViewRenderer remoteVideo;
    private TextView badgeView;
    private Button btnRetry;
    private Button btnSaver;
    private View topBar;
    private View bottomBar;
    private TextView nameView;
    private TextView stateView;
    private TextView infoView;
    private TextView errorView;
    private TextView pausedView;
    private View zoomRow;
    private TextView zoomLabel;
    private SeekBar zoomBar;
    private Button btnSwitch;
    private Button btnLight;
    private Button btnQuality;
    private Button btnFps;
    private Button btnPause;
    private Button btnRotate;
    private Button btnSnapshot;
    private Button btnSound;
    private Button btnFill;
    private Button btnOrient;
    private int manualRot;          // user's Rotate offset, quarter turns

    private ExecutorService exec;
    private JSONObject status;
    private int streamState = MjpegView.STATE_CONNECTING;
    private float fps;
    private boolean viewing;
    private boolean destroyed;
    private boolean busy;            // a control request is in flight
    private boolean pollInFlight;
    private boolean snapshotBusy;
    private boolean zoomTracking;
    private boolean overlaysVisible = true;
    private boolean pendingSnapshot;
    private int session;            // bumped on every stop; stale results are ignored
    private int statusGen;          // bumped when a control result is applied
    private AlertDialog dialog;
    private AlertDialog authDialog;
    private RemoteViewerSession remote; // non-null only in remote mode
    private boolean remoteMode;
    private RemoteViewerSession.Phase remotePhase;
    private String remoteDetail;
    private Boolean remoteRelay;
    private AudioPlayer audio;      // non-null only while we want sound
    private int audioState = AudioPlayer.CONNECTING;
    private final SessionLog sessionLog = new SessionLog();
    private final CameraWarnings warnings = new CameraWarnings();
    private View warningRow;
    private TextView warningText;
    private Button btnDetails;
    private ModeSwitcher switcher = new ModeSwitcher();
    private boolean pollOk;          // the last local status poll succeeded

    private final Runnable switchTick = new Runnable() {
        @Override
        public void run() {
            if (!viewing || destroyed) return;
            main.postDelayed(this, SWITCH_TICK_MS);
            switcher.setCapabilities(cam.hasLan(), cam.hasRemote());
            ModeSwitcher.Action a = switcher.tick(SystemClock.elapsedRealtime());
            if (a == ModeSwitcher.Action.GO_AWAY) {
                switchMode(true);
            } else if (a == ModeSwitcher.Action.PROBE) {
                probeHome();
            }
        }
    };

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (!viewing || destroyed) return;
            if (!pollInFlight && !busy) submitPoll();
            main.postDelayed(this, POLL_MS);
        }
    };

    private final Runnable remoteBusyTimeout = new Runnable() {
        @Override
        public void run() {
            if (remoteMode && busy) {
                busy = false;
                updateControls();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            cam = CameraInfo.fromJson(new JSONObject(getIntent().getStringExtra(CameraInfo.EXTRA)));
        } catch (Exception e) {
            cam = null;
        }
        if (cam == null || (!cam.hasLan() && !cam.hasRemote())) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_viewer);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        video = (MjpegView) findViewById(R.id.viewer_video);
        remoteVideo = (SurfaceViewRenderer) findViewById(R.id.viewer_remote_video);
        badgeView = (TextView) findViewById(R.id.viewer_badge);
        btnRetry = (Button) findViewById(R.id.viewer_retry);
        btnSaver = (Button) findViewById(R.id.viewer_btn_saver);
        topBar = findViewById(R.id.viewer_top);
        bottomBar = findViewById(R.id.viewer_bottom);
        nameView = (TextView) findViewById(R.id.viewer_name);
        stateView = (TextView) findViewById(R.id.viewer_state);
        infoView = (TextView) findViewById(R.id.viewer_info);
        errorView = (TextView) findViewById(R.id.viewer_error);
        pausedView = (TextView) findViewById(R.id.viewer_paused);
        zoomRow = findViewById(R.id.viewer_zoom_row);
        zoomLabel = (TextView) findViewById(R.id.viewer_zoom_label);
        zoomBar = (SeekBar) findViewById(R.id.viewer_zoom);
        btnSwitch = (Button) findViewById(R.id.viewer_btn_switch);
        btnLight = (Button) findViewById(R.id.viewer_btn_light);
        btnQuality = (Button) findViewById(R.id.viewer_btn_quality);
        btnFps = (Button) findViewById(R.id.viewer_btn_fps);
        btnPause = (Button) findViewById(R.id.viewer_btn_pause);
        btnRotate = (Button) findViewById(R.id.viewer_btn_rotate);
        btnSnapshot = (Button) findViewById(R.id.viewer_btn_snapshot);
        btnSound = (Button) findViewById(R.id.viewer_btn_sound);
        btnFill = (Button) findViewById(R.id.viewer_btn_fill);
        btnOrient = (Button) findViewById(R.id.viewer_btn_orient);

        warningRow = findViewById(R.id.viewer_warning_row);
        warningText = (TextView) findViewById(R.id.viewer_warning);
        findViewById(R.id.viewer_warning_close).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                warnings.dismiss();
                warningRow.setVisibility(View.GONE);
            }
        });
        btnDetails = (Button) findViewById(R.id.viewer_details);
        btnDetails.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDetails();
            }
        });

        nameView.setText(cam.name);
        manualRot = ((prefs().getInt(rotationKey(), 0) % 4) + 4) % 4;
        applyRotation();
        applyScale();
        video.setListener(new MjpegView.Listener() {
            @Override
            public void onStateChanged(int state, String message) {
                if (!viewing || destroyed) return;
                streamState = state;
                reportLocalHealth();
                if (state == MjpegView.STATE_AUTH_FAILED) {
                    handleAuth();
                    return;
                }
                if (state != MjpegView.STATE_LIVE) fps = 0;
                updateStateText();
            }

            @Override
            public void onFps(float f) {
                if (!viewing || destroyed) return;
                fps = f;
                updateInfo();
            }
        });
        View.OnClickListener toggleOverlays = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                overlaysVisible = !overlaysVisible;
                int vis = overlaysVisible ? View.VISIBLE : View.GONE;
                topBar.setVisibility(vis);
                bottomBar.setVisibility(vis);
            }
        };
        video.setOnClickListener(toggleOverlays);
        remoteVideo.setOnClickListener(toggleOverlays);
        btnRetry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (remote != null) {
                    remoteDetail = null;
                    remote.retry();
                } else {
                    stopViewing();
                    startViewing();
                }
            }
        });
        btnSaver.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = !saverOn();
                prefs().edit().putBoolean(KEY_SAVER, on).apply();
                if (remote != null) remote.setDataSaver(on);
                updateControls();
            }
        });

        btnSwitch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null) return;
                boolean back = !Protocol.CAMERA_FRONT.equals(status.optString("camera"));
                sendControl(Protocol.P_CAMERA, back ? Protocol.CAMERA_FRONT : Protocol.CAMERA_BACK);
            }
        });
        btnLight.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null) return;
                sendControl(Protocol.P_TORCH, status.optBoolean("torch") ? "0" : "1");
            }
        });
        btnQuality.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showChoice("Quality", Protocol.P_QUALITY, Protocol.QUALITIES, "p",
                        status == null ? 0 : status.optInt("quality"));
            }
        });
        btnFps.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showChoice("Frames per second", Protocol.P_FPS, Protocol.FPS_VALUES, " fps",
                        status == null ? 0 : status.optInt("fps"));
            }
        });
        btnPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null) return;
                sendControl(Protocol.P_PAUSE, status.optBoolean("paused") ? "0" : "1");
            }
        });
        btnRotate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                manualRot = (manualRot + 1) % 4;
                prefs().edit().putInt(rotationKey(), manualRot).apply();
                applyRotation();
            }
        });
        btnFill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs().edit().putInt(KEY_SCALE, fillActive() ? MjpegView.SCALE_FIT
                        : MjpegView.SCALE_FILL).apply();
                applyScale();
            }
        });
        btnOrient.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showOrientation();
            }
        });
        btnSound.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onSoundClicked();
            }
        });
        btnSnapshot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onSnapshotClicked();
            }
        });
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                zoomLabel.setText("Zoom " + progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                zoomTracking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                zoomTracking = false;
                sendControl(Protocol.P_ZOOM, String.valueOf(seekBar.getProgress()));
            }
        });

        updateStateText();
        updateInfo();
        updateControls();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyScale();
    }

    private boolean isPortrait() {
        return getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_PORTRAIT;
    }

    /** Explicit pref wins; otherwise Fill in portrait, Fit in landscape. */
    private boolean fillActive() {
        int pref = prefs().getInt(KEY_SCALE, -1);
        if (pref == MjpegView.SCALE_FILL) return true;
        if (pref == MjpegView.SCALE_FIT) return false;
        return isPortrait();
    }

    private void applyScale() {
        boolean fill = fillActive();
        video.setScaleMode(fill ? MjpegView.SCALE_FILL : MjpegView.SCALE_FIT);
        remoteVideo.setScalingType(fill ? RendererCommon.ScalingType.SCALE_ASPECT_FILL
                : RendererCommon.ScalingType.SCALE_ASPECT_FIT);
        if (btnFill != null) btnFill.setText(fill ? "⊡\nFit" : "⤢\nFill");
    }

    /** Quarter turns from the camera's reported rotation (0 if absent) plus manual offset. */
    private int displayedRotation() {
        return MjpegView.combineRotation(status == null ? 0 : status.optInt("rotation", 0),
                manualRot);
    }

    private void applyRotation() {
        video.setFrameRotation(displayedRotation());
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (cam != null) startViewing();
    }

    @Override
    protected void onStop() {
        stopViewing();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopViewing();
        dismissDialogs();
        super.onDestroy();
    }

    // ---- start / stop ----

    private void startViewing() {
        if (viewing || destroyed || authDialog != null) return;
        switcher = new ModeSwitcher();
        beginViewing();
        if (cam.hasLan()) {
            probeLocal();
        } else {
            startRemote();
        }
    }

    /** Fresh state for a mode that is about to start. */
    private void beginViewing() {
        viewing = true;
        pollInFlight = false;
        busy = false;
        remoteMode = false;
        remotePhase = null;
        remoteDetail = null;
        remoteRelay = null;
        exec = Executors.newSingleThreadExecutor();
        streamState = MjpegView.STATE_CONNECTING;
        showViews(false);
        updateStateText();
        updateBadge();
        updateControls();
        main.removeCallbacks(switchTick);
        main.postDelayed(switchTick, SWITCH_TICK_MS);
    }

    // ---- automatic Home / Away switching ----

    /** Tears the current mode down completely, then starts the other one. */
    private void switchMode(final boolean toAway) {
        sessionLog.log(toAway ? "Home stream failed: switching to internet"
                : "Camera reachable on the home network: switching to Home Wi-Fi");
        final RemoteViewerSession old = remote;
        remote = null;
        stopViewing();
        status = null;
        fps = 0;
        snapshotBusy = false;
        errorView.setVisibility(View.GONE);
        pausedView.setVisibility(View.GONE);
        zoomRow.setVisibility(View.GONE);
        warningRow.setVisibility(View.GONE);
        beginViewing();
        remoteMode = toAway;
        updateStateText();
        updateBadge();
        updateInfo();
        updateControls();
        toast(toAway ? "Switched to internet" : "Switched to Home Wi-Fi");
        final int s = session;
        Runnable next = new Runnable() {
            @Override
            public void run() {
                if (!alive(s)) return;
                if (toAway) {
                    startRemote();
                } else {
                    startLocal(null);
                }
            }
        };
        if (old != null) {
            old.stop(next);
        } else {
            next.run();
        }
    }

    /** Tells the switcher whether Home mode works; a paused but reachable camera is fine. */
    private void reportLocalHealth() {
        boolean paused = pollOk && status != null && status.optBoolean("paused");
        switcher.localStream(streamState == MjpegView.STATE_LIVE || paused,
                SystemClock.elapsedRealtime());
    }

    /** Away mode: is the camera back on this network? */
    private void probeHome() {
        final ExecutorService ex = exec;
        if (ex == null || ex.isShutdown()) return;
        final int s = session;
        final Context app = getApplicationContext();
        final CameraInfo probe = cam.copy();
        try {
            ex.submit(new Runnable() {
                @Override
                public void run() {
                    boolean ok = false;
                    boolean changed = false;
                    try {
                        ApiClient.status(probe, 2000);
                        ok = true;
                        changed = ApiClient.refreshRemote(probe);
                        if (changed) CameraStore.save(app, probe);
                    } catch (ApiClient.ApiException e) {
                        // not at home
                    } catch (RuntimeException e) {
                        // not at home
                    }
                    final boolean fok = ok;
                    final boolean fchanged = changed;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!alive(s)) return;
                            if (fchanged) {
                                cam.remoteDb = probe.remoteDb;
                                cam.remoteToken = probe.remoteToken;
                            }
                            if (switcher.probeResult(fok, SystemClock.elapsedRealtime())
                                    == ModeSwitcher.Action.GO_HOME) {
                                switchMode(false);
                            }
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            // executor was shut down
        }
    }

    /** Shows the MJPEG view (local) or the WebRTC renderer (remote), never both. */
    private void showViews(boolean remoteVisible) {
        video.setVisibility(remoteVisible ? View.GONE : View.VISIBLE);
        remoteVideo.setVisibility(remoteVisible ? View.VISIBLE : View.GONE);
        btnRetry.setVisibility(View.GONE);
    }

    /** REMOTE.md section 9: local first (2 s), then remote if paired, else the can't-reach text. */
    private void probeLocal() {
        final ExecutorService ex = exec;
        final int s = session;
        final Context app = getApplicationContext();
        final CameraInfo probe = cam.copy();
        try {
            ex.submit(new Runnable() {
                @Override
                public void run() {
                    JSONObject st = null;
                    ApiClient.ApiException err = null;
                    boolean changed = false;
                    try {
                        st = ApiClient.status(probe, 2000);
                    } catch (ApiClient.ApiException e) {
                        err = e;
                    } catch (RuntimeException e) {
                        err = new ApiClient.ApiException(0, String.valueOf(e.getMessage()));
                    }
                    if (st != null) {
                        changed = ApiClient.refreshRemote(probe);
                        if (changed) CameraStore.save(app, probe);
                    }
                    final JSONObject fst = st;
                    final ApiClient.ApiException ferr = err;
                    final boolean fchanged = changed;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!alive(s)) return;
                            if (fchanged) {
                                cam.remoteDb = probe.remoteDb;
                                cam.remoteToken = probe.remoteToken;
                            }
                            if (ferr == null) {
                                startLocal(fst);
                            } else if (ferr.isAuthError()) {
                                handleAuth();
                            } else if (cam.hasRemote()) {
                                startRemote();
                            } else {
                                startLocal(null);
                                errorView.setText(CANT_REACH);
                                errorView.setVisibility(View.VISIBLE);
                            }
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            // executor was shut down
        }
    }

    static final String CANT_REACH =
            "Can't reach the camera. Connect once at home, or add a pairing code.";

    private void startLocal(JSONObject firstStatus) {
        remoteMode = false;
        showViews(false);
        updateBadge();
        btnDetails.setVisibility(sessionLog.isEmpty() ? View.GONE : View.VISIBLE);
        long now = SystemClock.elapsedRealtime();
        if (!switcher.isStarted()) switcher.start(false, now);
        pollOk = firstStatus != null;
        streamState = MjpegView.STATE_CONNECTING;
        switcher.localStream(false, now);
        video.setSource(cam.baseUrl() + Protocol.PATH_VIDEO, cam.authHeader());
        video.start();
        if (firstStatus != null) applyStatus(firstStatus);
        main.removeCallbacks(pollTick);
        main.post(pollTick);
        updateStateText();
        updateControls();
        updateAudio();
    }

    private void startRemote() {
        remoteMode = true;
        remotePhase = RemoteViewerSession.Phase.CHECKING;
        showViews(true);
        btnDetails.setVisibility(View.VISIBLE);
        if (!switcher.isStarted()) switcher.start(true, SystemClock.elapsedRealtime());
        stopAudio();
        applyScale();
        final RemoteViewerSession me = new RemoteViewerSession(this, main, cam, remoteVideo,
                saverOn(), soundMuted(), sessionLog, new RemoteViewerSession.Listener() {
            @Override
            public void onPhase(RemoteViewerSession.Phase phase, String detail) {
                if (remote == null || !viewing || destroyed) return;
                remotePhase = phase;
                remoteDetail = detail;
                if (phase != RemoteViewerSession.Phase.CONNECTED) remoteRelay = null;
                btnRetry.setVisibility(phase == RemoteViewerSession.Phase.TIMEOUT
                        || phase == RemoteViewerSession.Phase.DENIED
                        || phase == RemoteViewerSession.Phase.ERROR ? View.VISIBLE : View.GONE);
                updateStateText();
                updateBadge();
            }

            @Override
            public void onAuthFailed() {
                if (remote == null || !viewing || destroyed) return;
                handleAuth();
            }

            @Override
            public void onStatus(JSONObject st) {
                if (remote == null || !viewing || destroyed) return;
                main.removeCallbacks(remoteBusyTimeout);
                busy = false;
                statusGen++;
                applyStatus(st);
            }

            @Override
            public void onRoute(Boolean relay) {
                if (remote == null || !viewing || destroyed) return;
                remoteRelay = relay;
                updateBadge();
            }

            @Override
            public void onFirstFrame() {
            }

            @Override
            public void onSnapshot(byte[] jpeg, int rotationDegrees) {
                if (destroyed) return;
                // Remote video is rotated by WebRTC and the manual Rotate button is hidden in
                // remote mode, so only the camera's rotation applies (matches what is on screen).
                int turns = RemoteChannel.quarterTurns(rotationDegrees) % 4;
                saveSnapshotAsync(jpeg, turns);
            }

            @Override
            public void onRequestError(String message, boolean snapshot) {
                if (remote == null || !viewing || destroyed) return;
                if (snapshot) {
                    snapshotBusy = false;
                } else {
                    main.removeCallbacks(remoteBusyTimeout);
                    busy = false;
                }
                updateControls();
                toast((snapshot ? "Snapshot failed: " : "Failed: ") + message);
            }
        });
        remote = me;
        updateStateText();
        updateBadge();
        updateControls();
        me.start();
    }

    private boolean saverOn() {
        return prefs().getBoolean(KEY_SAVER, true);
    }

    private void stopViewing() {
        viewing = false;
        session++;
        main.removeCallbacks(pollTick);
        main.removeCallbacks(remoteBusyTimeout);
        main.removeCallbacks(switchTick);
        stopAudio();
        if (video != null) video.stop();
        RemoteViewerSession r = remote;
        remote = null;
        if (r != null) r.stop();
        remoteMode = false;
        if (exec != null) {
            exec.shutdownNow();
            exec = null;
        }
        busy = false;
        pollInFlight = false;
        zoomTracking = false;
    }

    private boolean alive(int s) {
        return viewing && !destroyed && !isFinishing() && s == session;
    }

    // ---- polling and control ----

    private void submitPoll() {
        final ExecutorService ex = exec;
        if (ex == null || ex.isShutdown()) return;
        pollInFlight = true;
        final int s = session;
        final int gen = statusGen;
        try {
            ex.submit(new Runnable() {
                @Override
                public void run() {
                    JSONObject st = null;
                    ApiClient.ApiException err = null;
                    try {
                        st = ApiClient.status(cam);
                    } catch (ApiClient.ApiException e) {
                        err = e;
                    } catch (RuntimeException e) {
                        err = new ApiClient.ApiException(0, String.valueOf(e.getMessage()));
                    }
                    final JSONObject fst = st;
                    final ApiClient.ApiException ferr = err;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!alive(s)) return;
                            pollInFlight = false;
                            pollOk = ferr == null;
                            if (ferr != null) {
                                if (ferr.isAuthError()) handleAuth();
                            } else if (gen == statusGen && !busy) {
                                applyStatus(fst);
                            }
                            if (viewing) reportLocalHealth();
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            pollInFlight = false; // executor was shut down
        }
    }

    private void sendControl(String key, String value) {
        final ExecutorService ex = exec;
        if (busy || ex == null || ex.isShutdown() || !viewing) return;
        if (remoteMode) {
            if (remote == null) return;
            busy = true;
            updateControls();
            main.removeCallbacks(remoteBusyTimeout);
            main.postDelayed(remoteBusyTimeout, REMOTE_BUSY_MS);
            remote.sendControl(key, value);
            return;
        }
        busy = true;
        updateControls();
        final int s = session;
        final Map<String, String> params = new HashMap<String, String>();
        params.put(key, value);
        try {
            ex.submit(new Runnable() {
                @Override
                public void run() {
                    JSONObject st = null;
                    ApiClient.ApiException err = null;
                    try {
                        st = ApiClient.control(cam, params);
                    } catch (ApiClient.ApiException e) {
                        err = e;
                    } catch (RuntimeException e) {
                        err = new ApiClient.ApiException(0, String.valueOf(e.getMessage()));
                    }
                    final JSONObject fst = st;
                    final ApiClient.ApiException ferr = err;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!alive(s)) return;
                            busy = false;
                            statusGen++;
                            if (ferr == null) {
                                applyStatus(fst);
                            } else if (ferr.isAuthError()) {
                                handleAuth();
                            } else {
                                toast("Failed: " + ferr.getMessage());
                                updateControls();
                            }
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            busy = false;
            updateControls();
        }
    }

    // ---- UI updates ----

    private void applyStatus(JSONObject st) {
        status = st;
        applyRotation();
        String n = st.optString("name", "");
        if (n.length() > 0) nameView.setText(n);
        if (st.isNull("error")) {
            errorView.setVisibility(View.GONE);
        } else {
            errorView.setText(st.optString("error", ""));
            errorView.setVisibility(View.VISIBLE);
        }
        pausedView.setVisibility(st.optBoolean("paused") ? View.VISIBLE : View.GONE);

        int max = st.optInt("maxZoom", 0);
        boolean zoom = st.optBoolean("zoomSupported") && max > 0;
        zoomRow.setVisibility(zoom ? View.VISIBLE : View.GONE);
        if (zoom && !zoomTracking) {
            zoomBar.setMax(max);
            zoomBar.setProgress(Math.max(0, Math.min(max, st.optInt("zoom"))));
        }
        updateWarnings(st);
        updateInfo();
        updateControls();
        updateAudio();
    }

    private void updateWarnings(JSONObject st) {
        JSONArray a = st.optJSONArray("warnings");
        List<String> codes = null;
        if (a != null) {
            codes = new ArrayList<String>();
            for (int i = 0; i < a.length(); i++) codes.add(a.optString(i));
        }
        String text = warnings.update(codes, st.optInt("battery", -1),
                st.optDouble("temperature", -1));
        warningRow.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text != null) warningText.setText(text);
    }

    private void showDetails() {
        if (destroyed || isFinishing()) return;
        final String text = sessionLog.text();
        if (dialog != null) dialog.dismiss();
        dialog = new AlertDialog.Builder(this)
                .setTitle("Session log")
                .setMessage(text.length() == 0 ? "Nothing logged yet." : text)
                .setNegativeButton("Close", null)
                .setPositiveButton("Copy", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        ClipboardManager cm =
                                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm == null) return;
                        cm.setPrimaryClip(ClipData.newPlainText("PhoneCam session log",
                                sessionLog.text()));
                        toast("Copied");
                    }
                })
                .create();
        dialog.show();
    }

    private void updateStateText() {
        String t;
        int color = 0xFFFFFFFF;
        if (remoteMode) {
            RemoteViewerSession.Phase p = remotePhase == null
                    ? RemoteViewerSession.Phase.CHECKING : remotePhase;
            switch (p) {
                case CONNECTED:
                    t = "Live";
                    color = 0xFF69F0AE;
                    break;
                case RECONNECTING:
                    t = "Connection lost – reconnecting…";
                    color = 0xFFFFAB40;
                    break;
                case OFFLINE:
                    t = Diagnostics.offline(parseLong(remoteDetail), System.currentTimeMillis());
                    color = 0xFFFFAB40;
                    break;
                case NETWORK:
                    t = "No connection to the internet service – retrying";
                    color = 0xFFFFAB40;
                    break;
                case TIMEOUT:
                    t = Diagnostics.timeout(remoteDetail);
                    color = 0xFFFF5252;
                    break;
                case DENIED:
                    t = Diagnostics.DENIED;
                    color = 0xFFFF5252;
                    break;
                case ERROR:
                    t = Diagnostics.error(remoteDetail);
                    color = 0xFFFF5252;
                    break;
                case CHECKING:
                    t = "Checking camera…";
                    break;
                default:
                    t = "Connecting…";
                    break;
            }
            stateView.setText(t);
            stateView.setTextColor(color);
            return;
        }
        if (streamState == MjpegView.STATE_LIVE) {
            t = "Live";
            color = 0xFF69F0AE;
        } else if (streamState == MjpegView.STATE_ERROR) {
            t = "Camera unreachable – retrying";
            color = 0xFFFFAB40;
        } else {
            t = "Connecting…";
        }
        stateView.setText(t);
        stateView.setTextColor(color);
    }

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Top-right badge: Home / Away · Direct / Away · Relay / Camera offline. */
    static String badgeText(boolean remoteMode, RemoteViewerSession.Phase phase, Boolean relay) {
        if (!remoteMode) return "Home";
        if (phase == RemoteViewerSession.Phase.OFFLINE) return "Camera offline";
        if (phase == RemoteViewerSession.Phase.CONNECTED && relay != null) {
            return relay ? "Away · Relay" : "Away · Direct";
        }
        return "Away";
    }

    private void updateBadge() {
        if (badgeView == null) return;
        badgeView.setText(badgeText(remoteMode, remotePhase, remoteRelay));
    }

    private void updateInfo() {
        infoView.setText(formatInfo(!remoteMode && streamState == MjpegView.STATE_LIVE ? fps : 0,
                status));
    }

    private void updateControls() {
        boolean has = status != null;
        boolean on = has && !busy && viewing;
        JSONArray cams = has ? status.optJSONArray("cameras") : null;
        boolean multi = cams != null && cams.length() > 1;
        btnSwitch.setVisibility(multi ? View.VISIBLE : View.GONE);
        btnLight.setVisibility(has && !status.optBoolean("torchSupported") ? View.GONE
                : View.VISIBLE);
        btnSwitch.setEnabled(on);
        btnLight.setEnabled(on);
        btnQuality.setEnabled(on);
        btnFps.setEnabled(on);
        btnPause.setEnabled(on);
        zoomBar.setEnabled(on);
        btnRotate.setEnabled(true);
        btnRotate.setVisibility(remoteMode ? View.GONE : View.VISIBLE);
        btnSaver.setVisibility(remoteMode ? View.VISIBLE : View.GONE);
        btnSaver.setText(saverOn() ? "📶\nSaver" : "📶\nHD");
        btnOrient.setVisibility(has && status.has("orientation") ? View.VISIBLE : View.GONE);
        btnOrient.setEnabled(on);
        btnSnapshot.setEnabled(!snapshotBusy);
        updateSoundButton();
        if (has) {
            btnLight.setText(status.optBoolean("torch") ? "💡\nLight on"
                    : "💡\nLight off");
            btnPause.setText(status.optBoolean("paused") ? "▶\nResume" : "⏸\nPause");
            btnQuality.setText("🎞\n" + status.optInt("quality") + "p");
            btnFps.setText("⏱\n" + status.optInt("fps") + " fps");
        }
    }

    /** One-line summary shown under the connection state. */
    static String formatInfo(float fps, JSONObject st) {
        StringBuilder sb = new StringBuilder();
        if (fps > 0) sb.append(String.format(Locale.US, "%.0f fps", fps));
        if (st != null) {
            String b = formatBattery(st.optInt("battery", -1), st.optBoolean("charging"));
            if (b != null) append(sb, b);
            int v = st.optInt("viewers", -1);
            if (v >= 0) append(sb, "👁 " + v);
            int w = st.optInt("width");
            int h = st.optInt("height");
            if (w > 0 && h > 0) append(sb, w + "×" + h);
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String s) {
        if (sb.length() > 0) sb.append("   ");
        sb.append(s);
    }

    /** "🔋 84% ⚡" or null when the level is unknown. */
    static String formatBattery(int level, boolean charging) {
        if (level < 0) return null;
        return "🔋 " + level + "%" + (charging ? " ⚡" : "");
    }

    private void toast(String m) {
        if (destroyed || isFinishing()) return;
        Toast.makeText(this, m, Toast.LENGTH_LONG).show();
    }

    // ---- dialogs ----

    private void dismissDialogs() {
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (RuntimeException e) {
                // window already gone
            }
            dialog = null;
        }
        if (authDialog != null) {
            try {
                authDialog.dismiss();
            } catch (RuntimeException e) {
                // window already gone
            }
            authDialog = null;
        }
    }

    private void showChoice(String title, final String param, final int[] values, String suffix,
                            int current) {
        if (busy || destroyed || isFinishing()) return;
        CharSequence[] labels = new CharSequence[values.length];
        int checked = -1;
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] + suffix;
            if (values[i] == current) checked = i;
        }
        if (dialog != null) dialog.dismiss();
        dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        sendControl(param, String.valueOf(values[which]));
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        dialog.show();
    }

    private static final String[] ORIENT_VALUES = {"auto", "0", "90", "180", "270"};
    private static final CharSequence[] ORIENT_LABELS = {"Auto", "Upright", "90°", "180°", "270°"};

    private void showOrientation() {
        if (busy || destroyed || isFinishing() || status == null) return;
        String cur = status.optString("orientation", "auto");
        int checked = 0;
        for (int i = 0; i < ORIENT_VALUES.length; i++) {
            if (ORIENT_VALUES[i].equals(cur)) checked = i;
        }
        if (dialog != null) dialog.dismiss();
        dialog = new AlertDialog.Builder(this)
                .setTitle("Camera picture orientation")
                .setSingleChoiceItems(ORIENT_LABELS, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        sendControl(Protocol.P_ORIENTATION, ORIENT_VALUES[which]);
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        dialog.show();
    }

    private void handleAuth() {
        if (authDialog != null || destroyed || isFinishing()) return;
        boolean wrong = cam.password != null;
        stopViewing();
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSingleLine(true);
        input.setHint("Password");
        authDialog = new AlertDialog.Builder(this)
                .setTitle(cam.name)
                .setMessage(wrong ? "Wrong password. Enter the camera password."
                        : "This camera is password protected.")
                .setView(input)
                .setCancelable(false)
                .setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        authDialog = null;
                        finish();
                    }
                })
                .setPositiveButton("OK", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String p = input.getText().toString();
                        cam.password = p.length() == 0 ? null : p;
                        cam.authRequired = true;
                        CameraStore.save(ViewerActivity.this, cam);
                        authDialog = null;
                        startViewing();
                    }
                })
                .create();
        authDialog.show();
    }

    // ---- sound ----

    private boolean soundSupported() {
        return status != null && status.has("audio") && status.has("audioAvailable");
    }

    private boolean soundOnAtCamera() {
        return soundSupported() && status.optBoolean("audio");
    }

    private boolean soundMicAvailable() {
        return soundSupported() && status.optBoolean("audioAvailable");
    }

    private boolean soundMuted() {
        return prefs().getBoolean(muteKey(), false);
    }

    private String muteKey() {
        return "audio_muted_" + cam.key();
    }

    /** Starts or stops the player so it matches state: started, not muted, camera has sound. */
    private void updateAudio() {
        if (remoteMode) {
            // WebRTC plays the sound itself; the button only mutes/unmutes its track
            stopAudio();
            if (remote != null) remote.setMuted(soundMuted());
            updateSoundButton();
            return;
        }
        boolean want = viewing && !destroyed && soundOnAtCamera() && soundMicAvailable()
                && !soundMuted();
        if (want && audio == null) {
            audioState = AudioPlayer.CONNECTING;
            final AudioPlayer p = new AudioPlayer(cam.baseUrl() + Protocol.PATH_AUDIO,
                    cam.authHeader());
            p.setListener(new AudioPlayer.Listener() {
                @Override
                public void onAudioState(int state, String message) {
                    if (audio != p || !viewing || destroyed) return;
                    audioState = state;
                    if (state == AudioPlayer.AUTH_FAILED) {
                        handleAuth();
                        return;
                    }
                    updateSoundButton();
                }
            });
            audio = p;
            p.start();
        } else if (!want && audio != null) {
            stopAudio();
        }
        updateSoundButton();
    }

    private void stopAudio() {
        AudioPlayer p = audio;
        audio = null;
        if (p != null) {
            p.setListener(null);
            p.stop();
        }
    }

    private void updateSoundButton() {
        if (btnSound == null) return;
        if (!soundSupported()) {
            btnSound.setVisibility(View.GONE);
            return;
        }
        btnSound.setVisibility(View.VISIBLE);
        btnSound.setEnabled(!busy);
        String t;
        if (!soundMicAvailable()) {
            t = "🎤✕\nNo mic";
        } else if (!soundOnAtCamera()) {
            t = "🔇\nSound off";
        } else if (soundMuted()) {
            t = "🔇\nMuted";
        } else if (audioState == AudioPlayer.UNAVAILABLE) {
            t = "🔇\nUnavailable";
        } else {
            t = "🔊\nSound";
        }
        btnSound.setText(t);
    }

    private void onSoundClicked() {
        if (!soundSupported() || destroyed || isFinishing()) return;
        if (!soundMicAvailable()) {
            toast("Allow microphone access in the PhoneCam Camera app on the other phone.");
            return;
        }
        if (!soundOnAtCamera()) {
            if (busy) return;
            if (dialog != null) dialog.dismiss();
            dialog = new AlertDialog.Builder(this)
                    .setMessage("Turn on sound on the camera phone?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Turn on", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            prefs().edit().putBoolean(muteKey(), false).apply();
                            sendControl(Protocol.P_AUDIO, "1");
                        }
                    })
                    .create();
            dialog.show();
            return;
        }
        prefs().edit().putBoolean(muteKey(), !soundMuted()).apply();
        updateAudio();
    }

    // ---- rotation prefs ----

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private String rotationKey() {
        return "rotation_" + cam.key();
    }

    // ---- snapshot ----

    private void onSnapshotClicked() {
        if (snapshotBusy) return;
        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingSnapshot = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_STORAGE);
            return;
        }
        takeSnapshot();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) return;
        boolean wanted = pendingSnapshot;
        pendingSnapshot = false;
        if (destroyed || !wanted) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            takeSnapshot();
        } else {
            toast("Storage permission is needed to save snapshots");
        }
    }

    /** Saves a snapshot received over WebRTC (rotated upright) on a background thread. */
    private void saveSnapshotAsync(final byte[] jpeg, final int turns) {
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String err = saveJpeg(app, rotateJpeg(jpeg, turns),
                        snapshotFileName(new Date()));
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        snapshotBusy = false;
                        if (destroyed || isFinishing()) return;
                        updateControls();
                        if (err == null) {
                            toast("Saved to Pictures/PhoneCam");
                        } else {
                            toast("Could not save snapshot: " + err);
                        }
                    }
                });
            }
        }, "phonecam-snapshot-save").start();
    }

    private void takeSnapshot() {
        if (snapshotBusy) return;
        snapshotBusy = true;
        updateControls();
        if (remoteMode) {
            if (remote != null) {
                remote.requestSnapshot(); // result arrives in the session listener
            } else {
                snapshotBusy = false;
                updateControls();
            }
            return;
        }
        final Context app = getApplicationContext();
        final byte[] fallback = video.getLatestJpeg();
        final int turns = displayedRotation();
        new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] jpeg = null;
                boolean auth = false;
                try {
                    jpeg = ApiClient.snapshot(cam);
                } catch (ApiClient.ApiException e) {
                    auth = e.isAuthError();
                } catch (RuntimeException e) {
                    // fall back to the last stream frame
                }
                if (jpeg == null || jpeg.length == 0) jpeg = fallback;
                String err = null;
                if (jpeg == null || jpeg.length == 0) {
                    err = auth ? null : "No picture available yet";
                } else {
                    err = saveJpeg(app, rotateJpeg(jpeg, turns), snapshotFileName(new Date()));
                }
                final boolean fauth = auth && (jpeg == null || jpeg.length == 0);
                final String ferr = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        snapshotBusy = false;
                        if (destroyed || isFinishing()) return;
                        updateControls();
                        if (fauth) {
                            handleAuth();
                        } else if (ferr == null) {
                            toast("Saved to Pictures/PhoneCam");
                        } else {
                            toast("Could not save snapshot: " + ferr);
                        }
                    }
                });
            }
        }, "phonecam-snapshot").start();
    }

    /** Upright copy of a JPEG; the original bytes when no rotation is needed or on failure. */
    static byte[] rotateJpeg(byte[] jpeg, int quarterTurns) {
        int q = ((quarterTurns % 4) + 4) % 4;
        if (q == 0) return jpeg;
        Bitmap src = null;
        Bitmap rot = null;
        try {
            src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (src == null) return jpeg;
            Matrix m = new Matrix();
            m.postRotate(90f * q);
            rot = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
            if (!rot.compress(Bitmap.CompressFormat.JPEG, 92, out)) return jpeg;
            return out.toByteArray();
        } catch (RuntimeException | OutOfMemoryError e) {
            return jpeg;
        } finally {
            if (rot != null && rot != src) rot.recycle();
            if (src != null) src.recycle();
        }
    }

    static String snapshotFileName(Date when) {
        return "PhoneCam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(when)
                + ".jpg";
    }

    /** Returns null on success, else an error message. Runs on a background thread. */
    private static String saveJpeg(Context ctx, byte[] jpeg, String fileName) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/PhoneCam");
                cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return "MediaStore refused the file";
                try {
                    OutputStream out = cr.openOutputStream(uri);
                    if (out == null) throw new IOException("Cannot open output");
                    try {
                        out.write(jpeg);
                    } finally {
                        out.close();
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    cr.update(uri, done, null, null);
                } catch (IOException e) {
                    cr.delete(uri, null, null);
                    throw e;
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "PhoneCam");
                if (!dir.isDirectory() && !dir.mkdirs()) return "Cannot create " + dir;
                File f = new File(dir, fileName);
                FileOutputStream out = new FileOutputStream(f);
                try {
                    out.write(jpeg);
                } finally {
                    out.close();
                }
                MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()},
                        new String[]{"image/jpeg"}, null);
            }
            return null;
        } catch (IOException e) {
            return String.valueOf(e.getMessage());
        } catch (RuntimeException e) {
            return String.valueOf(e.getMessage());
        }
    }
}
