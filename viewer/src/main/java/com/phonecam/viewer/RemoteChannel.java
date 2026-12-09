package com.phonecam.viewer;

import com.phonecam.protocol.Protocol;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Map;

/**
 * Viewer side of the "ctl" data channel protocol (docs/REMOTE.md section 5). Pure Java: no
 * WebRTC types, so it can be unit tested. Not thread safe: call everything from one thread (the
 * session's WebRTC executor).
 */
public final class RemoteChannel {

    /** Sends a text message over the channel. Returns false when it could not be sent. */
    public interface Sink {
        boolean sendText(String json);
    }

    public interface Listener {
        /** Auth finished. After ok == false the camera closes the session. */
        void onAuth(boolean ok);

        void onStatus(JSONObject status);

        /** A complete snapshot. {@code rotation} is clockwise degrees (0/90/180/270). */
        void onSnapshot(int id, byte[] jpeg, int rotation);

        /** Camera or protocol error. {@code snapshot} is true when it ended a snapshot transfer. */
        void onError(String message, boolean snapshot);
    }

    /** Snapshots that take longer than this after the request are abandoned. */
    static final long SNAPSHOT_TIMEOUT_MS = 20000;
    /** Largest snapshot accepted. */
    static final int MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024;

    private final Sink sink;
    private final Listener listener;
    private final String password;
    private final int bitrateKbps;

    private boolean authSent;
    private boolean authed;

    private int nextSnapshotId = 1;
    private int pendingId = -1;          // requested, waiting for snap-begin
    private long pendingSince;
    private int activeId = -1;           // between snap-begin and snap-end
    private int activeSize;
    private int activeRotation;
    private ByteArrayOutputStream activeData;

    public RemoteChannel(Sink sink, Listener listener, String password, int bitrateKbps) {
        this.sink = sink;
        this.listener = listener;
        this.password = password == null ? "" : password;
        this.bitrateKbps = bitrateKbps;
    }

    public boolean isAuthed() {
        return authed;
    }

    // ---- message builders (static, for tests) ----

    static String authMessage(String password) {
        return obj("op", "auth").putSafe("password", password == null ? "" : password).toString();
    }

    static String bitrateMessage(int kbps) {
        JSONObject o = new JSONObject();
        try {
            o.put("op", "bitrate");
            o.put("kbps", kbps);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o.toString();
    }

    static String controlMessage(Map<String, String> params) {
        JSONObject o = new JSONObject();
        JSONObject p = new JSONObject();
        try {
            for (Map.Entry<String, String> e : params.entrySet()) p.put(e.getKey(), e.getValue());
            o.put("op", "control");
            o.put("params", p);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o.toString();
    }

    static String snapshotMessage(int id) {
        JSONObject o = new JSONObject();
        try {
            o.put("op", "snapshot");
            o.put("id", id);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o.toString();
    }

    /** Small helper so builders stay one-liners. */
    private static final class Obj {
        final JSONObject o = new JSONObject();

        Obj putSafe(String k, String v) {
            try {
                o.put(k, v);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return this;
        }

        @Override
        public String toString() {
            return o.toString();
        }
    }

    private static Obj obj(String k, String v) {
        return new Obj().putSafe(k, v);
    }

    // ---- outgoing ----

    /** Channel opened: the auth message MUST be the first thing sent. */
    public void onOpen() {
        if (authSent) return;
        authSent = true;
        sink.sendText(authMessage(password));
    }

    public void requestStatus() {
        if (authed) sink.sendText("{\"op\":\"status\"}");
    }

    /** Returns false when not (yet) authenticated or not sent. */
    public boolean sendControl(Map<String, String> params) {
        return authed && sink.sendText(controlMessage(params));
    }

    public boolean sendBitrate(int kbps) {
        return authed && sink.sendText(bitrateMessage(kbps));
    }

    /** Requests a snapshot; returns its id, or -1 when it cannot be requested now. */
    public int requestSnapshot(long nowMs) {
        if (!authed || pendingId >= 0 || activeId >= 0) return -1;
        int id = nextSnapshotId++;
        if (!sink.sendText(snapshotMessage(id))) return -1;
        pendingId = id;
        pendingSince = nowMs;
        return id;
    }

    public boolean snapshotInProgress() {
        return pendingId >= 0 || activeId >= 0;
    }

    /** Call periodically; abandons a snapshot that takes too long. */
    public void checkTimeouts(long nowMs) {
        if (snapshotInProgress() && nowMs - pendingSince > SNAPSHOT_TIMEOUT_MS) {
            resetSnapshot();
            listener.onError("Snapshot timed out", true);
        }
    }

    private void resetSnapshot() {
        pendingId = -1;
        activeId = -1;
        activeData = null;
    }

    // ---- incoming ----

    public void onText(String text) {
        JSONObject m;
        try {
            m = new JSONObject(text);
        } catch (JSONException e) {
            return; // not for us
        }
        String op = m.optString("op", "");
        if (op.equals("auth")) {
            boolean ok = m.optBoolean("ok", false);
            if (ok && !authed) {
                authed = true;
                // right after auth: data saver bitrate, then the first status
                sink.sendText(bitrateMessage(bitrateKbps));
                sink.sendText("{\"op\":\"status\"}");
            }
            listener.onAuth(ok);
        } else if (op.equals("status")) {
            JSONObject st = m.optJSONObject("status");
            if (st != null) listener.onStatus(st);
        } else if (op.equals("snap-begin")) {
            onSnapBegin(m);
        } else if (op.equals("snap-end")) {
            onSnapEnd(m);
        } else if (op.equals("error")) {
            boolean snap = snapshotInProgress();
            if (snap) resetSnapshot();
            String e = m.optString("error", "Error");
            listener.onError(e, snap);
        }
    }

    private void onSnapBegin(JSONObject m) {
        int id = m.optInt("id", -1);
        if (id < 0 || id != pendingId) return; // stale
        int size = m.optInt("size", -1);
        if (size < 0 || size > MAX_SNAPSHOT_BYTES) {
            resetSnapshot();
            listener.onError("Bad snapshot size", true);
            return;
        }
        pendingId = -1;
        activeId = id;
        activeSize = size;
        activeRotation = ((m.optInt("rotation", 0) % 360) + 360) % 360;
        activeData = new ByteArrayOutputStream(Math.max(16, size));
    }

    public void onBinary(byte[] chunk) {
        if (activeId < 0 || activeData == null) return; // chunk without begin: ignore
        if (activeData.size() + chunk.length > activeSize) {
            resetSnapshot();
            listener.onError("Snapshot size mismatch (too much data)", true);
            return;
        }
        activeData.write(chunk, 0, chunk.length);
    }

    private void onSnapEnd(JSONObject m) {
        int id = m.optInt("id", -1);
        if (id != activeId || activeData == null) return;
        byte[] data = activeData.toByteArray();
        int rotation = activeRotation;
        int size = activeSize;
        resetSnapshot();
        if (data.length != size) {
            listener.onError("Snapshot incomplete (" + data.length + " of " + size + " bytes)",
                    true);
            return;
        }
        listener.onSnapshot(id, data, rotation);
    }

    /** Quarter turns (0..3) for a rotation in degrees. */
    static int quarterTurns(int degrees) {
        return (((degrees / 90) % 4) + 4) % 4;
    }

    /** Default bitrate for the data saver preference. */
    static int bitrateFor(boolean saver) {
        return saver ? Protocol.DATA_SAVER_KBPS : Protocol.FULL_QUALITY_KBPS;
    }
}
