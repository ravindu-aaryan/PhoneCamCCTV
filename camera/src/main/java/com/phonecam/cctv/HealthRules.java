package com.phonecam.cctv;

import java.util.ArrayList;
import java.util.List;

/**
 * The decisions of docs/RELIABILITY.md sections 3 and 4: warnings, heat protection and watchdog
 * checks. Pure Java (no Android) so it can be tested on a desktop JVM.
 */
final class HealthRules {

    static final String BATTERY_LOW = "battery_low";
    static final String NOT_CHARGING = "not_charging";
    static final String HOT = "hot";
    static final String VERY_HOT = "very_hot";
    static final String CAMERA_RESTARTED = "camera_restarted";
    static final String CRASH_RECOVERED = "crash_recovered";

    static final int BATTERY_LOW_PERCENT = 15;
    static final double HOT_C = 43;
    static final double VERY_HOT_C = 48;
    static final double COOL_AGAIN_C = 40;
    static final long EVENT_WARNING_MS = 10 * 60_000L;
    static final long FRAME_STALL_MS = 20_000;
    static final long REMOTE_ERROR_MS = 2 * 60_000L;
    static final int THROTTLED_FPS = 5;
    static final int THROTTLED_HEIGHT = 480;
    /** Value of "never happened" for event times, and of an unknown temperature. */
    static final int NONE = -1;

    private HealthRules() {
    }

    /** EXTRA_TEMPERATURE (tenths of a degree) to degrees with one decimal, -1 when unknown. */
    static double temperature(int tenths) {
        return tenths <= 0 ? NONE : tenths / 10.0;
    }

    /**
     * @param level          battery percent, -1 when unknown
     * @param plugged        a charger is connected
     * @param tempC          battery temperature, -1 when unknown
     * @param cameraRestart  time of the last watchdog camera restart, or -1
     * @param crashRestart   time of the last crash that was recovered from, or -1
     * @param now            same clock as the two event times
     */
    static List<String> warnings(int level, boolean plugged, double tempC,
                                 long cameraRestart, long crashRestart, long now) {
        List<String> w = new ArrayList<>();
        if (level >= 0 && level <= BATTERY_LOW_PERCENT && !plugged) w.add(BATTERY_LOW);
        // An unknown level means the battery could not be read at all: do not guess.
        if (level >= 0 && !plugged) w.add(NOT_CHARGING);
        if (tempC >= HOT_C) w.add(HOT);
        if (tempC >= VERY_HOT_C) w.add(VERY_HOT);
        if (recent(cameraRestart, now)) w.add(CAMERA_RESTARTED);
        if (recent(crashRestart, now)) w.add(CRASH_RECOVERED);
        return w;
    }

    private static boolean recent(long event, long now) {
        // Event times may be negative (before the last boot); only the exact NONE means never.
        return event != NONE && now - event < EVENT_WARNING_MS;
    }

    /** Heat protection with hysteresis: on at 48 degrees, off only below 40. */
    static boolean throttle(boolean throttled, double tempC) {
        if (tempC == NONE) return throttled;
        if (tempC >= VERY_HOT_C) return true;
        if (tempC < COOL_AGAIN_C) return false;
        return throttled;
    }

    /** The notification text for the most important warning, or null when there is none. */
    static String notificationText(List<String> warnings, boolean throttled, int level,
                                   double tempC) {
        String t = tempC == NONE ? "" : " " + Math.round(tempC) + " °C";
        String s;
        if (throttled) {
            s = "Hot" + t + ", reduced quality";
        } else if (warnings.contains(BATTERY_LOW)) {
            s = "Battery " + level + " %, charger unplugged";
        } else if (warnings.contains(HOT)) {
            s = "Hot" + t;
        } else if (warnings.contains(NOT_CHARGING)) {
            s = "Charger unplugged";
        } else if (warnings.contains(CRASH_RECOVERED)) {
            s = "Recovered from a crash";
        } else if (warnings.contains(CAMERA_RESTARTED)) {
            s = "Camera restarted";
        } else {
            return null;
        }
        return "Running · " + s;
    }

    /** True when the camera should be delivering frames but has not for 20 s. */
    static boolean frameStalled(boolean running, boolean reopening, long lastFrame,
                                long openRequested, long now) {
        return running && !reopening && now - Math.max(lastFrame, openRequested) >= FRAME_STALL_MS;
    }

    /** True when outside access has shown "error" for more than 2 minutes (since -1: it has not). */
    static boolean remoteNeedsRestart(long errorSince, long now) {
        return errorSince != NONE && now - errorSince > REMOTE_ERROR_MS;
    }
}
