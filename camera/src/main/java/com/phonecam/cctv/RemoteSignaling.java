package com.phonecam.cctv;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The Firebase side of session setup (docs/REMOTE.md sections 3 and 4), without any WebRTC:
 * reads events of the {@code req} stream, decides which request is new, stale or too many,
 * routes answers to sessions and deletes {@code req/<sid>} and {@code res/<sid>} afterwards.
 *
 * <p>Threading: all state lives on the {@code work} executor (must run tasks one at a time, in
 * order). Public methods may be called from any thread; they only queue work. Store calls block,
 * so {@code work} must not be a UI or camera thread.
 */
final class RemoteSignaling {

    private static final String TAG = "PhoneCamCCTV";
    /** On a stream reconnect a request younger than this (by its server timestamp) is new. */
    private static final long FRESH_REQUEST_MS = 40_000;

    /** Firebase writes; paths are relative to the database root. */
    interface Store {
        void put(String path, String json) throws IOException;

        void delete(String path) throws IOException;
    }

    /** What the signaling needs from a session. Methods may be called on any thread. */
    interface Handle {
        void onAnswer(String sdp);

        void close(String reason);
    }

    interface SessionFactory {
        /** Creates a session for a new request. Must return quickly (no blocking work). */
        Handle create(String sid);
    }

    interface Clock {
        long now();
    }

    private static final class Active {
        final Handle handle;
        boolean connected;
        boolean reqDeleted;
        boolean answered;
        ScheduledFuture<?> timeout;

        Active(Handle h) {
            handle = h;
        }
    }

    private final String root;
    private final Store store;
    private final SessionFactory factory;
    private final Executor work;
    private final ScheduledExecutorService timers;
    private final int maxSessions;
    private final long setupTimeoutMs;
    private final long busyCleanupMs;
    private final Clock clock;

    // Only touched on the work executor.
    private final Map<String, Active> active = new HashMap<>();
    private final Set<String> ignored = new HashSet<>();
    private boolean firstPutSeen;
    private boolean shut;

    RemoteSignaling(String root, Store store, SessionFactory factory, Executor work,
                    ScheduledExecutorService timers, int maxSessions, long setupTimeoutMs,
                    long busyCleanupMs, Clock clock) {
        this.root = root;
        this.store = store;
        this.factory = factory;
        this.work = work;
        this.timers = timers;
        this.maxSessions = maxSessions;
        this.setupTimeoutMs = setupTimeoutMs;
        this.busyCleanupMs = busyCleanupMs;
        this.clock = clock;
    }

    private String req(String sid) {
        return root + "/req/" + sid;
    }

    private String res(String sid) {
        return root + "/res/" + sid;
    }

    static boolean isSid(String s) {
        if (s == null || s.length() != 16) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ entry points

    /** An SSE event of the {@code <root>/req} stream. Any thread. */
    void onEvent(final String event, final String path, final String dataJson) {
        post(new Runnable() {
            @Override
            public void run() {
                try {
                    handleEvent(event, path, dataJson);
                } catch (Exception e) {
                    Log.w(TAG, "Signaling event failed: " + e);
                }
            }
        });
    }

    /** The session offer is ready: write {@code res/<sid>}. Any thread. */
    void publishOffer(final String sid, final String offerSdp, final JSONArray ice) {
        post(new Runnable() {
            @Override
            public void run() {
                if (!active.containsKey(sid)) return;
                try {
                    String json = new JSONObject().put("offer", offerSdp).put("ice", ice).toString();
                    store.put(res(sid), json);
                } catch (Exception e) {
                    Log.w(TAG, "Could not publish offer: " + e);
                }
            }
        });
    }

    /** The PeerConnection of the session is connected: remove the mailbox entries. Any thread. */
    void onConnected(final String sid) {
        post(new Runnable() {
            @Override
            public void run() {
                Active a = active.get(sid);
                if (a == null) return;
                a.connected = true;
                cancel(a);
                a.reqDeleted = true;
                deleteBoth(sid);
            }
        });
    }

    /** The session is over (it has disposed itself). Any thread. */
    void onEnded(final String sid) {
        post(new Runnable() {
            @Override
            public void run() {
                Active a = active.remove(sid);
                if (a == null) return;
                cancel(a);
                if (!a.reqDeleted) deleteBoth(sid);
            }
        });
    }

    /** The session could not be set up: tell the viewer, then forget the session. Any thread. */
    void fail(final String sid, final String message) {
        post(new Runnable() {
            @Override
            public void run() {
                Active a = active.remove(sid);
                if (a != null) cancel(a);
                writeErrorAndCleanLater(sid, message);
            }
        });
    }

    /** Closes every session and ignores further events. Any thread. */
    void shutdown() {
        post(new Runnable() {
            @Override
            public void run() {
                shut = true;
                ArrayList<String> sids = new ArrayList<>(active.keySet());
                for (String sid : sids) {
                    Active a = active.remove(sid);
                    cancel(a);
                    try {
                        a.handle.close("remote access stopped");
                    } catch (Exception e) {
                        Log.w(TAG, "Session close failed: " + e);
                    }
                }
            }
        });
    }

    /** Number of sessions in setup or running. Only for the work executor and tests. */
    int activeCount() {
        return active.size();
    }

    // ------------------------------------------------------------------ event handling

    private void post(Runnable r) {
        try {
            work.execute(r);
        } catch (RuntimeException e) {
            // executor already shut down
        }
    }

    private static String[] segments(String path) {
        ArrayList<String> out = new ArrayList<>();
        for (String s : path.split("/")) if (!s.isEmpty()) out.add(s);
        return out.toArray(new String[0]);
    }

    private static Object parse(String dataJson) {
        if (dataJson == null) return JSONObject.NULL;
        try {
            return new JSONArray("[" + dataJson + "]").get(0);
        } catch (JSONException e) {
            return JSONObject.NULL;
        }
    }

    private void handleEvent(String event, String path, String dataJson) {
        if (shut || path == null) return;
        if (!event.equals("put") && !event.equals("patch")) return;
        String[] seg = segments(path);
        Object value = parse(dataJson);
        if (seg.length == 0) {
            if (!(value instanceof JSONObject)) {
                if (event.equals("put")) {
                    if (!firstPutSeen) firstPutSeen = true;
                    else reconcileMissing(new JSONObject());
                }
                return;
            }
            JSONObject all = (JSONObject) value;
            if (event.equals("put")) {
                if (!firstPutSeen) {
                    firstPutSeen = true;
                    deleteStale(all);
                } else {
                    reconcile(all);
                }
            } else {
                Iterator<String> it = all.keys();
                ArrayList<String> keys = new ArrayList<>();
                while (it.hasNext()) keys.add(it.next());
                for (String k : keys) handleChild(k, all.opt(k), false);
            }
        } else if (seg.length == 1) {
            handleChild(seg[0], value, false);
        } else if (seg.length == 2 && seg[1].equals("answer")) {
            if (value instanceof String) deliverAnswer(seg[0], (String) value);
        }
    }

    /** First full put: everything in the mailbox is left over from before: delete and ignore. */
    private void deleteStale(JSONObject all) {
        Iterator<String> it = all.keys();
        ArrayList<String> keys = new ArrayList<>();
        while (it.hasNext()) keys.add(it.next());
        for (String sid : keys) {
            if (!isSid(sid)) continue;
            remember(sid);
            deleteBoth(sid);
        }
    }

    /** Full put after a reconnect of the stream: sessions in progress stay, newcomers are checked. */
    private void reconcile(JSONObject all) {
        Iterator<String> it = all.keys();
        ArrayList<String> keys = new ArrayList<>();
        while (it.hasNext()) keys.add(it.next());
        for (String sid : keys) handleChild(sid, all.opt(sid), true);
        reconcileMissing(all);
    }

    /** Sessions in setup whose request has vanished: the viewer gave up. */
    private void reconcileMissing(JSONObject all) {
        for (String sid : new ArrayList<>(active.keySet())) {
            Active a = active.get(sid);
            if (!all.has(sid) && !a.reqDeleted && !a.connected) abandoned(sid);
        }
    }

    private void handleChild(String sid, Object v, boolean snapshot) {
        if (!isSid(sid)) return;
        Active a = active.get(sid);
        if (v == null || v == JSONObject.NULL) {
            ignored.remove(sid);
            if (a != null && !a.reqDeleted && !a.connected) abandoned(sid);
            return;
        }
        if (!(v instanceof JSONObject)) return;
        JSONObject o = (JSONObject) v;
        Object answer = o.opt("answer");
        if (a != null) {
            if (answer instanceof String) deliverAnswer(sid, (String) answer);
            return;
        }
        if (ignored.contains(sid)) return;
        if (answer != null) {
            // An answer for a session we do not know (we restarted): clean up.
            remember(sid);
            deleteBoth(sid);
            return;
        }
        if (snapshot && !isFresh(o)) {
            remember(sid);
            deleteBoth(sid);
            return;
        }
        if (active.size() >= maxSessions) {
            remember(sid);
            writeErrorAndCleanLater(sid, "busy");
            return;
        }
        startSession(sid);
    }

    private boolean isFresh(JSONObject o) {
        Object t = o.opt("t");
        if (!(t instanceof Number)) return true;
        return clock.now() - ((Number) t).longValue() <= FRESH_REQUEST_MS;
    }

    private void remember(String sid) {
        if (ignored.size() > 200) ignored.clear();
        ignored.add(sid);
    }

    private void startSession(final String sid) {
        Handle h;
        try {
            h = factory.create(sid);
        } catch (Exception e) {
            Log.w(TAG, "Could not create session: " + e);
            remember(sid);
            writeErrorAndCleanLater(sid, "Camera could not start the connection");
            return;
        }
        Active a = new Active(h);
        active.put(sid, a);
        try {
            a.timeout = timers.schedule(new Runnable() {
                @Override
                public void run() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            setupTimeout(sid);
                        }
                    });
                }
            }, setupTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            // timers shut down: stopping anyway
        }
    }

    private void deliverAnswer(String sid, String sdp) {
        Active a = active.get(sid);
        if (a == null || a.answered) return;
        a.answered = true;
        try {
            a.handle.onAnswer(sdp);
        } catch (Exception e) {
            Log.w(TAG, "Answer failed: " + e);
        }
    }

    private void setupTimeout(String sid) {
        Active a = active.get(sid);
        if (a == null || a.connected) return;
        active.remove(sid);
        a.reqDeleted = true;
        deleteBoth(sid);
        try {
            a.handle.close("no connection after setup timeout");
        } catch (Exception e) {
            Log.w(TAG, "Session close failed: " + e);
        }
    }

    private void abandoned(String sid) {
        Active a = active.remove(sid);
        if (a == null) return;
        cancel(a);
        deleteBoth(sid);
        try {
            a.handle.close("viewer gave up");
        } catch (Exception e) {
            Log.w(TAG, "Session close failed: " + e);
        }
    }

    private void writeErrorAndCleanLater(final String sid, String message) {
        remember(sid);
        try {
            store.put(res(sid), new JSONObject().put("error", message).toString());
        } catch (Exception e) {
            Log.w(TAG, "Could not write error: " + e);
        }
        try {
            timers.schedule(new Runnable() {
                @Override
                public void run() {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            deleteBoth(sid);
                            ignored.remove(sid);
                        }
                    });
                }
            }, busyCleanupMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            deleteBoth(sid);
        }
    }

    private void cancel(Active a) {
        if (a.timeout != null) a.timeout.cancel(false);
    }

    private void deleteBoth(String sid) {
        try {
            store.delete(req(sid));
        } catch (Exception e) {
            Log.w(TAG, "Could not delete request: " + e);
        }
        try {
            store.delete(res(sid));
        } catch (Exception e) {
            Log.w(TAG, "Could not delete response: " + e);
        }
    }
}
