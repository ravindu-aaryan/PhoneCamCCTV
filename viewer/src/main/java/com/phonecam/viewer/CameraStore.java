package com.phonecam.viewer;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Saved cameras, stored as one JSON array string in SharedPreferences. */
public final class CameraStore {
    private static final String PREFS = "cameras";
    private static final String KEY = "list";

    private CameraStore() {
    }

    public static synchronized List<CameraInfo> load(Context ctx) {
        List<CameraInfo> out = new ArrayList<CameraInfo>();
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String s = p.getString(KEY, null);
        if (s == null) return out;
        try {
            JSONArray a = new JSONArray(s);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) {
                    CameraInfo c = CameraInfo.fromJson(o);
                    if (c.hasLan() || c.hasRemote()) out.add(c);
                }
            }
        } catch (Exception e) {
            // corrupt data: behave as empty
        }
        return out;
    }

    /** Inserts or replaces by key; the saved camera becomes the first one. */
    public static synchronized void save(Context ctx, CameraInfo cam) {
        List<CameraInfo> list = load(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            CameraInfo o = list.get(i);
            if (o.key().equals(cam.key())) {
                list.remove(i);
            } else if (cam.hasLan() && cam.hasRemote() && !o.hasLan() && o.hasRemote()
                    && o.remoteToken.equals(cam.remoteToken)) {
                list.remove(i); // pairing-code-only entry is merged into the LAN camera
            }
        }
        list.add(0, cam.copy());
        write(ctx, list);
    }

    public static synchronized void remove(Context ctx, String key) {
        List<CameraInfo> list = load(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).key().equals(key)) list.remove(i);
        }
        write(ctx, list);
    }

    private static void write(Context ctx, List<CameraInfo> list) {
        JSONArray a = new JSONArray();
        for (CameraInfo c : list) a.put(c.toJson());
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, a.toString()).apply();
    }
}
