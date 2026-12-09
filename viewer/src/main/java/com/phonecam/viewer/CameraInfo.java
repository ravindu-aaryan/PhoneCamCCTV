package com.phonecam.viewer;

import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;

/** A saved or discovered camera. */
public class CameraInfo {
    /** Intent extra holding {@link #toJson()}.toString(), used to open ViewerActivity. */
    public static final String EXTRA = "com.phonecam.viewer.CAMERA";

    public String name;
    public String host;
    public int port;
    /** Null when no password is known. */
    public String password;
    public boolean authRequired;
    /** Remote (outside access) pairing, docs/REMOTE.md section 2. Empty/null when not paired. */
    public String remoteDb;
    public String remoteToken;

    public CameraInfo(String name, String host, int port) {
        this.name = name;
        this.host = host;
        this.port = port;
    }

    public CameraInfo copy() {
        CameraInfo c = new CameraInfo(name, host, port);
        c.password = password;
        c.authRequired = authRequired;
        c.remoteDb = remoteDb;
        c.remoteToken = remoteToken;
        return c;
    }

    public boolean hasRemote() {
        return remoteDb != null && remoteDb.length() > 0
                && remoteToken != null && remoteToken.length() > 0;
    }

    /** True when the camera has a LAN address (false for cameras added by pairing code only). */
    public boolean hasLan() {
        return host != null && host.length() > 0;
    }

    /** Camera that is only known through a pairing code (no LAN address). */
    public static CameraInfo remoteOnly(String name, String db, String token) {
        CameraInfo c = new CameraInfo(name, "", 0);
        c.remoteDb = db;
        c.remoteToken = token;
        return c;
    }

    /**
     * Applies a {@code /api/remote} reply. Returns true when the stored pairing changed.
     * {@code {"enabled":false}} clears the pairing; an invalid reply changes nothing.
     */
    public boolean applyRemoteJson(JSONObject o) {
        if (o == null) return false;
        String db = null;
        String token = null;
        if (o.optBoolean("enabled", false)) {
            db = o.optString("db", "");
            token = o.optString("token", "");
            if (!db.startsWith("https://") || !com.phonecam.protocol.Protocol.isValidToken(token)) {
                return false;
            }
        } else if (!o.has("enabled")) {
            return false;
        }
        boolean same = eq(db, remoteDb) && eq(token, remoteToken);
        remoteDb = db;
        remoteToken = token;
        return !same;
    }

    private static boolean eq(String a, String b) {
        if (a == null || a.length() == 0) return b == null || b.length() == 0;
        return a.equals(b);
    }

    public String key() {
        if (!hasLan() && hasRemote()) return "remote:" + remoteToken;
        return host + ":" + port;
    }

    public String baseUrl() {
        return "http://" + host + ":" + port;
    }

    /** "Basic ..." header value, or null when there is no password. */
    public String authHeader() {
        if (password == null || password.length() == 0) return null;
        try {
            byte[] raw = ("viewer:" + password).getBytes("UTF-8");
            return "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP);
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("host", host);
            o.put("port", port);
            if (password != null) o.put("password", password);
            o.put("authRequired", authRequired);
            if (remoteDb != null) o.put("remoteDb", remoteDb);
            if (remoteToken != null) o.put("remoteToken", remoteToken);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    public static CameraInfo fromJson(JSONObject o) {
        CameraInfo c = new CameraInfo(o.optString("name", ""), o.optString("host", ""),
                o.optInt("port", 8080));
        c.password = o.isNull("password") ? null : o.optString("password", null);
        c.authRequired = o.optBoolean("authRequired", false);
        c.remoteDb = o.isNull("remoteDb") ? null : o.optString("remoteDb", null);
        c.remoteToken = o.isNull("remoteToken") ? null : o.optString("remoteToken", null);
        return c;
    }
}
