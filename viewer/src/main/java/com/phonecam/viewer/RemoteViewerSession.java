package com.phonecam.viewer;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;

import com.phonecam.protocol.FirebaseRest;
import com.phonecam.protocol.Protocol;
import com.phonecam.protocol.RemotePairing;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsCollectorCallback;
import org.webrtc.RTCStatsReport;
import org.webrtc.RendererCommon;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Remote (outside access) viewing session: the WebRTC "subscriber" of docs/REMOTE.md.
 *
 * <p>Threading: every WebRTC object is touched only on the single {@code rtc} executor thread;
 * Firebase calls run on the {@link RemoteConnector}'s own thread; all {@link Listener} callbacks
 * are delivered on the main thread through {@code main}. The public methods may be called from
 * the main thread.
 */
public final class RemoteViewerSession {

    public enum Phase {
        CHECKING,      // looking whether the camera is online
        CONNECTING,    // request/offer/answer exchange, ICE
        CONNECTED,     // data channel authenticated, media flowing
        RECONNECTING,  // lost the link, new attempt scheduled
        OFFLINE,       // camera offline, retrying every 10 s (detail = last seen, ms)
        DENIED,        // Firebase refused access (401/403): waits for retry()
        NETWORK,       // no internet / database unreachable, retrying
        TIMEOUT,       // could not connect: waits for retry() (detail = Diagnostics kind)
        ERROR          // camera refused ("busy", ...): waits for retry()
    }

    /** All methods are called on the main thread. */
    public interface Listener {
        void onPhase(Phase phase, String detail);

        /** Wrong or missing camera password. The session waits for {@link #setPassword}. */
        void onAuthFailed();

        void onStatus(JSONObject status);

        /** TRUE relay, FALSE direct, null unknown. */
        void onRoute(Boolean relay);

        void onFirstFrame();

        void onSnapshot(byte[] jpeg, int rotationDegrees);

        /** Snapshot or control request failed. */
        void onRequestError(String message, boolean snapshot);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long STATUS_POLL_MS = 2000;
    private static final long STATS_MS = 5000;
    private static final long OFFLINE_RETRY_MS = 10000;
    private static final long DISCONNECT_GRACE_MS = 10000;
    private static final long[] BACKOFF_MS = {2000, 4000, 8000, 15000};

    private final Context appContext;
    private final Handler main;
    private final SurfaceViewRenderer renderer;
    private final Listener listener;
    private final LogSink log;
    private final SecureRandom random = new SecureRandom();
    private final ScheduledThreadPoolExecutor rtc;

    // set at construction / by main thread, read on rtc
    private final String db;
    private final String token;
    private volatile String password;
    private volatile boolean saver;
    private volatile boolean muted;
    private volatile boolean stopped;

    // main thread; the context is handed to the rtc thread
    private EglBase eglBase;
    private volatile EglBase.Context eglContext;
    private boolean started;

    // rtc thread only
    private JavaAudioDeviceModule adm;
    private PeerConnectionFactory factory;
    private Attempt current;
    private boolean halted;              // waiting for password / user retry
    private int backoffIndex;
    private ScheduledFuture<?> pendingRetry;
    private ScheduledFuture<?> ticker;
    private ScheduledFuture<?> statsTicker;

    public RemoteViewerSession(Context ctx, Handler main, CameraInfo cam,
                               SurfaceViewRenderer renderer, boolean dataSaver,
                               boolean muted, LogSink log, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.main = main;
        this.renderer = renderer;
        this.listener = listener;
        this.log = log;
        this.db = cam.remoteDb;
        this.token = cam.remoteToken;
        this.password = cam.password;
        this.saver = dataSaver;
        this.muted = muted;
        this.rtc = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, "phonecam-rtc");
            }
        });
        this.rtc.setRemoveOnCancelPolicy(true);
        this.rtc.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    // ================================================================ public API (main thread)

    /** Initialises the renderer and starts connecting. Call once, on the main thread. */
    public void start() {
        if (started || stopped) return;
        started = true;
        eglBase = EglBase.create();
        eglContext = eglBase.getEglBaseContext();
        renderer.init(eglBase.getEglBaseContext(), new RendererCommon.RendererEvents() {
            @Override
            public void onFirstFrameRendered() {
                emit(new Runnable() {
                    @Override
                    public void run() {
                        listener.onFirstFrame();
                    }
                });
            }

            @Override
            public void onFrameResolutionChanged(int videoWidth, int videoHeight, int rotation) {
            }
        });
        renderer.setEnableHardwareScaler(true);
        onRtc(new Runnable() {
            @Override
            public void run() {
                createFactory();
                startAttempt();
            }
        });
    }

    /** Releases everything. After this the session is unusable. Call on the main thread. */
    public void stop() {
        stop(null);
    }

    /** Like {@link #stop()}; {@code released} runs on the main thread once everything is closed. */
    public void stop(final Runnable released) {
        if (stopped) return;
        stopped = true;
        if (started) renderer.release();
        final EglBase egl = eglBase;
        eglBase = null;
        try {
            rtc.execute(new Runnable() {
                @Override
                public void run() {
                    disposeAll();
                    if (egl != null) egl.release();
                    if (released != null) main.post(released);
                }
            });
        } catch (RejectedExecutionException e) {
            // never started
            if (released != null) main.post(released);
        }
        rtc.shutdown();
    }

    /** Try again now (after TIMEOUT / ERROR, or to skip a back-off wait). */
    public void retry() {
        onRtc(new Runnable() {
            @Override
            public void run() {
                halted = false;
                backoffIndex = 0;
                startAttempt();
            }
        });
    }

    /** New camera password after {@link Listener#onAuthFailed()}; reconnects. */
    public void setPassword(String p) {
        password = p;
        retry();
    }

    public void setMuted(boolean m) {
        muted = m;
        onRtc(new Runnable() {
            @Override
            public void run() {
                Attempt a = current;
                if (a != null && a.audio != null) a.audio.setEnabled(!muted);
            }
        });
    }

    public void setDataSaver(boolean on) {
        saver = on;
        onRtc(new Runnable() {
            @Override
            public void run() {
                Attempt a = current;
                if (a != null && a.channel != null) a.channel.sendBitrate(RemoteChannel.bitrateFor(saver));
            }
        });
    }

    public void sendControl(final String key, final String value) {
        onRtc(new Runnable() {
            @Override
            public void run() {
                Attempt a = current;
                Map<String, String> p = new HashMap<String, String>();
                p.put(key, value);
                if (a == null || a.channel == null || !a.channel.sendControl(p)) {
                    requestError("Not connected", false);
                }
            }
        });
    }

    public void requestSnapshot() {
        onRtc(new Runnable() {
            @Override
            public void run() {
                Attempt a = current;
                if (a == null || a.channel == null
                        || a.channel.requestSnapshot(System.currentTimeMillis()) < 0) {
                    requestError("Camera not ready for a snapshot", true);
                }
            }
        });
    }

    // ================================================================ plumbing

    private void onRtc(Runnable r) {
        if (stopped) return;
        try {
            rtc.execute(r);
        } catch (RejectedExecutionException e) {
            // stopped
        }
    }

    private void runDelayed(Runnable r, long ms) {
        try {
            rtc.schedule(r, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // stopped
        }
    }

    private void emit(final Runnable r) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!stopped) r.run();
            }
        });
    }

    private void phase(final Phase p, final String detail) {
        emit(new Runnable() {
            @Override
            public void run() {
                listener.onPhase(p, detail);
            }
        });
    }

    private void requestError(final String m, final boolean snapshot) {
        emit(new Runnable() {
            @Override
            public void run() {
                listener.onRequestError(m, snapshot);
            }
        });
    }

    // ================================================================ rtc thread

    private void createFactory() {
        if (factory != null) return;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .createInitializationOptions());
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build();
        adm = JavaAudioDeviceModule.builder(appContext).setAudioAttributes(attrs)
                .createAudioDeviceModule();
        EglBase.Context ctx = eglContext;
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(ctx, true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(ctx))
                .createPeerConnectionFactory();
    }

    private void startAttempt() {
        if (stopped || factory == null) return;
        cancelRetry();
        teardownAttempt();
        final Attempt a = new Attempt();
        current = a;
        a.connector = new RemoteConnector(new FirebaseRest(db), token,
                RemotePairing.newSid(random), a, new RemoteConnector.Listener() {
            @Override
            public void onState(final RemoteConnector.State s, final String detail) {
                onRtc(new Runnable() {
                    @Override
                    public void run() {
                        onConnectorState(a, s, detail);
                    }
                });
            }
        });
        a.connector.setLog(log);
        log.log("Connecting (new attempt)");
        a.connector.start();
    }

    private void cancelRetry() {
        if (pendingRetry != null) {
            pendingRetry.cancel(false);
            pendingRetry = null;
        }
    }

    private void scheduleRetry(long ms) {
        cancelRetry();
        final Attempt owner = current;
        pendingRetry = null;
        try {
            pendingRetry = rtc.schedule(new Runnable() {
                @Override
                public void run() {
                    if (stopped || halted || current != owner) return;
                    startAttempt();
                }
            }, ms, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // stopped
        }
    }

    private long nextBackoff() {
        long ms = BACKOFF_MS[Math.min(backoffIndex, BACKOFF_MS.length - 1)];
        backoffIndex++;
        return ms;
    }

    private void onConnectorState(Attempt a, RemoteConnector.State s, String detail) {
        if (a != current || stopped) return;
        switch (s) {
            case CHECKING:
                phase(Phase.CHECKING, null);
                break;
            case WAITING:
            case ANSWERING:
            case ANSWERED:
                phase(Phase.CONNECTING, null);
                break;
            case OFFLINE:
                teardownAttempt();
                phase(Phase.OFFLINE, detail);
                scheduleRetry(OFFLINE_RETRY_MS);
                break;
            case NETWORK:
                teardownAttempt();
                phase(Phase.NETWORK, detail);
                scheduleRetry(nextBackoff());
                break;
            case DENIED:
                teardownAttempt();
                halted = true;
                phase(Phase.DENIED, null);
                break;
            case ERROR:
                teardownAttempt();
                halted = true;
                phase(Phase.ERROR, detail);
                break;
            case TIMEOUT:
                teardownAttempt();
                halted = true;
                phase(Phase.TIMEOUT, detail);
                break;
            case CONNECTED:
            default:
                break;
        }
    }

    /** One connection attempt: connector + PeerConnection + data channel. rtc thread only. */
    private final class Attempt implements RemoteConnector.Peer, PeerConnection.Observer,
            DataChannel.Observer, RemoteChannel.Listener, RemoteChannel.Sink {
        RemoteConnector connector;
        PeerConnection pc;
        DataChannel dc;
        RemoteChannel channel;
        VideoTrack video;
        AudioTrack audio;
        RemoteConnector.AnswerCallback answerCb;
        ScheduledFuture<?> gatherTimer;
        ScheduledFuture<?> disconnectTimer;
        boolean answerDelivered;
        boolean connected;
        boolean disposed;
        boolean authFailed;
        Boolean offerHasTurn;
        String loggedCandidates;

        // ---- RemoteConnector.Peer (called from the stream thread: hop to rtc) ----

        @Override
        public void answer(final String offerSdp, final JSONArray ice,
                           final RemoteConnector.AnswerCallback cb) {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed || current != Attempt.this) return;
                    createPeer(offerSdp, ice, cb);
                }
            });
        }

        @Override
        public void close() {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    // Closed by the connector (give-up); the session tears down in onConnectorState
                }
            });
        }

        private void createPeer(String offerSdp, JSONArray ice, RemoteConnector.AnswerCallback cb) {
            answerCb = cb;
            List<PeerConnection.IceServer> servers = new ArrayList<PeerConnection.IceServer>();
            List<String> urls = new ArrayList<String>();
            for (RemoteIce.Server s : RemoteIce.parse(ice)) {
                urls.addAll(s.urls);
                PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(s.urls);
                if (s.username != null) b.setUsername(s.username);
                if (s.credential != null) b.setPassword(s.credential);
                servers.add(b.createIceServer());
            }
            offerHasTurn = Diagnostics.hasTurn(urls);
            PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(servers);
            cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
            pc = factory.createPeerConnection(cfg, this);
            if (pc == null) {
                cb.onFailure("Could not create the connection");
                return;
            }
            final PeerConnection p = pc;
            p.setRemoteDescription(new SdpAdapter() {
                @Override
                public void onSetSuccess() {
                    onRtc(new Runnable() {
                        @Override
                        public void run() {
                            if (disposed || pc != p) return;
                            p.createAnswer(new SdpAdapter() {
                                @Override
                                public void onCreateSuccess(final SessionDescription sdp) {
                                    onRtc(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (disposed || pc != p) return;
                                            p.setLocalDescription(new SdpAdapter() {
                                                @Override
                                                public void onSetSuccess() {
                                                    onRtc(new Runnable() {
                                                        @Override
                                                        public void run() {
                                                            waitForGathering();
                                                        }
                                                    });
                                                }

                                                @Override
                                                public void onSetFailure(String error) {
                                                    fail("Could not apply the answer: " + error);
                                                }
                                            }, sdp);
                                        }
                                    });
                                }

                                @Override
                                public void onCreateFailure(String error) {
                                    fail("Could not create the answer: " + error);
                                }
                            }, new MediaConstraints());
                        }
                    });
                }

                @Override
                public void onSetFailure(String error) {
                    fail("Could not read the offer: " + error);
                }
            }, new SessionDescription(SessionDescription.Type.OFFER, offerSdp));
        }

        private void fail(final String m) {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed || answerDelivered) return;
                    answerDelivered = true;
                    if (answerCb != null) answerCb.onFailure(m);
                }
            });
        }

        private void waitForGathering() {
            if (disposed || pc == null || answerDelivered) return;
            if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                deliverAnswer();
                return;
            }
            try {
                gatherTimer = rtc.schedule(new Runnable() {
                    @Override
                    public void run() {
                        deliverAnswer(); // max 6 s, send what we have
                    }
                }, Protocol.ICE_GATHER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // stopped
            }
        }

        private void deliverAnswer() {
            if (disposed || answerDelivered || pc == null) return;
            SessionDescription local = pc.getLocalDescription();
            if (local == null || local.description == null) {
                fail("No local description");
                return;
            }
            answerDelivered = true;
            if (gatherTimer != null) gatherTimer.cancel(false);
            if (answerCb != null) answerCb.onAnswer(local.description);
        }

        // ---- PeerConnection.Observer (any thread: hop to rtc) ----

        @Override
        public void onSignalingChange(PeerConnection.SignalingState newState) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState newState) {
            log.log("ICE connection: " + newState);
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(final PeerConnection.IceGatheringState newState) {
            log.log("ICE gathering: " + newState);
            if (newState != PeerConnection.IceGatheringState.COMPLETE) return;
            onRtc(new Runnable() {
                @Override
                public void run() {
                    // before setLocalDescription finished, iceGatheringState() is checked there
                    if (pc != null && pc.getLocalDescription() != null) deliverAnswer();
                }
            });
        }

        @Override
        public void onIceCandidate(IceCandidate candidate) {
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {
        }

        @Override
        public void onAddStream(MediaStream stream) {
        }

        @Override
        public void onRemoveStream(MediaStream stream) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }

        @Override
        public void onTrack(final RtpTransceiver transceiver) {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed) return;
                    RtpReceiver r = transceiver.getReceiver();
                    MediaStreamTrack t = r == null ? null : r.track();
                    if (t == null) return;
                    if (MediaStreamTrack.VIDEO_TRACK_KIND.equals(t.kind())) {
                        video = (VideoTrack) t;
                        video.addSink(renderer);
                    } else if (MediaStreamTrack.AUDIO_TRACK_KIND.equals(t.kind())) {
                        audio = (AudioTrack) t;
                        audio.setEnabled(!muted);
                    }
                }
            });
        }

        @Override
        public void onDataChannel(final DataChannel channelFromCamera) {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed || dc != null) return;
                    if (!Protocol.DATA_CHANNEL_LABEL.equals(channelFromCamera.label())) return;
                    dc = channelFromCamera;
                    channel = new RemoteChannel(Attempt.this, Attempt.this, password,
                            RemoteChannel.bitrateFor(saver));
                    dc.registerObserver(Attempt.this);
                    if (dc.state() == DataChannel.State.OPEN) channel.onOpen();
                }
            });
        }

        @Override
        public void onConnectionChange(final PeerConnection.PeerConnectionState newState) {
            log.log("Peer connection: " + newState);
            onRtc(new Runnable() {
                @Override
                public void run() {
                    onPcState(Attempt.this, newState);
                }
            });
        }

        // ---- DataChannel.Observer (signaling/network thread: copy, hop to rtc) ----

        @Override
        public void onBufferedAmountChange(long previousAmount) {
        }

        @Override
        public void onStateChange() {
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed || dc == null) return;
                    DataChannel.State s = dc.state();
                    if (s == DataChannel.State.OPEN) {
                        if (channel != null) channel.onOpen();
                    } else if (s == DataChannel.State.CLOSED) {
                        onLinkLost(Attempt.this, "Data channel closed");
                    }
                }
            });
        }

        @Override
        public void onMessage(DataChannel.Buffer buffer) {
            ByteBuffer b = buffer.data;
            final byte[] bytes = new byte[b.remaining()];
            b.get(bytes);
            final boolean binary = buffer.binary;
            onRtc(new Runnable() {
                @Override
                public void run() {
                    if (disposed || channel == null) return;
                    if (binary) channel.onBinary(bytes);
                    else channel.onText(new String(bytes, UTF8));
                }
            });
        }

        // ---- RemoteChannel.Sink / Listener (rtc thread) ----

        @Override
        public boolean sendText(String json) {
            DataChannel d = dc;
            if (d == null) return false;
            return d.send(new DataChannel.Buffer(ByteBuffer.wrap(json.getBytes(UTF8)), false));
        }

        @Override
        public void onAuth(boolean ok) {
            log.log(ok ? "Camera accepted the password" : "Error: camera rejected the password");
            if (!ok) {
                authFailed = true;
                halted = true;
                emit(new Runnable() {
                    @Override
                    public void run() {
                        listener.onAuthFailed();
                    }
                });
                return;
            }
            if (audio != null) audio.setEnabled(!muted);
        }

        @Override
        public void onStatus(final JSONObject status) {
            emit(new Runnable() {
                @Override
                public void run() {
                    listener.onStatus(status);
                }
            });
        }

        @Override
        public void onSnapshot(int id, final byte[] jpeg, final int rotation) {
            emit(new Runnable() {
                @Override
                public void run() {
                    listener.onSnapshot(jpeg, rotation);
                }
            });
        }

        @Override
        public void onError(String message, boolean snapshot) {
            log.log("Error: " + message);
            requestError(message, snapshot);
        }
    }

    private void onPcState(Attempt a, PeerConnection.PeerConnectionState s) {
        if (a != current || a.disposed || stopped) return;
        switch (s) {
            case CONNECTED:
                if (a.disconnectTimer != null) {
                    a.disconnectTimer.cancel(false);
                    a.disconnectTimer = null;
                }
                if (!a.connected) {
                    a.connected = true;
                    backoffIndex = 0;
                    a.connector.onPeerConnected();
                    phase(Phase.CONNECTED, null);
                    startTickers(a);
                }
                break;
            case DISCONNECTED:
                if (a.disconnectTimer == null) {
                    final Attempt owner = a;
                    try {
                        a.disconnectTimer = rtc.schedule(new Runnable() {
                            @Override
                            public void run() {
                                onLinkLost(owner, "Disconnected");
                            }
                        }, DISCONNECT_GRACE_MS, TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException e) {
                        // stopped
                    }
                }
                break;
            case FAILED:
            case CLOSED:
                onLinkLost(a, "Connection " + s.name().toLowerCase());
                break;
            default:
                break;
        }
    }

    /** The link of an attempt died. Reconnect with a new sid when it had been connected. */
    private void onLinkLost(Attempt a, String why) {
        if (a != current || a.disposed || stopped) return;
        if (a.authFailed) return; // waiting for a password
        boolean was = a.connected;
        log.log("Error: link lost: " + why);
        teardownAttempt();
        if (halted) return;
        if (was) {
            phase(Phase.RECONNECTING, why);
            scheduleRetry(nextBackoff());
        } else {
            halted = true;
            phase(Phase.TIMEOUT, Diagnostics.timeoutKind(a.offerHasTurn));
        }
    }

    private void startTickers(final Attempt a) {
        stopTickers();
        try {
            ticker = rtc.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    if (a != current || a.disposed || a.channel == null) return;
                    a.channel.requestStatus();
                    a.channel.checkTimeouts(System.currentTimeMillis());
                }
            }, STATUS_POLL_MS, STATUS_POLL_MS, TimeUnit.MILLISECONDS);
            statsTicker = rtc.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    pollStats(a);
                }
            }, 1500, STATS_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // stopped
        }
    }

    private void stopTickers() {
        if (ticker != null) {
            ticker.cancel(false);
            ticker = null;
        }
        if (statsTicker != null) {
            statsTicker.cancel(false);
            statsTicker = null;
        }
    }

    private void pollStats(final Attempt a) {
        if (a != current || a.disposed || a.pc == null) return;
        a.pc.getStats(new RTCStatsCollectorCallback() {
            @Override
            public void onStatsDelivered(RTCStatsReport report) {
                Map<String, RemoteStats.Entry> map = new HashMap<String, RemoteStats.Entry>();
                for (Map.Entry<String, RTCStats> e : report.getStatsMap().entrySet()) {
                    RTCStats st = e.getValue();
                    map.put(e.getKey(), new RemoteStats.Entry(st.getType(), st.getMembers()));
                }
                final Boolean relay = RemoteStats.isRelay(map);
                final String types = RemoteStats.candidateTypes(map);
                onRtc(new Runnable() {
                    @Override
                    public void run() {
                        if (types != null && !types.equals(a.loggedCandidates)) {
                            a.loggedCandidates = types;
                            log.log("Selected candidates: " + types);
                        }
                    }
                });
                emit(new Runnable() {
                    @Override
                    public void run() {
                        listener.onRoute(relay);
                    }
                });
            }
        });
    }

    /** Disposes the current attempt (connector, data channel, PeerConnection). rtc thread. */
    private void teardownAttempt() {
        stopTickers();
        Attempt a = current;
        if (a == null || a.disposed) return;
        a.disposed = true;
        if (a.connector != null) a.connector.cancel();
        if (a.gatherTimer != null) a.gatherTimer.cancel(false);
        if (a.disconnectTimer != null) a.disconnectTimer.cancel(false);
        try {
            if (a.video != null) a.video.removeSink(renderer);
        } catch (RuntimeException e) {
            // already gone
        }
        a.video = null;
        a.audio = null;
        try {
            if (a.dc != null) {
                a.dc.unregisterObserver();
                a.dc.close();
                a.dc.dispose();
            }
        } catch (RuntimeException e) {
            // ignore
        }
        a.dc = null;
        try {
            if (a.pc != null) {
                a.pc.close();
                a.pc.dispose();
            }
        } catch (RuntimeException e) {
            // ignore
        }
        a.pc = null;
    }

    private void disposeAll() {
        cancelRetry();
        teardownAttempt();
        current = null;
        try {
            if (factory != null) factory.dispose();
        } catch (RuntimeException e) {
            // ignore
        }
        factory = null;
        try {
            if (adm != null) adm.release();
        } catch (RuntimeException e) {
            // ignore
        }
        adm = null;
    }

    /** SdpObserver with empty defaults. */
    private static class SdpAdapter implements SdpObserver {
        @Override
        public void onCreateSuccess(SessionDescription sdp) {
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String error) {
        }

        @Override
        public void onSetFailure(String error) {
        }
    }
}
