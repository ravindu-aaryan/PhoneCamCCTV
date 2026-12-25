package com.phonecam.cctv;

import android.content.Context;
import android.util.Log;

import com.phonecam.protocol.FirebaseException;
import com.phonecam.protocol.FirebaseRest;
import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Outside access of the camera (docs/REMOTE.md): presence heartbeat, the request stream, TURN
 * credentials and the WebRTC sessions. Started by CameraService; never throws to its caller.
 *
 * <p>Threads: "remote-signal" (single; Firebase events and writes), "remote-io" (cached pool;
 * heartbeat, TURN), "remote-timer" (schedules only) and "webrtc" (single; all WebRTC calls).
 * Nothing here runs on the main or the camera thread except {@link #pushFrame}.
 */
final class RemoteAccess {

    /** What RemoteAccess needs from the camera service. Methods may be called on any thread. */
    interface Host {
        Context context();

        String cameraName();

        /** The viewer password, empty for none. */
        String password();

        JSONObject status();

        /** Applies validated control parameters; returns an error or null. */
        String apply(Map<String, String> params);

        /** A fresh JPEG for a snapshot, or null. Blocks up to a few seconds. */
        byte[] snapshot();

        int rotation();

        /** Sound is switched on in the camera and can work. */
        boolean soundOn();

        /** The microphone permission is granted and a microphone exists. */
        boolean micAllowed();
    }

    private static final String TAG = "PhoneCamCCTV";

    // For the settings screen (read from the main thread).
    static volatile String uiState = "off";
    static volatile String uiDetail = "";
    static volatile boolean uiRelay;
    static volatile int uiViewers;

    static void resetUi() {
        uiState = "off";
        uiDetail = "";
        uiRelay = false;
        uiViewers = 0;
    }

    static void reportConfigError(String message) {
        uiState = "error";
        uiDetail = message;
        uiRelay = false;
        uiViewers = 0;
    }

    private final Host host;
    private final String root;
    private final String name;
    private final FirebaseRest rest;
    private final TurnCredentials turn;

    private final ScheduledThreadPoolExecutor webrtc = new ScheduledThreadPoolExecutor(1, named("webrtc"));
    private final ExecutorService work = Executors.newSingleThreadExecutor(named("remote-signal"));
    private final ExecutorService io = Executors.newCachedThreadPool(named("remote-io"));
    private final ScheduledThreadPoolExecutor timers =
            new ScheduledThreadPoolExecutor(1, named("remote-timer"));

    private RemoteSignaling signaling;
    private final Object streamLock = new Object();
    private FirebaseRest.Stream stream; // guarded by streamLock
    private final Object beatLock = new Object();
    private int beatGeneration; // guarded by beatLock
    private ScheduledFuture<?> nextBeat; // guarded by beatLock
    private volatile boolean removePresence = true;

    private volatile boolean running;
    private volatile boolean presenceOk;
    private volatile boolean streamOk;
    private volatile String presenceError;
    private volatile String streamError;

    // webrtc executor only (read by the camera thread through the volatile copy)
    private WebRtcEngine engineInstance;
    private volatile WebRtcEngine engineForFrames;

    private final Set<RemoteSession> authed = new LinkedHashSet<>();
    private volatile int authedCount;

    RemoteAccess(Host host, String db, String token, String turnKeyId, String turnKeyToken) {
        this.host = host;
        this.root = Protocol.remoteRoot(token);
        this.name = host.cameraName();
        this.rest = new FirebaseRest(db);
        this.turn = new TurnCredentials(turnKeyId, turnKeyToken);
        webrtc.setRemoveOnCancelPolicy(true);
        timers.setRemoveOnCancelPolicy(true);
    }

    private static ThreadFactory named(final String n) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, n);
                t.setDaemon(true);
                return t;
            }
        };
    }

    // ------------------------------------------------------------------ lifecycle

    void start() {
        if (running) return;
        running = true;
        try {
            signaling = new RemoteSignaling(root, new RemoteSignaling.Store() {
                @Override
                public void put(String path, String json) throws IOException {
                    rest.put(path, json);
                }

                @Override
                public void delete(String path) throws IOException {
                    rest.delete(path);
                }
            }, new RemoteSignaling.SessionFactory() {
                @Override
                public RemoteSignaling.Handle create(String sid) {
                    return newSession(sid);
                }
            }, work, timers, Protocol.MAX_REMOTE_SESSIONS, Protocol.CAMERA_SESSION_SETUP_TIMEOUT_MS,
                    30_000, new RemoteSignaling.Clock() {
                @Override
                public long now() {
                    return System.currentTimeMillis();
                }
            });
            publishUi();
            io.execute(new Runnable() {
                @Override
                public void run() {
                    beat(0);
                }
            });
            if (turn.configured()) {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        turn.get();
                        publishUi();
                    }
                });
            }
            openStream();
        } catch (Throwable t) {
            Log.w(TAG, "Remote access could not start", t);
            presenceError = "could not start";
            publishUi();
        }
    }

    /** Call with no other lock held; replaces a running stream. */
    private void openStream() {
        synchronized (streamLock) {
            if (!running) return;
            if (stream != null) stream.close();
            stream = rest.stream(root + "/req", new FirebaseRest.Listener() {
                @Override
                public void onEvent(String event, String path, String dataJson) {
                    if (!running) return;
                    if (event.equals("cancel") || event.equals("auth_revoked")) {
                        streamOk = false;
                        streamError = "Database refused access (check the rules)";
                        publishUi();
                        return;
                    }
                    streamOk = true;
                    streamError = null;
                    publishUi();
                    RemoteSignaling s = signaling;
                    if (s != null) s.onEvent(event, path, dataJson);
                }

                @Override
                public void onError(Exception e) {
                    if (!running) return;
                    streamOk = false;
                    streamError = describe(e);
                    Log.w(TAG, "Remote stream: " + e);
                    publishUi();
                }
            });
        }
    }

    /** The network changed: new request stream and presence now, without waiting for back-off. */
    void reconnectNow() {
        if (!running) return;
        final int generation;
        synchronized (beatLock) {
            generation = ++beatGeneration;
            if (nextBeat != null) nextBeat.cancel(false);
        }
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        openStream();
                    } catch (Throwable t) {
                        Log.w(TAG, "Reconnect failed", t);
                    }
                    beat(generation);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // stopping
        }
    }

    /** Stops everything in the background; returns at once. */
    void stop() {
        stop(true);
    }

    /** With false the presence entry stays, for a restart that writes it again at once. */
    void stop(boolean deletePresence) {
        if (!running) return;
        removePresence = deletePresence;
        running = false;
        resetUi();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                shutdown();
            }
        }, "remote-stop");
        t.setDaemon(true);
        t.start();
    }

    private void shutdown() {
        try {
            synchronized (streamLock) {
                if (stream != null) stream.close();
            }
        } catch (Throwable e) {
            Log.w(TAG, "Stream close failed: " + e);
        }
        try {
            timers.shutdownNow();
            RemoteSignaling s = signaling;
            if (s != null) s.shutdown(); // closes sessions: queues their disposal on webrtc
            work.shutdown();
            work.awaitTermination(3, TimeUnit.SECONDS);
        } catch (Throwable e) {
            Log.w(TAG, "Signaling shutdown failed: " + e);
        }
        try {
            webrtc.execute(new Runnable() {
                @Override
                public void run() {
                    WebRtcEngine e = engineInstance;
                    engineInstance = null;
                    engineForFrames = null;
                    if (e != null) e.dispose();
                }
            });
            webrtc.shutdown();
            webrtc.awaitTermination(8, TimeUnit.SECONDS);
        } catch (Throwable e) {
            Log.w(TAG, "WebRTC shutdown failed: " + e);
        }
        try {
            if (removePresence) rest.delete(root + "/cam"); // the viewer sees "offline" at once
        } catch (Throwable e) {
            Log.w(TAG, "Could not remove presence: " + e);
        }
        io.shutdown();
    }

    // ------------------------------------------------------------------ presence

    private void beat(final int generation) {
        if (!running) return;
        synchronized (beatLock) {
            if (generation != beatGeneration) return; // replaced by reconnectNow()
        }
        boolean ok = false;
        try {
            JSONObject cam = new JSONObject();
            cam.put("online", System.currentTimeMillis());
            cam.put("name", name);
            cam.put("v", Protocol.REMOTE_VERSION);
            JSONObject status = host.status();
            for (String key : new String[] {"battery", "charging", "warnings"}) {
                cam.put(key, status.opt(key));
            }
            rest.put(root + "/cam", cam.toString());
            presenceOk = true;
            presenceError = null;
            ok = true;
        } catch (Throwable e) {
            presenceOk = false;
            presenceError = describe(e);
            Log.w(TAG, "Presence failed: " + e);
        }
        publishUi();
        long next = ok ? Protocol.PRESENCE_INTERVAL_MS : 15_000;
        synchronized (beatLock) {
            if (generation != beatGeneration) return;
            try {
                nextBeat = timers.schedule(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            io.execute(new Runnable() {
                                @Override
                                public void run() {
                                    beat(generation);
                                }
                            });
                        } catch (RejectedExecutionException ignored) {
                            // stopping
                        }
                    }
                }, next, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // stopping
            }
        }
    }

    private static String describe(Throwable e) {
        if (e instanceof FirebaseException) {
            int code = ((FirebaseException) e).httpCode;
            if (code == 401 || code == 403) return "database says permission denied (check the rules)";
            if (code == 404) return "database address not found";
            return "database error " + code;
        }
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    // ------------------------------------------------------------------ status for the UI

    String state() {
        if (!running) return "off";
        if (presenceError != null || streamError != null) return "error";
        return presenceOk && streamOk ? "online" : "connecting";
    }

    private String detail() {
        String d = presenceError != null ? presenceError : streamError;
        return d == null ? "" : d;
    }

    int viewerCount() {
        return authedCount;
    }

    private void publishUi() {
        if (!running) return;
        uiState = state();
        uiDetail = detail();
        uiRelay = turn.relayReady();
        uiViewers = authedCount;
    }

    // ------------------------------------------------------------------ sessions

    private RemoteSignaling.Handle newSession(final String sid) {
        final RemoteSession s = new RemoteSession(sid, this);
        io.execute(new Runnable() {
            @Override
            public void run() {
                JSONArray ice = turn.get(); // may block on the network: not on webrtc/signal
                publishUi();
                if (!runOnWebrtc(new Runnable() {
                    @Override
                    public void run() {
                        s.start(ice);
                    }
                })) {
                    s.end("stopping");
                }
            }
        });
        return s;
    }

    RemoteSignaling signaling() {
        return signaling;
    }

    Host host() {
        return host;
    }

    boolean soundEnabled() {
        return host.soundOn() && host.micAllowed();
    }

    /** Creates the factory on first use. Webrtc executor only. */
    WebRtcEngine engine() {
        if (engineInstance == null) {
            WebRtcEngine e = new WebRtcEngine(host.context(), host.micAllowed(), soundEnabled());
            engineInstance = e;
            engineForFrames = e;
        }
        return engineInstance;
    }

    /** Webrtc executor only. */
    WebRtcEngine engineOrNull() {
        return engineInstance;
    }

    boolean runOnWebrtc(final Runnable r) {
        try {
            webrtc.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "WebRTC task failed", t);
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    ScheduledFuture<?> scheduleOnWebrtc(final Runnable r, long delayMs) {
        try {
            return webrtc.schedule(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "WebRTC task failed", t);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    ScheduledFuture<?> schedulePeriodicOnWebrtc(final Runnable r, long periodMs) {
        try {
            return webrtc.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "WebRTC task failed", t);
                    }
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            return null;
        }
    }

    void sessionAuthed(RemoteSession s) {
        synchronized (authed) {
            authed.add(s);
            authedCount = authed.size();
        }
        publishUi();
    }

    void sessionEnded(RemoteSession s) {
        synchronized (authed) {
            authed.remove(s);
            authedCount = authed.size();
        }
        publishUi();
    }

    // ------------------------------------------------------------------ media

    /** True when at least one authed viewer waits for frames. Camera thread. */
    boolean wantsFrames() {
        return running && authedCount > 0 && engineForFrames != null;
    }

    /** Feeds one preview frame (copied). Camera thread; cheap and never blocks on the network. */
    void pushFrame(byte[] nv21, int width, int height, int rotation) {
        WebRtcEngine e = engineForFrames;
        if (e == null) return;
        try {
            e.pushFrame(nv21, width, height, rotation);
        } catch (Throwable t) {
            Log.w(TAG, "Remote frame failed: " + t);
        }
    }

    /** The sound setting changed: apply to the shared track and to every session at once. */
    void onAudioChanged() {
        runOnWebrtc(new Runnable() {
            @Override
            public void run() {
                WebRtcEngine e = engineInstance;
                if (e != null) e.setAudioEnabled(soundEnabled());
                ArrayList<RemoteSession> copy;
                synchronized (authed) {
                    copy = new ArrayList<>(authed);
                }
                for (RemoteSession s : copy) s.refreshAudio();
            }
        });
    }
}
