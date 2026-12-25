package com.phonecam.viewer;

/**
 * When to change between Home (local) and Away mode (docs/RELIABILITY.md §6.4). Pure Java; all
 * times are from one monotonic clock. Not thread safe.
 */
final class ModeSwitcher {

    static final long FAIL_MS = 10000;
    static final long PROBE_MS = 30000;
    static final long MIN_SWITCH_GAP_MS = 20000;

    enum Action { NONE, GO_AWAY, GO_HOME, PROBE }

    private boolean started;
    private boolean away;
    private boolean canAway;       // the camera has remote pairing
    private boolean canHome;       // the camera has a LAN address
    private long failingSince = -1;
    private long lastProbe;
    private boolean probing;
    private boolean switched;
    private long lastSwitch;

    boolean isStarted() {
        return started;
    }

    /** The initial mode; this is not a switch. */
    void start(boolean away, long now) {
        started = true;
        this.away = away;
        failingSince = -1;
        lastProbe = now;
        probing = false;
    }

    void setCapabilities(boolean hasLan, boolean hasRemote) {
        canHome = hasLan;
        canAway = hasRemote;
    }

    /** Health of the local stream (Home mode only). */
    void localStream(boolean ok, long now) {
        if (!started || away || ok) {
            failingSince = -1;
        } else if (failingSince < 0) {
            failingSince = now;
        }
    }

    /** Call about once a second. GO_AWAY has already been recorded as done when returned. */
    Action tick(long now) {
        if (!started) return Action.NONE;
        if (!away) {
            if (canAway && failingSince >= 0 && now - failingSince >= FAIL_MS && maySwitch(now)) {
                switchTo(true, now);
                return Action.GO_AWAY;
            }
        } else if (canHome && !probing && now - lastProbe >= PROBE_MS) {
            probing = true;
            lastProbe = now;
            return Action.PROBE;
        }
        return Action.NONE;
    }

    /** Result of the local probe asked for by {@link Action#PROBE}. */
    Action probeResult(boolean reachable, long now) {
        probing = false;
        if (!started || !away || !reachable || !maySwitch(now)) return Action.NONE;
        switchTo(false, now);
        return Action.GO_HOME;
    }

    private boolean maySwitch(long now) {
        return !switched || now - lastSwitch >= MIN_SWITCH_GAP_MS;
    }

    private void switchTo(boolean toAway, long now) {
        away = toAway;
        switched = true;
        lastSwitch = now;
        lastProbe = now;
        failingSince = -1;
        probing = false;
    }
}
