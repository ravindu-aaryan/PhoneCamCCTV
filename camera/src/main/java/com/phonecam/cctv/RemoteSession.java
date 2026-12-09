package com.phonecam.cctv;

import android.util.Log;

import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One viewer: a PeerConnection that sends video and sound and has the data channel "ctl"
 * (docs/REMOTE.md sections 4 and 5).
 *
 * <p>Threading: every call into the WebRTC API ({@code PeerConnection}, senders, tracks) happens
 * on the "webrtc" executor of {@link RemoteAccess}. WebRTC callbacks (signaling thread) only
 * post to that executor, so {@code dispose} never runs inside a callback. Data channel messages
 * are handled on a private single thread (control and snapshots may block).
 *
 * <p>Media is gated per session: the senders are created with no track
 * ({@code setTrack(null, false)}) and the shared tracks are attached to this session's senders
 * only after a successful auth. The shared tracks themselves stay enabled.
 */
final class RemoteSession implements RemoteSignaling.Handle {

    private static final String TAG = "PhoneCamCCTV";
    private static final long DISCONNECT_GRACE_MS = 10_000;
    private static final long STATUS_PUSH_MS = 3_000;

    private final String sid;
    private final RemoteAccess owner;
    private final AtomicBoolean ended = new AtomicBoolean();
    private final Object sendLock = new Object();

    // webrtc executor only
    private PeerConnection pc;
    private DataChannel dc;
    private RtpSender videoSender;
    private RtpSender audioSender;
    private JSONArray ice;
    private boolean offerPublished;
    private boolean answerSet;
    private boolean connected;
    private boolean authed;
    private int pendingKbps = -1;
    private ScheduledFuture<?> gatherTimer;
    private ScheduledFuture<?> disconnectTimer;
    private ScheduledFuture<?> statusTimer;

    private volatile ExecutorService msgExec;
    private ControlChannel channel;

    RemoteSession(String sid, RemoteAccess owner) {
        this.sid = sid;
        this.owner = owner;
    }

    String sid() {
        return sid;
    }

    boolean isAuthed() {
        return authed;
    }

    // ------------------------------------------------------------------ Handle

    @Override
    public void onAnswer(final String sdp) {
        owner.runOnWebrtc(new Runnable() {
            @Override
            public void run() {
                if (ended.get() || pc == null || answerSet || !offerPublished) return;
                answerSet = true;
                pc.setRemoteDescription(new SimpleSdpObserver("setRemoteDescription") {
                    @Override
                    public void onSetFailure(String error) {
                        Log.w(TAG, "Remote answer rejected: " + error);
                        end("answer rejected");
                    }
                }, new SessionDescription(SessionDescription.Type.ANSWER, sdp));
            }
        });
    }

    @Override
    public void close(String reason) {
        end(reason);
    }

    // ------------------------------------------------------------------ start (webrtc executor)

    /** Creates the PeerConnection and the offer. Runs on the webrtc executor. */
    void start(JSONArray iceServers) {
        if (ended.get()) return;
        this.ice = iceServers;
        try {
            WebRtcEngine eng = owner.engine();
            PeerConnection.RTCConfiguration cfg =
                    new PeerConnection.RTCConfiguration(WebRtcEngine.toIceServers(iceServers));
            cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
            pc = eng.factory().createPeerConnection(cfg, new PcObserver());
            if (pc == null) throw new IllegalStateException("createPeerConnection returned null");

            DataChannel.Init init = new DataChannel.Init();
            init.ordered = true;
            dc = pc.createDataChannel(Protocol.DATA_CHANNEL_LABEL, init);
            if (dc == null) throw new IllegalStateException("createDataChannel returned null");
            channel = new ControlChannel(new HostImpl(), new OutImpl());
            msgExec = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "rtc-msg-" + sid);
                    t.setDaemon(true);
                    return t;
                }
            });
            dc.registerObserver(new DcObserver());

            List<String> streams = Collections.singletonList("phonecam");
            RtpTransceiver vt = pc.addTransceiver(eng.videoTrack(),
                    new RtpTransceiver.RtpTransceiverInit(
                            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streams));
            videoSender = vt.getSender();
            videoSender.setTrack(null, false); // no media before auth
            if (eng.audioTrack() != null) {
                RtpTransceiver at = pc.addTransceiver(eng.audioTrack(),
                        new RtpTransceiver.RtpTransceiverInit(
                                RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streams));
                audioSender = at.getSender();
                audioSender.setTrack(null, false);
            }

            pc.createOffer(new SimpleSdpObserver("createOffer") {
                @Override
                public void onCreateSuccess(final SessionDescription sdp) {
                    owner.runOnWebrtc(new Runnable() {
                        @Override
                        public void run() {
                            setLocal(sdp);
                        }
                    });
                }

                @Override
                public void onCreateFailure(String error) {
                    Log.w(TAG, "createOffer failed: " + error);
                    failSetup("offer failed");
                }
            }, new MediaConstraints());
        } catch (Throwable t) {
            Log.w(TAG, "Session start failed", t);
            failSetup("start failed");
        }
    }

    private void failSetup(String why) {
        owner.signaling().fail(sid, "Camera could not start the connection");
        end(why);
    }

    private void setLocal(SessionDescription sdp) {
        if (ended.get() || pc == null) return;
        try {
            pc.setLocalDescription(new SimpleSdpObserver("setLocalDescription") {
                @Override
                public void onSetSuccess() {
                    owner.runOnWebrtc(new Runnable() {
                        @Override
                        public void run() {
                            afterLocalSet();
                        }
                    });
                }

                @Override
                public void onSetFailure(String error) {
                    Log.w(TAG, "setLocalDescription failed: " + error);
                    failSetup("local description failed");
                }
            }, sdp);
        } catch (Throwable t) {
            Log.w(TAG, "setLocalDescription threw", t);
            failSetup("local description failed");
        }
    }

    private void afterLocalSet() {
        if (ended.get() || pc == null || offerPublished) return;
        if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
            publishOffer();
            return;
        }
        if (gatherTimer == null) {
            gatherTimer = owner.scheduleOnWebrtc(new Runnable() {
                @Override
                public void run() {
                    Log.i(TAG, "ICE gathering timeout, publishing what we have");
                    publishOffer();
                }
            }, Protocol.ICE_GATHER_TIMEOUT_MS);
        }
    }

    private void publishOffer() {
        if (ended.get() || pc == null || offerPublished) return;
        SessionDescription ld = pc.getLocalDescription();
        if (ld == null) return;
        offerPublished = true;
        if (gatherTimer != null) gatherTimer.cancel(false);
        owner.signaling().publishOffer(sid, ld.description, ice);
    }

    // ------------------------------------------------------------------ media gating

    private void enableMedia() {
        if (ended.get() || authed) return;
        WebRtcEngine eng = owner.engineOrNull();
        if (eng == null || videoSender == null) return;
        if (!videoSender.setTrack(eng.videoTrack(), false)) Log.w(TAG, "Could not attach video");
        authed = true;
        refreshAudio();
        owner.sessionAuthed(this);
        statusTimer = owner.schedulePeriodicOnWebrtc(new Runnable() {
            @Override
            public void run() {
                post(new Runnable() {
                    @Override
                    public void run() {
                        channel.pushStatus();
                    }
                });
            }
        }, STATUS_PUSH_MS);
        if (pendingKbps > 0) applyBitrate(pendingKbps);
    }

    /** Attaches or detaches the sound according to the sound setting. Webrtc executor. */
    void refreshAudio() {
        WebRtcEngine eng = owner.engineOrNull();
        if (ended.get() || !authed || audioSender == null || eng == null) return;
        boolean on = owner.soundEnabled();
        if (!audioSender.setTrack(on ? eng.audioTrack() : null, false)) {
            Log.w(TAG, "Could not change sound");
        }
    }

    private void applyBitrate(int kbps) {
        pendingKbps = kbps;
        if (ended.get() || videoSender == null) return;
        try {
            RtpParameters p = videoSender.getParameters();
            if (p.encodings == null || p.encodings.isEmpty()) return;
            for (RtpParameters.Encoding e : p.encodings) e.maxBitrateBps = kbps * 1000;
            if (!videoSender.setParameters(p)) Log.w(TAG, "setParameters failed");
        } catch (Exception e) {
            Log.w(TAG, "Bitrate change failed: " + e);
        }
    }

    // ------------------------------------------------------------------ end

    void end(final String reason) {
        if (!ended.compareAndSet(false, true)) return;
        Log.i(TAG, "Remote session " + sid + " ends: " + reason);
        Runnable r = new Runnable() {
            @Override
            public void run() {
                dispose();
            }
        };
        if (!owner.runOnWebrtc(r)) {
            // executor is gone: owner.stop() is disposing everything
            owner.sessionEnded(this);
            owner.signaling().onEnded(sid);
        }
    }

    private void dispose() {
        if (gatherTimer != null) gatherTimer.cancel(false);
        if (disconnectTimer != null) disconnectTimer.cancel(false);
        if (statusTimer != null) statusTimer.cancel(false);
        ExecutorService m = msgExec;
        if (m != null) m.shutdownNow();
        synchronized (sendLock) {
            try {
                if (dc != null) {
                    dc.unregisterObserver();
                    dc.close();
                    dc.dispose();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Data channel dispose failed: " + t);
            }
            dc = null;
        }
        try {
            if (pc != null) pc.dispose();
        } catch (Throwable t) {
            Log.w(TAG, "PeerConnection dispose failed: " + t);
        }
        pc = null;
        videoSender = null;
        audioSender = null;
        owner.sessionEnded(this);
        owner.signaling().onEnded(sid);
    }

    private void post(Runnable r) {
        ExecutorService m = msgExec;
        if (m == null) return;
        try {
            m.execute(r);
        } catch (RuntimeException e) {
            // closing
        }
    }

    // ------------------------------------------------------------------ observers

    private final class PcObserver implements PeerConnection.Observer {
        @Override
        public void onSignalingChange(PeerConnection.SignalingState s) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) {
                owner.runOnWebrtc(new Runnable() {
                    @Override
                    public void run() {
                        // the local description may not be set yet: afterLocalSet publishes then
                        if (pc != null && pc.getLocalDescription() != null) publishOffer();
                    }
                });
            }
        }

        @Override
        public void onConnectionChange(final PeerConnection.PeerConnectionState s) {
            owner.runOnWebrtc(new Runnable() {
                @Override
                public void run() {
                    onConnectionState(s);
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
        public void onDataChannel(DataChannel dataChannel) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }

        @Override
        public void onAddTrack(RtpReceiver receiver, MediaStream[] mediaStreams) {
        }
    }

    private void onConnectionState(PeerConnection.PeerConnectionState s) {
        if (ended.get()) return;
        switch (s) {
            case CONNECTED:
                connected = true;
                if (disconnectTimer != null) {
                    disconnectTimer.cancel(false);
                    disconnectTimer = null;
                }
                owner.signaling().onConnected(sid);
                break;
            case DISCONNECTED:
                if (disconnectTimer == null) {
                    disconnectTimer = owner.scheduleOnWebrtc(new Runnable() {
                        @Override
                        public void run() {
                            end("disconnected for more than 10 s");
                        }
                    }, DISCONNECT_GRACE_MS);
                }
                break;
            case FAILED:
                end("connection failed");
                break;
            case CLOSED:
                end("connection closed");
                break;
            default:
                break;
        }
    }

    private final class DcObserver implements DataChannel.Observer {
        @Override
        public void onBufferedAmountChange(long previousAmount) {
        }

        @Override
        public void onStateChange() {
            DataChannel.State st;
            try {
                synchronized (sendLock) {
                    if (dc == null) return;
                    st = dc.state();
                }
            } catch (RuntimeException e) {
                return;
            }
            if (st == DataChannel.State.CLOSED) end("data channel closed");
        }

        @Override
        public void onMessage(DataChannel.Buffer buffer) {
            if (buffer.binary) return;
            byte[] b = new byte[buffer.data.remaining()];
            buffer.data.get(b);
            final String text = new String(b, StandardCharsets.UTF_8);
            post(new Runnable() {
                @Override
                public void run() {
                    ControlChannel c = channel;
                    if (c != null) c.onText(text);
                }
            });
        }
    }

    private final class OutImpl implements ControlChannel.Out {
        @Override
        public boolean sendText(String text) {
            return send(new DataChannel.Buffer(
                    ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), false));
        }

        @Override
        public boolean sendBinary(byte[] data, int offset, int length) {
            return send(new DataChannel.Buffer(ByteBuffer.wrap(data, offset, length), true));
        }

        @Override
        public long bufferedAmount() {
            synchronized (sendLock) {
                try {
                    return dc == null ? 0 : dc.bufferedAmount();
                } catch (RuntimeException e) {
                    return 0;
                }
            }
        }

        private boolean send(DataChannel.Buffer b) {
            synchronized (sendLock) {
                if (dc == null) return false;
                try {
                    return dc.send(b);
                } catch (RuntimeException e) {
                    return false;
                }
            }
        }
    }

    private final class HostImpl implements ControlChannel.Host {
        @Override
        public boolean checkPassword(String given) {
            String pw = owner.host().password();
            if (pw == null || pw.isEmpty()) return true;
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] a = md.digest(given.getBytes(StandardCharsets.UTF_8));
                byte[] w = md.digest(pw.getBytes(StandardCharsets.UTF_8));
                return MessageDigest.isEqual(a, w);
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public JSONObject status() {
            return owner.host().status();
        }

        @Override
        public String apply(Map<String, String> params) {
            return owner.host().apply(params);
        }

        @Override
        public byte[] snapshot() {
            return owner.host().snapshot();
        }

        @Override
        public int rotation() {
            return owner.host().rotation();
        }

        @Override
        public void onAuthed() {
            owner.runOnWebrtc(new Runnable() {
                @Override
                public void run() {
                    enableMedia();
                }
            });
        }

        @Override
        public void onBitrate(final int kbps) {
            owner.runOnWebrtc(new Runnable() {
                @Override
                public void run() {
                    applyBitrate(kbps);
                }
            });
        }

        @Override
        public void closeLater(long delayMs) {
            owner.scheduleOnWebrtc(new Runnable() {
                @Override
                public void run() {
                    end("authentication failed");
                }
            }, delayMs);
        }
    }

    /** SdpObserver with empty defaults. */
    private static class SimpleSdpObserver implements SdpObserver {
        private final String what;

        SimpleSdpObserver(String what) {
            this.what = what;
        }

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String error) {
            Log.w(TAG, what + " create failure: " + error);
        }

        @Override
        public void onSetFailure(String error) {
            Log.w(TAG, what + " set failure: " + error);
        }
    }
}
