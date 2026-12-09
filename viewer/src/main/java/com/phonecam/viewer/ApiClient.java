package com.phonecam.viewer;

import com.phonecam.protocol.Protocol;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Map;

/** Blocking HTTP helpers for the camera API. Never call on the main thread. */
public final class ApiClient {
    static final int TIMEOUT_MS = 4000;
    private static final int MAX_BODY = 16 * 1024 * 1024;

    private ApiClient() {
    }

    public static class ApiException extends Exception {
        /** HTTP status, or 0 for network/parse errors. */
        public final int httpCode;

        public ApiException(int httpCode, String message) {
            super(message);
            this.httpCode = httpCode;
        }

        public boolean isAuthError() {
            return httpCode == 401;
        }
    }

    static final class Response {
        final int code;
        final byte[] body;

        Response(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }
    }

    public static JSONObject status(CameraInfo c) throws ApiException {
        return json(c, Protocol.PATH_STATUS);
    }

    /** Status with a custom timeout (used to decide between local and remote mode). */
    public static JSONObject status(CameraInfo c, int timeoutMs) throws ApiException {
        return parse(request(c, Protocol.PATH_STATUS, timeoutMs));
    }

    /**
     * {@code GET /api/remote}. Throws ApiException with httpCode 404 on older cameras (callers
     * ignore that).
     */
    public static JSONObject remote(CameraInfo c) throws ApiException {
        return json(c, Protocol.PATH_REMOTE);
    }

    /**
     * Blocking: refreshes the stored pairing of a camera reached locally. Returns true when
     * {@code cam} was changed (and saved by the caller's choice). Never throws.
     */
    public static boolean refreshRemote(CameraInfo c) {
        try {
            return c.applyRemoteJson(remote(c));
        } catch (ApiException e) {
            return false; // 404 from older cameras, or any other problem: keep what we have
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static JSONObject control(CameraInfo c, Map<String, String> params) throws ApiException {
        return json(c, Protocol.PATH_CONTROL + buildQuery(params));
    }

    public static byte[] snapshot(CameraInfo c) throws ApiException {
        return request(c, Protocol.PATH_SNAPSHOT);
    }

    static String buildQuery(Map<String, String> params) {
        if (params == null || params.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("?");
        boolean first = true;
        try {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (!first) sb.append('&');
                first = false;
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                        .append(URLEncoder.encode(e.getValue(), "UTF-8"));
            }
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return sb.toString();
    }

    private static JSONObject json(CameraInfo c, String pathAndQuery) throws ApiException {
        return parse(request(c, pathAndQuery));
    }

    private static JSONObject parse(byte[] body) throws ApiException {
        try {
            return new JSONObject(new String(body, "UTF-8"));
        } catch (JSONException e) {
            throw new ApiException(0, "Unexpected reply (is this a PhoneCam camera?)");
        } catch (UnsupportedEncodingException e) {
            throw new ApiException(0, e.getMessage());
        }
    }

    private static byte[] request(CameraInfo c, String pathAndQuery) throws ApiException {
        return request(c, pathAndQuery, TIMEOUT_MS);
    }

    private static byte[] request(CameraInfo c, String pathAndQuery, int timeoutMs)
            throws ApiException {
        if (!c.hasLan()) throw new ApiException(0, "No address on the home network");
        Response r;
        try {
            r = get(c.baseUrl() + pathAndQuery, c.authHeader(), timeoutMs);
        } catch (SocketTimeoutException e) {
            throw new ApiException(0, "Timed out");
        } catch (IOException e) {
            String m = e.getMessage();
            throw new ApiException(0, m != null ? m : e.getClass().getSimpleName());
        }
        if (r.code != 200) throw new ApiException(r.code, errorMessage(r));
        return r.body;
    }

    static String errorMessage(Response r) {
        String msg = r.code == 401 ? "Password required or wrong" : "HTTP " + r.code;
        try {
            String err = new JSONObject(new String(r.body, "UTF-8")).optString("error", "");
            if (err.length() > 0) msg += ": " + err;
        } catch (Exception e) {
            // body is not JSON
        }
        return msg;
    }

    /** Plain java.net GET; returns the response whatever the status code is. */
    static Response get(String url, String authHeader, int timeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Connection", "close");
            if (authHeader != null) conn.setRequestProperty("Authorization", authHeader);
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] body = new byte[0];
            if (in != null) {
                try {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        if (out.size() > MAX_BODY) throw new IOException("Reply too large");
                    }
                    body = out.toByteArray();
                } finally {
                    in.close();
                }
            }
            return new Response(code, body);
        } finally {
            conn.disconnect();
        }
    }
}
