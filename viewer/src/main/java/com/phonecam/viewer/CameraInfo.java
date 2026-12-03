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

    public CameraInfo(String name, String host, int port) {
        this.name = name;
        this.host = host;
        this.port = port;
    }

    public CameraInfo copy() {
        CameraInfo c = new CameraInfo(name, host, port);
        c.password = password;
        c.authRequired = authRequired;
        return c;
    }

    public String key() {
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
        return c;
    }
}
