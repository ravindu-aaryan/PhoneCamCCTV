package com.phonecam.viewer;

import java.util.Map;

/**
 * Relay vs direct detection from WebRTC stats (docs/REMOTE.md section 9). Pure Java: works on
 * plain maps so it can be tested; RemoteViewerSession converts RTCStatsReport into them.
 */
final class RemoteStats {

    private RemoteStats() {
    }

    /** One stats entry: its type ("transport", "candidate-pair", ...) and its members. */
    static final class Entry {
        final String type;
        final Map<String, Object> members;

        Entry(String type, Map<String, Object> members) {
            this.type = type;
            this.members = members;
        }
    }

    /**
     * Returns Boolean.TRUE for relay, Boolean.FALSE for a direct connection, or null when the
     * selected candidate pair cannot be determined (yet). Relay when the local or the remote
     * candidate of the selected pair has {@code candidateType == "relay"}.
     *
     * @param stats stats by id
     */
    static Boolean isRelay(Map<String, Entry> stats) {
        Entry pair = selectedPair(stats);
        if (pair == null) return null;
        Entry local = stats.get(str(pair.members.get("localCandidateId")));
        Entry remote = stats.get(str(pair.members.get("remoteCandidateId")));
        String lt = local == null ? null : str(local.members.get("candidateType"));
        String rt = remote == null ? null : str(remote.members.get("candidateType"));
        if (lt == null && rt == null) return null;
        return "relay".equals(lt) || "relay".equals(rt);
    }

    /** "local host, remote relay" for the selected pair, or null when unknown. */
    static String candidateTypes(Map<String, Entry> stats) {
        Entry pair = selectedPair(stats);
        if (pair == null) return null;
        Entry local = stats.get(str(pair.members.get("localCandidateId")));
        Entry remote = stats.get(str(pair.members.get("remoteCandidateId")));
        String lt = local == null ? null : str(local.members.get("candidateType"));
        String rt = remote == null ? null : str(remote.members.get("candidateType"));
        if (lt == null && rt == null) return null;
        return "local " + lt + ", remote " + rt;
    }

    private static Entry selectedPair(Map<String, Entry> stats) {
        // 1. transport.selectedCandidatePairId
        for (Entry e : stats.values()) {
            if (!"transport".equals(e.type)) continue;
            String id = str(e.members.get("selectedCandidatePairId"));
            if (id != null) {
                Entry p = stats.get(id);
                if (p != null) return p;
            }
        }
        // 2. a succeeded pair that is nominated / selected
        for (Entry e : stats.values()) {
            if (!"candidate-pair".equals(e.type)) continue;
            boolean nominated = bool(e.members.get("nominated")) || bool(e.members.get("selected"));
            boolean ok = "succeeded".equals(str(e.members.get("state")));
            if (nominated && ok) return e;
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static boolean bool(Object o) {
        return o instanceof Boolean && (Boolean) o;
    }
}
