package com.phonecam.viewer;

import com.phonecam.protocol.Protocol;

import java.util.Collection;

/** Plain-language reasons why Away mode does not work (docs/RELIABILITY.md §6). Pure Java. */
final class Diagnostics {

    /** How far a connection that timed out got (carried as the TIMEOUT detail). */
    static final String NO_OFFER = "no-offer";
    static final String NO_TURN = "no-turn";
    static final String TURN = "turn";

    static final String DENIED = "The camera phone's outside access isn't set up correctly "
            + "(database rules). Open the camera app → Test outside access.";

    private Diagnostics() {
    }

    /** True for the HTTP codes with which Firebase refuses access. */
    static boolean isDenied(int httpCode) {
        return httpCode == 401 || httpCode == 403;
    }

    /** True when any ICE server URL of the offer is a relay ({@code turn:} / {@code turns:}). */
    static boolean hasTurn(Collection<String> urls) {
        for (String u : urls) {
            if (u == null) continue;
            String s = u.trim().toLowerCase(java.util.Locale.US);
            if (s.startsWith("turn:") || s.startsWith("turns:")) return true;
        }
        return false;
    }

    /** {@code offerHasTurn == null}: no offer was received at all. */
    static String timeoutKind(Boolean offerHasTurn) {
        if (offerHasTurn == null) return NO_OFFER;
        return offerHasTurn ? TURN : NO_TURN;
    }

    static String timeout(String kind) {
        if (TURN.equals(kind)) {
            return "Couldn't connect even through the relay. Check the internet on both phones.";
        }
        if (NO_TURN.equals(kind)) {
            return "Couldn't connect directly. Add the Cloudflare relay in the camera app "
                    + "(guide, Part B).";
        }
        return "Couldn't connect: the camera didn't answer. Check the camera app and its "
                + "internet connection.";
    }

    /** @param lastSeenMs {@code cam.online}, 0 or less when missing */
    static String offline(long lastSeenMs, long nowMs) {
        return "Camera is offline — last seen " + RelativeTime.format(lastSeenMs, nowMs);
    }

    /** The camera answered with {@code {"error": detail}}, or a local failure. */
    static String error(String detail) {
        if (detail == null || detail.length() == 0) return "Couldn't connect";
        if (detail.equalsIgnoreCase("busy")) {
            return "Too many people are watching (max " + Protocol.MAX_REMOTE_SESSIONS + ").";
        }
        return "Camera: " + detail;
    }
}
