package com.phonecam.viewer;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;

/**
 * Plays the camera's live sound ({@code GET /audio}) with low latency.
 * Listener callbacks arrive on the main thread and never after {@link #stop()}.
 * Create a new instance per start; an instance is not restartable after stop().
 */
public class AudioPlayer {

    public static final int CONNECTING = 0;
    public static final int PLAYING = 1;
    /** HTTP 503: sound is off at the camera or it has no microphone. Retries every 5 s. */
    public static final int UNAVAILABLE = 2;
    /** HTTP 401: retrying stopped. */
    public static final int AUTH_FAILED = 3;
    public static final int ERROR = 4;

    public interface Listener {
        void onAudioState(int state, String message);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final String url;
    private final String authHeader;
    private volatile Listener listener;
    private AudioStreamLoop loop;   // main thread only
    private boolean stopped;

    public AudioPlayer(String url, String authHeader) {
        this.url = url;
        this.authHeader = authHeader;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void start() {
        if (loop != null || stopped) return;
        AudioStreamLoop l = new AudioStreamLoop(url, authHeader, new TrackFactory(),
                new java.util.concurrent.Executor() {
                    @Override
                    public void execute(Runnable r) {
                        MAIN.post(r);
                    }
                },
                new AudioStreamLoop.Events() {
                    @Override
                    public void onAudioState(int state, String message) {
                        Listener cb = listener;
                        if (cb != null) cb.onAudioState(state, message);
                    }
                });
        loop = l;
        Thread t = new Thread(l, "AudioPlayer");
        t.setDaemon(true);
        t.start();
    }

    /** Returns immediately; the connection is closed on a helper thread. */
    public void stop() {
        stopped = true;
        AudioStreamLoop l = loop;
        loop = null;
        if (l != null) l.cancel();
    }

    public boolean isRunning() {
        AudioStreamLoop l = loop;
        return l != null && !l.isCancelled();
    }

    // ---- AudioTrack sink ----

    private static final class TrackFactory implements AudioStreamLoop.SinkFactory {
        @Override
        @SuppressWarnings("deprecation")
        public AudioStreamLoop.Sink open(int rate, int channels) throws IOException {
            int cfg = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int frameBytes = 2 * channels;
            int min = AudioTrack.getMinBufferSize(rate, cfg, AudioFormat.ENCODING_PCM_16BIT);
            // room for the 300 ms we allow queued plus one read chunk
            int want = AudioStreamLoop.framesForMs(400, rate) * frameBytes;
            int size = Math.max(min, want);
            size -= size % frameBytes;
            AudioTrack t;
            try {
                t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, cfg,
                        AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM);
            } catch (RuntimeException e) {
                throw new IOException("Cannot open audio output: " + e.getMessage());
            }
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                try {
                    t.release();
                } catch (RuntimeException ignored) {
                }
                throw new IOException("Audio output not available");
            }
            return new TrackSink(t, frameBytes);
        }
    }

    private static final class TrackSink implements AudioStreamLoop.Sink {
        private final AudioTrack track;
        private final int frameBytes;
        private long framesWritten;

        TrackSink(AudioTrack track, int frameBytes) {
            this.track = track;
            this.frameBytes = frameBytes;
        }

        @Override
        public long pendingFrames() {
            return AudioStreamLoop.pendingFrames(framesWritten, track.getPlaybackHeadPosition());
        }

        @Override
        public void write(byte[] data, int off, int len) throws IOException {
            int done = 0;
            while (done < len) {
                int w = track.write(data, off + done, len - done);
                if (w <= 0) throw new IOException("AudioTrack write failed (" + w + ")");
                done += w;
            }
            framesWritten += len / frameBytes;
        }

        @Override
        public void play() {
            track.play();
        }

        @Override
        public void release() {
            try {
                track.pause();
                track.flush();
            } catch (RuntimeException ignored) {
            }
            track.release();
        }
    }
}
