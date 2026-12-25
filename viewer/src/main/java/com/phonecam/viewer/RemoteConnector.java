package com.phonecam.viewer;

import com.phonecam.protocol.FirebaseException;
import com.phonecam.protocol.FirebaseRest;
import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * One connection attempt, viewer side of docs/REMOTE.md section 4 (steps 1, 2, 4, 6): presence
 * check, request in the mailbox, wait for the camera's offer, hand it to a {@link Peer}, publish
 * the answer, give up after the connect timeout. Pure Java (no WebRTC types).
 *
 * <p>All blocking Firebase calls run on this class's own single thread, which also runs the
 * timers. {@link Listener} callbacks are made from that thread or from the stream thread, never
 * while holding the lock; the owner posts them wherever it needs.
 */
public final class RemoteConnector {

    public enum State {
        CHECKING,     // looking at cam.online
        OFFLINE,      // camera not online (terminal; detail = cam.online in ms, "0" if missing)
        DENIED,       // Firebase answered 401/403 or revoked access (terminal)
        WAITING,      // request written, waiting for the offer
        ANSWERING,    // offer received, building the answer
        ANSWERED,     // answer written, waiting for CONNECTED
        CONNECTED,
        ERROR,        // camera said {"error":..} or a local failure (detail = message)
        NETWORK,      // Firebase unreachable (detail = message)
        TIMEOUT       // no CONNECTED in time; req deleted (detail = Diagnostics.timeoutKind)
    }

    public interface Listener {
        void onState(State state, String detail);
    }

    public interface AnswerCallback {
        void onAnswer(String sdp);

        void onFailure(String message);
    }

    /** The WebRTC half. Implemented by RemoteViewerSession. */
    public interface Peer {
        /**
         * Create the PeerConnection with {@code ice} (JSON array of iceServers), apply the offer,
         * create the answer, wait for ICE gathering to complete (max 6 s) and report it. Must not
         * block the caller.
         */
        void answer(String offerSdp, JSONArray ice, AnswerCallback cb);

        void close();
    }

    private final FirebaseRest fb;
    private final String root;
    private final String sid;
    private final Peer peer;
    private final Listener listener;
    private final long connectTimeoutMs;
    private final ScheduledThreadPoolExecutor net;
    private final String token;
    private volatile LogSink log;
    private volatile Boolean offerHasTurn; // null until the offer arrived
    private String lastStreamError;        // stream thread only

    private final Object lock = new Object();
    private State state;
    private boolean finished;          // terminal state reached or cancelled
    private boolean requestWritten;
    private boolean offerHandled;
    private FirebaseRest.Stream stream;
    private ScheduledFuture<?> timeout;
    private JSONObject res = new JSONObject();

    public RemoteConnector(FirebaseRest fb, String token, String sid, Peer peer,
                           Listener listener) {
        this(fb, token, sid, peer, listener, Protocol.VIEWER_CONNECT_TIMEOUT_MS);
    }

    public RemoteConnector(FirebaseRest fb, String token, String sid, Peer peer,
                           Listener listener, long connectTimeoutMs) {
        this.fb = fb;
        this.token = token;
        this.root = Protocol.remoteRoot(token);
        this.sid = sid;
        this.peer = peer;
        this.listener = listener;
        this.connectTimeoutMs = connectTimeoutMs;
        this.net = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "phonecam-remote-net");
                t.setDaemon(true);
                return t;
            }
        });
        this.net.setRemoveOnCancelPolicy(true);
    }

    public String sid() {
        return sid;
    }

    /** Where to write the session log; call before {@link #start()}. */
    public void setLog(LogSink sink) {
        log = sink;
    }

    /** Logs one line; the pairing token never appears in it. */
    private void log(String line) {
        LogSink l = log;
        if (l != null) l.log(line.replace(token, "<token>"));
    }

    /** Ends the attempt for a failed Firebase request: DENIED for 401/403, else NETWORK. */
    private void fail(String what, IOException e, boolean closePeer) {
        log("Error: " + what + " failed: " + msg(e));
        if (isDenied(e)) finish(State.DENIED, null, closePeer);
        else finish(State.NETWORK, msg(e), closePeer);
    }

    private static boolean isDenied(Exception e) {
        return e instanceof FirebaseException
                && Diagnostics.isDenied(((FirebaseException) e).httpCode);
    }

    private String reqPath() {
        return root + "/req/" + sid;
    }

    static boolean isOnline(String camJson, long nowMs) {
        return Presence.isOnline(lastSeen(camJson), nowMs);
    }

    /** {@code cam.online} of the presence JSON, 0 when missing or unreadable. */
    static long lastSeen(String camJson) {
        if (camJson == null) return 0;
        String t = camJson.trim();
        if (t.length() == 0 || t.equals("null")) return 0;
        try {
            return Math.max(0, new JSONObject(t).optLong("online", 0));
        } catch (JSONException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- lifecycle

    /** Starts the attempt (returns immediately). */
    public void start() {
        synchronized (lock) {
            timeout = net.schedule(new Runnable() {
                @Override
                public void run() {
                    onTimeout();
                }
            }, connectTimeoutMs, TimeUnit.MILLISECONDS);
        }
        post(State.CHECKING, null);
        net.execute(new Runnable() {
            @Override
            public void run() {
                begin();
            }
        });
    }

    private void begin() {
        if (isFinished()) return;
        try {
            long seen = lastSeen(fb.get(root + "/cam"));
            long now = System.currentTimeMillis();
            boolean online = Presence.isOnline(seen, now);
            log("Presence: camera " + (online ? "online" : "offline")
                    + " (last seen " + RelativeTime.format(seen, now) + ")");
            if (!online) {
                finish(State.OFFLINE, String.valueOf(seen), false);
                return;
            }
        } catch (IOException e) {
            fail("presence check", e, false);
            return;
        }
        if (isFinished()) return;
        // SSE first, then the request (section 4 step 2)
        FirebaseRest.Stream s = fb.stream(root + "/res/" + sid, new FirebaseRest.Listener() {
            @Override
            public void onEvent(String event, String path, String dataJson) {
                onStreamEvent(event, path, dataJson);
            }

            @Override
            public void onError(Exception e) {
                String m = String.valueOf(e.getMessage());
                if (!m.equals(lastStreamError)) { // it retries often: log each problem once
                    lastStreamError = m;
                    log("Error: listening for the offer: " + m);
                }
                if (isDenied(e)) finish(State.DENIED, null, true);
                // Otherwise the stream retries by itself; the timeout covers a dead network.
            }
        });
        synchronized (lock) {
            if (finished) {
                closeAsync(s);
                return;
            }
            stream = s;
        }
        try {
            fb.put(reqPath(), "{\"t\":{\".sv\":\"timestamp\"},\"v\":" + Protocol.REMOTE_VERSION + "}");
            synchronized (lock) {
                requestWritten = true;
            }
            log("Request sent (session " + sid + ")");
        } catch (IOException e) {
            fail("sending the request", e, false);
            return;
        }
        synchronized (lock) {
            if (finished) {
                // cancelled while the PUT was in flight: clean up the request ourselves
                cleanupAsync();
                return;
            }
            state = State.WAITING;
        }
        post(State.WAITING, null);
    }

    /** The peer connection reached CONNECTED. */
    public void onPeerConnected() {
        FirebaseRest.Stream s;
        synchronized (lock) {
            if (finished) return;
            finished = true;
            state = State.CONNECTED;
            if (timeout != null) timeout.cancel(false);
            s = stream;
            stream = null;
        }
        if (s != null) closeAsync(s);
        post(State.CONNECTED, null);
        net.shutdown();
    }

    /**
     * Stops the attempt without a state callback. Deletes the request unless already connected.
     * Does not close the peer (the owner does that).
     */
    public void cancel() {
        boolean cleanup;
        synchronized (lock) {
            if (finished) {
                net.shutdown();
                return;
            }
            finished = true;
            if (timeout != null) timeout.cancel(false);
            cleanup = true;
        }
        if (cleanup) cleanupAsync();
    }

    /**
     * Closes a stream on a throwaway thread: on some JVM HttpURLConnection implementations
     * disconnect() waits for the blocked reader, so never call it from a thread that matters.
     */
    private static void closeAsync(final FirebaseRest.Stream s) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                s.close();
            }
        }, "phonecam-remote-close");
        t.setDaemon(true);
        t.start();
    }

    private boolean isFinished() {
        synchronized (lock) {
            return finished;
        }
    }

    private void onTimeout() {
        finish(State.TIMEOUT, Diagnostics.timeoutKind(offerHasTurn), true);
    }

    /** Terminal state: close the stream, delete our request, close the peer, report once. */
    private void finish(State s, String detail, boolean closePeer) {
        synchronized (lock) {
            if (finished) return;
            finished = true;
            state = s;
            if (timeout != null) timeout.cancel(false);
        }
        log("Attempt ended: " + s + (detail == null || s == State.OFFLINE ? "" : " (" + detail + ")"));
        if (closePeer) peer.close();
        cleanupAsync();
        post(s, detail);
    }

    /** Closes the stream and deletes req/<sid> (best effort) on the net thread, then stops it. */
    private void cleanupAsync() {
        final FirebaseRest.Stream s;
        final boolean written;
        synchronized (lock) {
            s = stream;
            stream = null;
            written = requestWritten;
        }
        if (s != null) closeAsync(s);
        try {
            net.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        // delete even when the PUT's outcome is unknown; it is harmless
                        fb.delete(reqPath());
                    } catch (IOException e) {
                        // best effort
                    } finally {
                        net.shutdown();
                    }
                }
            });
        } catch (RuntimeException e) {
            // net already shut down
        }
    }

    // ---------------------------------------------------------------- stream events

    private void onStreamEvent(String event, String path, String data) {
        if (event.equals("cancel") || event.equals("auth_revoked")) {
            log("Error: database refused access (" + event + ")");
            finish(State.DENIED, null, true);
            return;
        }
        JSONObject cur;
        synchronized (lock) {
            if (finished || offerHandled) return;
            try {
                applyEvent(event, path == null ? "/" : path, data);
            } catch (JSONException e) {
                return; // ignore unparsable data
            }
            cur = res;
        }
        String error = cur.optString("error", "");
        if (error.length() > 0) {
            finish(State.ERROR, error, true);
            return;
        }
        final String offer = cur.optString("offer", "");
        if (offer.length() == 0) return;
        JSONArray ice = cur.optJSONArray("ice");
        if (ice == null) ice = new JSONArray();
        synchronized (lock) {
            if (finished || offerHandled) return;
            offerHandled = true;
            state = State.ANSWERING;
        }
        List<String> urls = new ArrayList<String>();
        for (RemoteIce.Server server : RemoteIce.parse(ice)) urls.addAll(server.urls);
        boolean relay = Diagnostics.hasTurn(urls);
        offerHasTurn = relay;
        log("Offer received; relay (TURN): " + (relay ? "yes" : "no") + "; ICE servers: " + urls);
        post(State.ANSWERING, null);
        peer.answer(offer, ice, new AnswerCallback() {
            @Override
            public void onAnswer(final String sdp) {
                net.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendAnswer(sdp);
                    }
                });
            }

            @Override
            public void onFailure(String message) {
                log("Error: " + message);
                finish(State.ERROR, message, true);
            }
        });
    }

    /** Keeps {@code res} equal to the subtree at res/<sid> as Firebase streams it. */
    private void applyEvent(String event, String path, String data) throws JSONException {
        Object value = parseValue(data);
        boolean patch = event.equals("patch");
        if (path.equals("/")) {
            if (value instanceof JSONObject) {
                if (patch) {
                    JSONObject v = (JSONObject) value;
                    java.util.Iterator<String> it = v.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        res.put(k, v.get(k));
                    }
                } else {
                    res = (JSONObject) value;
                }
            } else if (!patch) {
                res = new JSONObject();
            }
        } else {
            String key = path.startsWith("/") ? path.substring(1) : path;
            if (key.indexOf('/') >= 0) return; // deeper than we care about
            res.put(key, value);
        }
    }

    private static Object parseValue(String data) throws JSONException {
        String t = data == null ? "null" : data.trim();
        return new JSONArray("[" + t + "]").get(0);
    }

    private void sendAnswer(String sdp) {
        if (isFinished()) return;
        try {
            fb.put(reqPath() + "/answer", FirebaseRest.jsonString(sdp));
            log("Answer sent");
        } catch (IOException e) {
            fail("sending the answer", e, true);
            return;
        }
        boolean changed = false;
        synchronized (lock) {
            if (!finished && state == State.ANSWERING) {
                state = State.ANSWERED;
                changed = true;
            }
        }
        if (changed) post(State.ANSWERED, null);
    }

    private void post(State s, String detail) {
        listener.onState(s, detail);
    }

    private static String msg(IOException e) {
        String m = e.getMessage();
        return m != null ? m : e.getClass().getSimpleName();
    }
}
