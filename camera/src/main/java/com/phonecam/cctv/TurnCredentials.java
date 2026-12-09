package com.phonecam.cctv;

import android.util.Log;

import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Cloudflare TURN credentials (docs/REMOTE.md section 6): fetch, filter, cache.
 * Pure Java (no WebRTC). {@link #get()} blocks on the network: never call it on the main thread.
 */
final class TurnCredentials {

    private static final String TAG = "PhoneCamCCTV";
    private static final long REFRESH_BEFORE_EXPIRY_MS = 6L * 3600 * 1000;
    private static final long RETRY_AFTER_FAILURE_MS = 60_000;

    interface Fetcher {
        /** POSTs the credential request and returns the response body. */
        String fetch(String keyId, String apiToken) throws IOException;
    }

    interface Clock {
        long now();
    }

    private final String keyId;
    private final String apiToken;
    private final Fetcher fetcher;
    private final Clock clock;

    private JSONArray cached;
    private long expiresAtMs;
    private long refreshAtMs;
    private long retryAtMs;
    private volatile boolean relayReady;

    TurnCredentials(String keyId, String apiToken, Fetcher fetcher, Clock clock) {
        this.keyId = keyId == null ? "" : keyId.trim();
        this.apiToken = apiToken == null ? "" : apiToken.trim();
        this.fetcher = fetcher;
        this.clock = clock;
    }

    TurnCredentials(String keyId, String apiToken) {
        this(keyId, apiToken, new HttpFetcher(), new Clock() {
            @Override
            public long now() {
                return System.currentTimeMillis();
            }
        });
    }

    boolean configured() {
        return !keyId.isEmpty() && !apiToken.isEmpty();
    }

    /** True when the last credential request worked (or cached credentials are still valid). */
    boolean relayReady() {
        return relayReady;
    }

    /** The ice server array for res/&lt;sid&gt;.ice. Never throws; STUN only when TURN is unavailable. */
    synchronized JSONArray get() {
        if (!configured()) {
            relayReady = false;
            return stunOnly();
        }
        long now = clock.now();
        if (cached != null && now < refreshAtMs) {
            relayReady = true;
            return cached;
        }
        if (now < retryAtMs) {
            return usableCachedOrStun(now);
        }
        try {
            JSONArray fresh = parseResponse(fetcher.fetch(keyId, apiToken));
            if (!hasRelay(fresh)) throw new JSONException("no TURN server in the response");
            cached = fresh;
            expiresAtMs = now + Protocol.TURN_TTL_SECONDS * 1000L;
            refreshAtMs = expiresAtMs - REFRESH_BEFORE_EXPIRY_MS;
            retryAtMs = 0;
            relayReady = true;
            return fresh;
        } catch (Exception e) {
            Log.w(TAG, "TURN credentials failed: " + e.getMessage());
            retryAtMs = now + RETRY_AFTER_FAILURE_MS;
            return usableCachedOrStun(now);
        }
    }

    private JSONArray usableCachedOrStun(long now) {
        if (cached != null && now < expiresAtMs) {
            relayReady = true;
            return cached;
        }
        relayReady = false;
        return stunOnly();
    }

    // ------------------------------------------------------------------ pure helpers

    static JSONArray stunOnly() {
        try {
            return new JSONArray().put(new JSONObject().put("urls", new JSONArray().put(Protocol.STUN_URL)));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True for a url with port exactly 53 (":53" followed by no further digit), e.g. turn:host:53?x. */
    static boolean isPort53(String url) {
        int from = 0;
        while (true) {
            int i = url.indexOf(":53", from);
            if (i < 0) return false;
            int end = i + 3;
            if (end >= url.length() || !Character.isDigit(url.charAt(end))) return true;
            from = i + 1;
        }
    }

    private static boolean hasRelay(JSONArray servers) {
        for (int i = 0; i < servers.length(); i++) {
            JSONObject s = servers.optJSONObject(i);
            if (s != null && s.has("credential")) return true;
        }
        return false;
    }

    /**
     * Parses the Cloudflare response and returns the filtered array: URLs with port 53 are
     * dropped (port 5349 is kept), servers left without URL are dropped, and the Cloudflare STUN
     * server is added when the response has none.
     */
    static JSONArray parseResponse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        Object ice = root.opt("iceServers");
        JSONArray in;
        if (ice instanceof JSONArray) {
            in = (JSONArray) ice;
        } else if (ice instanceof JSONObject) {
            in = new JSONArray().put(ice);
        } else {
            throw new JSONException("no iceServers in the response");
        }
        JSONArray out = new JSONArray();
        boolean stun = false;
        for (int i = 0; i < in.length(); i++) {
            JSONObject s = in.optJSONObject(i);
            if (s == null) continue;
            JSONArray urls = new JSONArray();
            Object u = s.opt("urls");
            if (u instanceof JSONArray) {
                JSONArray ua = (JSONArray) u;
                for (int k = 0; k < ua.length(); k++) addUrl(urls, ua.getString(k));
            } else if (u instanceof String) {
                addUrl(urls, (String) u);
            }
            if (urls.length() == 0) continue;
            JSONObject o = new JSONObject();
            o.put("urls", urls);
            String user = s.optString("username", "");
            String cred = s.optString("credential", "");
            if (!user.isEmpty()) o.put("username", user);
            if (!cred.isEmpty()) o.put("credential", cred);
            for (int k = 0; k < urls.length(); k++) {
                if (urls.getString(k).startsWith("stun:")) stun = true;
            }
            out.put(o);
        }
        if (out.length() == 0) throw new JSONException("no usable ice servers");
        if (!stun) {
            JSONArray withStun = stunOnly();
            for (int i = 0; i < out.length(); i++) withStun.put(out.get(i));
            return withStun;
        }
        return out;
    }

    private static void addUrl(JSONArray urls, String url) {
        if (url != null && !url.isEmpty() && !isPort53(url)) urls.put(url);
    }

    // ------------------------------------------------------------------ network

    static final class HttpFetcher implements Fetcher {
        @Override
        public String fetch(String keyId, String apiToken) throws IOException {
            URL url = new URL(String.format(Protocol.TURN_CREDENTIALS_URL, keyId));
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            try {
                c.setConnectTimeout(10_000);
                c.setReadTimeout(15_000);
                c.setRequestMethod("POST");
                c.setRequestProperty("Authorization", "Bearer " + apiToken);
                c.setRequestProperty("Content-Type", "application/json");
                byte[] body = ("{\"ttl\": " + Protocol.TURN_TTL_SECONDS + "}")
                        .getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                OutputStream os = c.getOutputStream();
                try {
                    os.write(body);
                } finally {
                    os.close();
                }
                int code = c.getResponseCode();
                if (code / 100 != 2) throw new IOException("HTTP " + code);
                return readAll(c.getInputStream());
            } finally {
                c.disconnect();
            }
        }

        private static String readAll(InputStream in) throws IOException {
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                in.close();
            }
        }
    }
}
