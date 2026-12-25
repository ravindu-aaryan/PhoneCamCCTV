package com.phonecam.cctv;

/**
 * At most 3 automatic restarts per 10 minutes (docs/RELIABILITY.md section 2). The history is a
 * comma separated list of times, so it fits in a preference. Pure Java.
 */
final class RestartLimiter {

    static final int MAX = 3;
    static final long WINDOW_MS = 10 * 60_000L;

    private RestartLimiter() {
    }

    /**
     * Returns the new history including {@code now} when another restart is allowed, or null when
     * the limit is reached. Damaged entries and times in the future (clock changed) are dropped.
     */
    static String tryAcquire(String history, long now) {
        StringBuilder kept = new StringBuilder();
        int count = 0;
        if (history != null) {
            for (String s : history.split(",")) {
                try {
                    long t = Long.parseLong(s.trim());
                    if (t > now || now - t >= WINDOW_MS) continue;
                    kept.append(t).append(',');
                    count++;
                } catch (NumberFormatException ignored) {
                    // empty or damaged
                }
            }
        }
        if (count >= MAX) return null;
        return kept.append(now).toString();
    }
}
