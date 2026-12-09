package com.phonecam.cctv;

import android.content.SharedPreferences;

import com.phonecam.protocol.Protocol;
import com.phonecam.protocol.RemotePairing;

import java.net.URI;
import java.security.SecureRandom;

/** Preference keys and helpers for outside access (docs/REMOTE.md section 1). */
final class RemoteSettings {

    static final String KEY_ENABLED = "remote_enabled";
    static final String KEY_DB = "remote_db";
    static final String KEY_TOKEN = "remote_token";
    static final String KEY_TURN_ID = "turn_key_id";
    static final String KEY_TURN_TOKEN = "turn_key_token";

    private static final SecureRandom RANDOM = new SecureRandom();

    private RemoteSettings() {
    }

    /** Returns the database URL without trailing slash, or null if it is not https://host. */
    static String normalizeDb(String raw) {
        if (raw == null) return null;
        String d = raw.trim();
        while (d.endsWith("/")) d = d.substring(0, d.length() - 1);
        if (!d.startsWith("https://")) return null;
        try {
            String host = new URI(d).getHost();
            if (host == null || host.isEmpty()) return null;
        } catch (Exception e) {
            return null;
        }
        return d;
    }

    /** Returns the saved token, creating and saving a new one if there is none (or it is invalid). */
    static String ensureToken(SharedPreferences prefs) {
        String t = prefs.getString(KEY_TOKEN, "");
        if (Protocol.isValidToken(t)) return t;
        return resetToken(prefs);
    }

    /** Creates and saves a new token; every paired viewer has to be paired again. */
    static String resetToken(SharedPreferences prefs) {
        String t = RemotePairing.newToken(RANDOM);
        prefs.edit().putString(KEY_TOKEN, t).apply();
        return t;
    }

    /** True when outside access is switched on and database and token are usable. */
    static boolean isReady(SharedPreferences prefs) {
        return prefs.getBoolean(KEY_ENABLED, false)
                && normalizeDb(prefs.getString(KEY_DB, "")) != null
                && Protocol.isValidToken(prefs.getString(KEY_TOKEN, ""));
    }

    /** The text of the share sheet: a short explanation and the pairing code. */
    static String shareText(String db, String token, String name) {
        String code = RemotePairing.encode(db, token, name);
        return "Pairing code for my PhoneCam camera. In the PhoneCam Viewer app choose "
                + "Add camera > Add by address and paste this code:\n\n" + code;
    }
}
