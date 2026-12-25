package com.phonecam.cctv;

import com.phonecam.protocol.FirebaseException;
import com.phonecam.protocol.Protocol;

import java.io.IOException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The steps of "Test outside access" (docs/RELIABILITY.md section 5). Pure Java; all network
 * access goes through {@link Net}. {@link #run} blocks: never call it on the main thread.
 */
final class OutsideTest {

    /** A non-2xx answer of the relay service. */
    static final class HttpError extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;

        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    /** Firebase paths are relative to the database root; errors are {@link FirebaseException}. */
    interface Net {
        void put(String path, String json) throws IOException;

        String get(String path) throws IOException;

        void delete(String path) throws IOException;

        /** Returns the credential response body; throws {@link HttpError} for a non-2xx answer. */
        String turn(String keyId, String apiToken) throws IOException;
    }

    static final char OK = '✓';
    static final char WARN = '⚠';
    static final char FAIL = '✗';

    static final class Line {
        final char mark;
        final String text;

        Line(char mark, String text) {
            this.mark = mark;
            this.text = text;
        }

        @Override
        public String toString() {
            return mark + " " + text;
        }
    }

    static final class Input {
        String password = "";
        String db = "";
        String token = "";
        String turnKeyId = "";
        String turnKeyToken = "";
        /** RemoteAccess state while the camera runs with outside access, otherwise null. */
        String cameraState;
        long now;
    }

    private OutsideTest() {
    }

    static List<Line> run(Input in, Net net) {
        List<Line> out = new ArrayList<>();
        if (in.password == null || in.password.isEmpty()) {
            out.add(new Line(FAIL, "Set a password — outside access needs one."));
        } else {
            out.add(new Line(OK, "Password set"));
        }

        String host = host(in.db);
        if (host == null) {
            out.add(new Line(FAIL, "Enter the database address. It starts with https:// (Firebase "
                    + "→ Realtime Database → Data)."));
        } else {
            if (isFirebaseHost(host)) {
                out.add(new Line(OK, "Database address looks right"));
            } else {
                out.add(new Line(WARN, "This doesn't look like a Firebase Realtime Database "
                        + "address"));
            }
            firebase(in, net, out);
        }

        relay(in, net, out);

        if (in.cameraState != null) {
            if (in.cameraState.equals("online")) {
                out.add(new Line(OK, "Camera is announcing itself online"));
            } else {
                out.add(new Line(FAIL, "Camera is announcing itself online: not yet (status: "
                        + in.cameraState + ")"));
            }
        }
        return out;
    }

    /** The host of an https URL, or null when the text is not one. */
    static String host(String db) {
        if (db == null || !db.trim().startsWith("https://")) return null;
        try {
            String h = new URI(db.trim()).getHost();
            return h == null || h.isEmpty() ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isFirebaseHost(String host) {
        return host.endsWith(".firebaseio.com") || host.endsWith(".firebasedatabase.app");
    }

    private static void firebase(Input in, Net net, List<Line> out) {
        String path = Protocol.remoteRoot(in.token) + "/diag";
        String written = "{\"t\":" + in.now + "}";
        try {
            net.put(path, written);
            String read = net.get(path);
            if (read != null && written.equals(read.replaceAll("\\s", ""))) {
                out.add(new Line(OK, "Firebase works"));
            } else {
                out.add(new Line(FAIL, "Firebase did not return what was written. Check the "
                        + "database address."));
            }
        } catch (Exception e) {
            out.add(new Line(FAIL, firebaseAdvice(e)));
            return;
        }
        try {
            net.delete(path);
        } catch (Exception ignored) {
            // the test itself succeeded; a left-over diag entry is harmless
        }
    }

    static String firebaseAdvice(Exception e) {
        int code = e instanceof FirebaseException ? ((FirebaseException) e).httpCode : 0;
        String message = String.valueOf(e.getMessage());
        if (code == 401 || code == 403 || message.contains("Permission denied")) {
            return "Firebase refused access: the database rules are not published. Open Realtime "
                    + "Database → Rules, paste the rules from the guide and press Publish.";
        }
        if (code == 404) return "No database at this address.";
        if (code == 423) return "This database is disabled in Firebase.";
        if (code != 0) return "Firebase answered with error " + code + ".";
        if (e instanceof UnknownHostException || e instanceof NoRouteToHostException) {
            return "Database address not found. Copy it again from Firebase → Realtime Database "
                    + "→ Data (top of the page).";
        }
        return "No internet connection on this phone (or Firebase is blocked on this network).";
    }

    private static void relay(Input in, Net net, List<Line> out) {
        String id = in.turnKeyId == null ? "" : in.turnKeyId.trim();
        String token = in.turnKeyToken == null ? "" : in.turnKeyToken.trim();
        if (id.isEmpty() || token.isEmpty()) {
            out.add(new Line(WARN, "No relay set. Watching from outside will often fail on mobile "
                    + "data. Add the Cloudflare TURN key (guide, Part B)."));
            return;
        }
        try {
            String body = net.turn(id, token);
            int servers = count(body, "\"urls\"");
            if (servers == 0 || !body.contains("\"credential\"")) {
                out.add(new Line(FAIL, "Cloudflare answered without a relay server."));
            } else {
                out.add(new Line(OK, "Relay ready (" + servers + " servers)"));
            }
        } catch (HttpError e) {
            if (e.code == 401 || e.code == 403) {
                out.add(new Line(FAIL, "Cloudflare rejected the API token."));
            } else if (e.code == 404) {
                out.add(new Line(FAIL, "Cloudflare TURN key ID not found."));
            } else {
                out.add(new Line(FAIL, "Cloudflare answered with error " + e.code + "."));
            }
        } catch (Exception e) {
            out.add(new Line(FAIL, "Could not reach Cloudflare. Check the internet connection."));
        }
    }

    private static int count(String s, String part) {
        int n = 0;
        for (int i = s.indexOf(part); i >= 0; i = s.indexOf(part, i + part.length())) n++;
        return n;
    }
}
