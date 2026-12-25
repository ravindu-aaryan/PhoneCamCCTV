package com.phonecam.viewer;

import com.phonecam.protocol.Protocol;

import java.util.Collection;

/** What {@code /p/<token>/cam} says about a camera, as plain values. Pure Java. */
final class Presence {

    final long online;                  // ms since epoch, 0 when missing
    final int battery;                  // -1 when unknown
    final Collection<String> warnings;  // may be null

    Presence(long online, int battery, Collection<String> warnings) {
        this.online = online;
        this.battery = battery;
        this.warnings = warnings;
    }

    /** Camera online if updated in the last 180 s; a timestamp in the future counts as online. */
    static boolean isOnline(long online, long nowMs) {
        return online > 0 && (online > nowMs || nowMs - online < Protocol.PRESENCE_ONLINE_MS);
    }

    /** "🌐 Away ready" / "Offline · last seen 2 h ago". */
    String awayText(long nowMs) {
        return isOnline(online, nowMs) ? "🌐 Away ready"
                : "Offline · last seen " + RelativeTime.format(online, nowMs);
    }

    /** The status part of a camera list row; {@code p} is null while nothing is known. */
    static String listText(boolean atHome, Presence p, long nowMs) {
        String s = atHome ? "Home" : p == null ? "" : p.awayText(nowMs);
        String hints = p == null ? "" : CameraWarnings.listHints(p.warnings, p.battery);
        if (hints.length() > 0) s = s.length() == 0 ? hints : s + "  •  " + hints;
        return s;
    }
}
