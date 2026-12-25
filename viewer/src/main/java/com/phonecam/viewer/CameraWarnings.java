package com.phonecam.viewer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Warning codes of the camera (docs/RELIABILITY.md sections 4 and 6): banner texts, the
 * "hidden until a new code appears" rule and the hints of the camera list. Pure Java.
 */
final class CameraWarnings {

    private final Set<String> dismissed = new HashSet<String>();
    private final Set<String> current = new HashSet<String>();

    /**
     * Takes the codes of a new status and returns the banner text, or null when there is nothing
     * to show. {@code codes == null} (older camera) means no banner and forgets nothing.
     *
     * @param battery     percent, negative when unknown
     * @param temperature degrees Celsius, -1 or NaN when unknown
     */
    String update(Collection<String> codes, int battery, double temperature) {
        current.clear();
        if (codes == null) return null;
        current.addAll(codes);
        dismissed.retainAll(current); // a code that went away and comes back is new again
        List<String> lines = messages(current, battery, temperature);
        if (lines.isEmpty() || dismissed.containsAll(known(current))) return null;
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(l);
        }
        return sb.toString();
    }

    /** The user tapped ✕. */
    void dismiss() {
        dismissed.addAll(current);
    }

    private static final String[] CODES = {
            "battery_low", "not_charging", "very_hot", "hot", "camera_restarted",
            "crash_recovered"};

    private static Set<String> known(Set<String> codes) {
        Set<String> out = new HashSet<String>(codes);
        Set<String> all = new HashSet<String>();
        for (String c : CODES) all.add(c);
        out.retainAll(all);
        return out;
    }

    /** One line per known code, in a fixed order; unknown codes are ignored. */
    static List<String> messages(Collection<String> codes, int battery, double temperature) {
        List<String> out = new ArrayList<String>();
        String temp = temperature > -1 || temperature < -1
                ? " (" + Math.round(temperature) + " °C)" : "";
        for (String c : CODES) {
            if (!codes.contains(c)) continue;
            if (c.equals("battery_low")) {
                out.add("🔋 Camera phone battery low"
                        + (battery >= 0 ? " (" + battery + " %)" : ""));
            } else if (c.equals("not_charging")) {
                out.add("🔌 Charger unplugged on the camera phone");
            } else if (c.equals("very_hot")) {
                out.add("🌡 Very hot" + temp + " — quality reduced to protect the phone");
            } else if (c.equals("hot")) {
                if (!codes.contains("very_hot")) out.add("🌡 Camera phone is hot" + temp);
            } else if (c.equals("camera_restarted")) {
                out.add("↻ Camera restarted itself a moment ago");
            } else {
                out.add("↻ Camera app recovered from a crash");
            }
        }
        return out;
    }

    /** Battery / heat hints for the camera list, "" when there are no such warnings. */
    static String listHints(Collection<String> codes, int battery) {
        if (codes == null) return "";
        String s = "";
        if (codes.contains("battery_low") || codes.contains("not_charging")) {
            s = battery >= 0 ? "🔋 " + battery + " %" : "🔋";
        }
        if (codes.contains("hot") || codes.contains("very_hot")) {
            s = s.length() == 0 ? "🌡" : s + "  🌡";
        }
        return s;
    }
}
