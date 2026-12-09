package com.phonecam.protocol;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Tiny Firebase Realtime Database REST client (docs/REMOTE.md section 3). String based: JSON in
 * and out as raw text. Uses only {@link HttpURLConnection}; works on Android API 21 and JVM.
 *
 * <p>Threading: get/put/patch/delete block the calling thread (never call on the Android main
 * thread). Stream callbacks run on the stream's own daemon thread.
 */
public final class FirebaseRest {

    /** Opens connections; replaceable in tests. */
    interface ConnectionOpener {
        HttpURLConnection open(URL url) throws IOException;
    }

    public interface Listener {
        /**
         * @param event "put", "patch", "cancel" or "auth_revoked"
         * @param path  path of the change (e.g. "/" or "/abc"), null for cancel/auth_revoked
         * @param dataJson raw JSON text of the data (cancel/auth_revoked: the raw data line)
         */
        void onEvent(String event, String path, String dataJson);

        /** Connection problem; the stream keeps retrying unless closed. */
        void onError(Exception e);
    }

    static final int CONNECT_TIMEOUT_MS = 10_000;
    static final int READ_TIMEOUT_MS = 15_000;
    static final int STREAM_READ_TIMEOUT_MS = 70_000;
    private static final int MAX_REDIRECTS = 3;
    private static final int[] BACKOFF_S = {1, 2, 4, 8, 15};

    private final String base;
    private final ConnectionOpener opener;

    public FirebaseRest(String dbUrl) {
        this(dbUrl, new ConnectionOpener() {
            @Override
            public HttpURLConnection open(URL url) throws IOException {
                return (HttpURLConnection) url.openConnection();
            }
        });
    }

    FirebaseRest(String dbUrl, ConnectionOpener opener) {
        String d = dbUrl.trim();
        while (d.endsWith("/")) d = d.substring(0, d.length() - 1);
        this.base = d;
        this.opener = opener;
    }

    // ------------------------------------------------------------------ JSON helpers

    /** Returns {@code s} as a quoted, escaped JSON string literal. */
    public static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20 || c == ' ' || c == ' ') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    // ------------------------------------------------------------------ one-shot requests

    public String get(String path) throws IOException {
        return request("GET", path, null);
    }

    public void put(String path, String json) throws IOException {
        request("PUT", path, json);
    }

    /** Merge write. Sent as POST + X-HTTP-Method-Override: PATCH (HttpURLConnection has no PATCH). */
    public void patch(String path, String json) throws IOException {
        request("PATCH", path, json);
    }

    public void delete(String path) throws IOException {
        request("DELETE", path, null);
    }

    private URL urlFor(String path) throws IOException {
        String p = path == null ? "/" : path;
        if (!p.startsWith("/")) p = "/" + p;
        String query = "";
        int q = p.indexOf('?');
        if (q >= 0) {
            query = p.substring(q);
            p = p.substring(0, q);
        }
        if (p.equals("/")) p = "/";
        return new URL(base + (p.equals("/") ? "" : p) + (p.equals("/") ? "/.json" : ".json") + query);
    }

    private String request(String method, String path, String body) throws IOException {
        byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = connect(method, urlFor(path), bytes, false, READ_TIMEOUT_MS, null);
        try {
            int code = c.getResponseCode();
            if (code / 100 != 2) throw errorFor(c, code);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    private static FirebaseException errorFor(HttpURLConnection c, int code) {
        String text = "";
        try {
            InputStream es = c.getErrorStream();
            if (es != null) text = readAll(es);
        } catch (IOException ignored) {
            // keep empty
        }
        text = text.trim();
        if (text.length() > 200) text = text.substring(0, 200);
        return new FirebaseException(code, "HTTP " + code + (text.isEmpty() ? "" : ": " + text));
    }

    private static String readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    /**
     * Opens, sends and (following up to 3 redirects) returns a connection whose response code is
     * known and which is not a redirect.
     */
    private HttpURLConnection connect(String method, URL url, byte[] body, boolean sse,
                                      int readTimeout, Stream owner) throws IOException {
        for (int hop = 0; ; hop++) {
            HttpURLConnection c = opener.open(url);
            if (owner != null) {
                owner.current = c;
                if (owner.closed) {
                    c.disconnect();
                    throw new IOException("closed");
                }
            }
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(readTimeout);
            boolean patch = method.equals("PATCH");
            c.setRequestMethod(patch ? "POST" : method);
            if (patch) c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            if (sse) c.setRequestProperty("Accept", "text/event-stream");
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(body.length);
                OutputStream os = c.getOutputStream();
                try {
                    os.write(body);
                } finally {
                    os.close();
                }
            }
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                boolean keepsMethod = code == 307 || code == 308;
                if (loc != null && hop < MAX_REDIRECTS && (keepsMethod || method.equals("GET"))) {
                    c.disconnect();
                    url = new URL(url, loc);
                    continue;
                }
            }
            return c;
        }
    }

    // ------------------------------------------------------------------ streaming

    /** Starts an SSE stream on {@code path}. Callbacks run on a daemon thread. */
    public Stream stream(String path, Listener l) {
        Stream s = new Stream(path, l);
        s.start();
        return s;
    }

    public final class Stream {
        private final String path;
        private final Listener listener;
        private final Object cbLock = new Object();
        volatile boolean closed;
        volatile HttpURLConnection current;
        private final Thread thread;

        Stream(String path, Listener l) {
            this.path = path;
            this.listener = l;
            this.thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "FirebaseRest-stream");
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        /**
         * Stops the stream. After this returns no further callbacks are made (if a callback is
         * running on the stream thread, this waits for it; calling from a callback is fine).
         */
        public void close() {
            closed = true;
            HttpURLConnection c = current;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (RuntimeException ignored) {
                    // ignore
                }
            }
            thread.interrupt();
            synchronized (cbLock) {
                // barrier: waits for a running callback to finish
            }
        }

        private void fireEvent(String ev, String p, String data) {
            synchronized (cbLock) {
                if (!closed) listener.onEvent(ev, p, data);
            }
        }

        private void fireError(Exception e) {
            synchronized (cbLock) {
                if (!closed) listener.onError(e);
            }
        }

        private void loop() {
            int attempt = 0;
            while (!closed) {
                boolean delivered = false;
                boolean stop = false;
                try {
                    URL url = urlFor(path);
                    HttpURLConnection c = connect("GET", url, null, true, STREAM_READ_TIMEOUT_MS, this);
                    int code = c.getResponseCode();
                    if (code / 100 != 2) throw errorFor(c, code);
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    String event = null;
                    StringBuilder data = new StringBuilder();
                    boolean hasData = false;
                    String line;
                    while (!closed && (line = r.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (hasData || event != null) {
                                String ev = event == null ? "message" : event;
                                String d = data.toString();
                                event = null;
                                data.setLength(0);
                                hasData = false;
                                delivered = true;
                                if (dispatch(ev, d)) {
                                    stop = true;
                                    break;
                                }
                            }
                            continue;
                        }
                        if (line.charAt(0) == ':') continue;
                        int colon = line.indexOf(':');
                        String field = colon < 0 ? line : line.substring(0, colon);
                        String value = colon < 0 ? "" : line.substring(colon + 1);
                        if (value.startsWith(" ")) value = value.substring(1);
                        if (field.equals("event")) {
                            event = value;
                        } else if (field.equals("data")) {
                            if (hasData) data.append('\n');
                            data.append(value);
                            hasData = true;
                        }
                    }
                    c.disconnect();
                } catch (IOException e) {
                    if (!closed) fireError(e);
                } catch (RuntimeException e) {
                    if (!closed) fireError(new IOException(e));
                }
                if (stop || closed) return;
                if (delivered) attempt = 0;
                int wait = BACKOFF_S[Math.min(attempt, BACKOFF_S.length - 1)];
                attempt++;
                try {
                    Thread.sleep(wait * 1000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        /** Returns true when the stream must stop. */
        private boolean dispatch(String event, String data) {
            if (event.equals("keep-alive")) return false;
            if (event.equals("cancel") || event.equals("auth_revoked")) {
                fireEvent(event, null, data);
                return true;
            }
            if (event.equals("put") || event.equals("patch")) {
                String[] pd;
                try {
                    pd = parseEnvelope(data);
                } catch (IOException e) {
                    fireError(e);
                    return false;
                }
                fireEvent(event, pd[0], pd[1]);
            }
            return false;
        }
    }

    // ------------------------------------------------------------------ envelope parser

    /** Parses {"path":"/x","data":ANY}; returns {path (or null), raw data JSON}. */
    static String[] parseEnvelope(String s) throws IOException {
        int[] pos = {0};
        skipWs(s, pos);
        if (pos[0] >= s.length() || s.charAt(pos[0]) != '{') throw new IOException("bad event data");
        pos[0]++;
        String path = null;
        String data = null;
        while (true) {
            skipWs(s, pos);
            if (pos[0] >= s.length()) throw new IOException("bad event data");
            char c = s.charAt(pos[0]);
            if (c == '}') break;
            if (c == ',') {
                pos[0]++;
                continue;
            }
            if (c != '"') throw new IOException("bad event data");
            int ks = pos[0];
            skipString(s, pos);
            String key = unescape(s.substring(ks + 1, pos[0] - 1));
            skipWs(s, pos);
            if (pos[0] >= s.length() || s.charAt(pos[0]) != ':') throw new IOException("bad event data");
            pos[0]++;
            skipWs(s, pos);
            int vs = pos[0];
            skipValue(s, pos);
            String raw = s.substring(vs, pos[0]);
            if (key.equals("path")) {
                path = raw.startsWith("\"") ? unescape(raw.substring(1, raw.length() - 1)) : null;
            } else if (key.equals("data")) {
                data = raw;
            }
        }
        if (data == null) throw new IOException("event without data");
        return new String[] {path, data};
    }

    private static void skipWs(String s, int[] pos) {
        while (pos[0] < s.length() && Character.isWhitespace(s.charAt(pos[0]))) pos[0]++;
    }

    /** pos at opening quote; leaves pos after the closing quote. */
    private static void skipString(String s, int[] pos) throws IOException {
        int i = pos[0] + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\') i += 2;
            else if (c == '"') {
                pos[0] = i + 1;
                return;
            } else i++;
        }
        throw new IOException("unterminated string");
    }

    private static void skipValue(String s, int[] pos) throws IOException {
        if (pos[0] >= s.length()) throw new IOException("bad event data");
        char c = s.charAt(pos[0]);
        if (c == '"') {
            skipString(s, pos);
        } else if (c == '{' || c == '[') {
            int depth = 0;
            int i = pos[0];
            while (i < s.length()) {
                char ch = s.charAt(i);
                if (ch == '"') {
                    int[] p = {i};
                    skipString(s, p);
                    i = p[0];
                    continue;
                }
                if (ch == '{' || ch == '[') depth++;
                else if (ch == '}' || ch == ']') {
                    depth--;
                    if (depth == 0) {
                        pos[0] = i + 1;
                        return;
                    }
                }
                i++;
            }
            throw new IOException("unterminated value");
        } else {
            int i = pos[0];
            while (i < s.length()) {
                char ch = s.charAt(i);
                if (ch == ',' || ch == '}' || ch == ']' || Character.isWhitespace(ch)) break;
                i++;
            }
            if (i == pos[0]) throw new IOException("bad event data");
            pos[0] = i;
        }
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'u':
                    if (i + 5 <= s.length()) {
                        try {
                            sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            i += 4;
                            break;
                        } catch (NumberFormatException e) {
                            // fall through to literal
                        }
                    }
                    sb.append('u');
                    break;
                default: sb.append(n);
            }
        }
        return sb.toString();
    }
}
