package com.phonecam.cctv;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.CapturerObserver;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.MediaConstraints;
import org.webrtc.NV21Buffer;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * One PeerConnectionFactory with the shared video source/track and audio source/track
 * (docs/REMOTE.md section 7). All methods except {@link #pushFrame} must be called on the
 * "webrtc" executor of RemoteAccess.
 */
final class WebRtcEngine {

    private static final String TAG = "PhoneCamCCTV";
    private static final int POOL_MAX = 4;
    private static boolean initialized;

    private final EglBase egl;
    private final JavaAudioDeviceModule audioModule;
    private final PeerConnectionFactory factory;
    private final VideoSource videoSource;
    private final VideoTrack videoTrack;
    private final AudioSource audioSource;
    private final AudioTrack audioTrack;

    private final Object frameLock = new Object();
    private CapturerObserver capturer; // guarded by frameLock; null after dispose
    private final ArrayDeque<byte[]> pool = new ArrayDeque<>();
    private boolean disposed;

    /** PeerConnectionFactory.initialize may only run once per process. */
    private static synchronized void initOnce(Context appContext) {
        if (initialized) return;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .createInitializationOptions());
        initialized = true;
    }

    WebRtcEngine(Context context, boolean withAudio, boolean audioEnabled) {
        Context app = context.getApplicationContext();
        initOnce(app);
        EglBase e = EglBase.create();
        JavaAudioDeviceModule adm = null;
        PeerConnectionFactory f = null;
        try {
            adm = JavaAudioDeviceModule.builder(app).createAudioDeviceModule();
            f = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                    .setVideoEncoderFactory(new DefaultVideoEncoderFactory(e.getEglBaseContext(), true, true))
                    .setVideoDecoderFactory(new DefaultVideoDecoderFactory(e.getEglBaseContext()))
                    .createPeerConnectionFactory();
        } catch (RuntimeException ex) {
            if (f != null) f.dispose();
            if (adm != null) adm.release();
            e.release();
            throw ex;
        }
        egl = e;
        audioModule = adm;
        factory = f;
        videoSource = factory.createVideoSource(false);
        videoTrack = factory.createVideoTrack("phonecam-video", videoSource);
        capturer = videoSource.getCapturerObserver();
        capturer.onCapturerStarted(true);
        if (withAudio) {
            audioSource = factory.createAudioSource(new MediaConstraints());
            audioTrack = factory.createAudioTrack("phonecam-audio", audioSource);
            audioTrack.setEnabled(audioEnabled);
        } else {
            audioSource = null;
            audioTrack = null;
        }
    }

    PeerConnectionFactory factory() {
        return factory;
    }

    VideoTrack videoTrack() {
        return videoTrack;
    }

    /** Null when the microphone is not available. */
    AudioTrack audioTrack() {
        return audioTrack;
    }

    void setAudioEnabled(boolean enabled) {
        if (audioTrack != null) audioTrack.setEnabled(enabled);
    }

    /**
     * Feeds one NV21 preview frame. Copies the data (the camera reuses its buffer). Called on
     * the camera thread: cheap, never blocks on the network.
     */
    void pushFrame(byte[] nv21, int width, int height, int rotation) {
        int size = width * height * 3 / 2;
        if (width <= 0 || height <= 0 || nv21.length < size) return;
        synchronized (frameLock) {
            if (capturer == null) return;
            byte[] copy = take(size);
            System.arraycopy(nv21, 0, copy, 0, size);
            final byte[] owned = copy;
            NV21Buffer buffer = new NV21Buffer(owned, width, height, new Runnable() {
                @Override
                public void run() {
                    give(owned);
                }
            });
            VideoFrame frame = new VideoFrame(buffer, rotation, SystemClock.elapsedRealtimeNanos());
            try {
                capturer.onFrameCaptured(frame);
            } finally {
                frame.release();
            }
        }
    }

    private byte[] take(int size) {
        synchronized (pool) {
            byte[] b = pool.pollFirst();
            if (b != null && b.length == size) return b;
        }
        return new byte[size];
    }

    private void give(byte[] b) {
        synchronized (pool) {
            if (pool.size() < POOL_MAX) pool.addLast(b);
        }
    }

    void dispose() {
        synchronized (frameLock) {
            if (disposed) return;
            disposed = true;
            if (capturer != null) {
                try {
                    capturer.onCapturerStopped();
                } catch (RuntimeException ignored) {
                    // ignore
                }
            }
            capturer = null;
        }
        try {
            if (audioTrack != null) audioTrack.dispose();
            if (audioSource != null) audioSource.dispose();
            videoTrack.dispose();
            videoSource.dispose();
            factory.dispose();
            audioModule.release();
            egl.release();
        } catch (RuntimeException e) {
            Log.w(TAG, "WebRTC dispose failed: " + e);
        }
    }

    /** Maps the ice server JSON array of res/&lt;sid&gt;.ice to WebRTC ice servers. */
    static List<PeerConnection.IceServer> toIceServers(JSONArray array) {
        List<PeerConnection.IceServer> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject s = array.optJSONObject(i);
            if (s == null) continue;
            JSONArray ua = s.optJSONArray("urls");
            if (ua == null || ua.length() == 0) continue;
            List<String> urls = new ArrayList<>();
            for (int k = 0; k < ua.length(); k++) urls.add(ua.optString(k));
            PeerConnection.IceServer.Builder b = PeerConnection.IceServer.builder(urls);
            String user = s.optString("username", "");
            String cred = s.optString("credential", "");
            if (!user.isEmpty()) b.setUsername(user);
            if (!cred.isEmpty()) b.setPassword(cred);
            out.add(b.createIceServer());
        }
        return out;
    }
}
