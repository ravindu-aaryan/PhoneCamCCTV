package com.phonecam.cctv;

import com.phonecam.protocol.Protocol;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Validation of control parameters, shared by the HTTP API and the remote data channel. */
final class ControlParams {

    private ControlParams() {
    }

    /** Returns an error message for the first unknown parameter or invalid value, else null. */
    static String validate(Map<String, String> params) {
        for (Map.Entry<String, String> e : params.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            switch (k) {
                case Protocol.P_CAMERA:
                    if (!v.equals(Protocol.CAMERA_BACK) && !v.equals(Protocol.CAMERA_FRONT)) {
                        return "camera must be back or front";
                    }
                    break;
                case Protocol.P_QUALITY: {
                    Integer n = parseInt(v);
                    if (n == null || !Protocol.isValidQuality(n)) {
                        return "quality must be 480, 720 or 1080";
                    }
                    break;
                }
                case Protocol.P_FPS: {
                    Integer n = parseInt(v);
                    if (n == null || !Protocol.isValidFps(n)) {
                        return "fps must be 5, 10, 15, 20 or 30";
                    }
                    break;
                }
                case Protocol.P_TORCH:
                case Protocol.P_PAUSE:
                case Protocol.P_AUDIO:
                    if (!v.equals("0") && !v.equals("1")) return k + " must be 0 or 1";
                    break;
                case Protocol.P_ORIENTATION:
                    if (!v.equals(Protocol.ORIENTATION_AUTO) && !v.equals("0") && !v.equals("90")
                            && !v.equals("180") && !v.equals("270")) {
                        return "orientation must be auto, 0, 90, 180 or 270";
                    }
                    break;
                case Protocol.P_ZOOM: {
                    Integer n = parseInt(v);
                    if (n == null || n < 0) return "zoom must be a non-negative integer";
                    break;
                }
                default:
                    return "Unknown parameter: " + k;
            }
        }
        return null;
    }

    static Integer parseInt(String v) {
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Converts the "params" object of a control message to strings (booleans become 1/0). */
    static Map<String, String> fromJson(JSONObject o) {
        Map<String, String> out = new LinkedHashMap<>();
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = o.opt(k);
            if (v instanceof Boolean) out.put(k, ((Boolean) v) ? "1" : "0");
            else out.put(k, String.valueOf(v));
        }
        return out;
    }
}
