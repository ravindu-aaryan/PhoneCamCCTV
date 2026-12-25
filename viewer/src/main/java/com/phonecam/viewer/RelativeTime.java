package com.phonecam.viewer;

/** "just now", "5 min ago", "2 h ago", "3 days ago" or "never". Pure Java. */
final class RelativeTime {

    private RelativeTime() {
    }

    /** {@code thenMs <= 0} means never; a time in the future (clock skew) counts as just now. */
    static String format(long thenMs, long nowMs) {
        if (thenMs <= 0) return "never";
        long min = (nowMs - thenMs) / 60000;
        if (min < 1) return "just now";
        if (min < 60) return min + " min ago";
        long h = min / 60;
        if (h < 24) return h + " h ago";
        long d = h / 24;
        return d + (d == 1 ? " day ago" : " days ago");
    }
}
