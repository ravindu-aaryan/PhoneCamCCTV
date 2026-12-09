package com.phonecam.cctv;

import com.phonecam.protocol.Protocol;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;

/**
 * Messages of the data channel "ctl" (docs/REMOTE.md section 5), independent of WebRTC.
 * Call {@link #onText} and {@link #pushStatus} from one thread at a time (a per-session
 * executor); they may block (control, snapshot).
 */
final class ControlChannel {

    interface Host {
        /** True when no password is set or the given one matches. */
        boolean checkPassword(String given);

        JSONObject status();

        /** Applies validated parameters; returns an error message or null. */
        String apply(Map<String, String> params);

        /** A fresh JPEG, or null when the camera has none. May block a few seconds. */
        byte[] snapshot();

        int rotation();

        /** Authentication succeeded: start sending media. */
        void onAuthed();

        void onBitrate(int kbps);

        /** Close the session after the delay (failed authentication). */
        void closeLater(long delayMs);
    }

    interface Out {
        boolean sendText(String text);

        boolean sendBinary(byte[] data, int offset, int length);

        /** Bytes queued but not yet sent. */
        long bufferedAmount();
    }

    static final int MIN_KBPS = 100;
    static final int MAX_KBPS = 4000;
    private static final long MAX_BUFFERED = 1024 * 1024;
    private static final long BUFFER_WAIT_MS = 10_000;

    private final Host host;
    private final Out out;
    private volatile boolean authed;
    private volatile boolean authFailed;

    ControlChannel(Host host, Out out) {
        this.host = host;
        this.out = out;
    }

    boolean isAuthed() {
        return authed;
    }

    void onText(String text) {
        JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Exception e) {
            return;
        }
        String op = msg.optString("op", "");
        try {
            if (op.equals("auth")) {
                handleAuth(msg);
                return;
            }
            if (!authed) return; // before a successful auth everything else is ignored
            switch (op) {
                case "status":
                    sendStatus();
                    break;
                case "control":
                    handleControl(msg);
                    break;
                case "snapshot":
                    handleSnapshot(msg);
                    break;
                case "bitrate":
                    handleBitrate(msg);
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            sendError("Request failed");
        }
    }

    /** Status push, every 3 seconds while the session is open. */
    void pushStatus() {
        if (!authed) return;
        try {
            sendStatus();
        } catch (Exception ignored) {
            // channel closing
        }
    }

    private void handleAuth(JSONObject msg) throws JSONException {
        if (authed || authFailed) {
            if (authed) out.sendText(new JSONObject().put("op", "auth").put("ok", true).toString());
            return;
        }
        boolean ok = host.checkPassword(msg.optString("password", ""));
        out.sendText(new JSONObject().put("op", "auth").put("ok", ok).toString());
        if (ok) {
            authed = true;
            host.onAuthed();
        } else {
            authFailed = true;
            host.closeLater(1000);
        }
    }

    private void sendStatus() throws JSONException {
        out.sendText(new JSONObject().put("op", "status").put("status", host.status()).toString());
    }

    private void sendError(String message) {
        try {
            out.sendText(new JSONObject().put("op", "error").put("error", message).toString());
        } catch (JSONException ignored) {
            // cannot happen
        }
    }

    private void handleControl(JSONObject msg) throws JSONException {
        JSONObject p = msg.optJSONObject("params");
        if (p == null) {
            sendError("params missing");
            return;
        }
        Map<String, String> params = ControlParams.fromJson(p);
        String error = ControlParams.validate(params);
        if (error == null) error = host.apply(params);
        if (error != null) sendError(error);
        else sendStatus();
    }

    private void handleBitrate(JSONObject msg) {
        int kbps = msg.optInt("kbps", -1);
        if (kbps < 0) return;
        host.onBitrate(Math.max(MIN_KBPS, Math.min(MAX_KBPS, kbps)));
    }

    private void handleSnapshot(JSONObject msg) throws JSONException {
        Object id = msg.opt("id");
        if (id == null) id = 0;
        byte[] jpeg = host.snapshot();
        if (jpeg == null || jpeg.length == 0) {
            sendError("Camera is not ready");
            return;
        }
        out.sendText(new JSONObject().put("op", "snap-begin").put("id", id)
                .put("size", jpeg.length).put("rotation", host.rotation()).toString());
        int chunk = Protocol.SNAPSHOT_CHUNK_BYTES;
        for (int off = 0; off < jpeg.length; off += chunk) {
            int len = Math.min(chunk, jpeg.length - off);
            waitForBuffer();
            if (!out.sendBinary(jpeg, off, len)) {
                sendError("Snapshot could not be sent");
                return;
            }
        }
        out.sendText(new JSONObject().put("op", "snap-end").put("id", id).toString());
    }

    private void waitForBuffer() {
        long waited = 0;
        while (out.bufferedAmount() > MAX_BUFFERED && waited < BUFFER_WAIT_MS) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            waited += 20;
        }
    }
}
