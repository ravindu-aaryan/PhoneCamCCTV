package com.phonecam.cctv;

import android.util.Base64;

import com.phonecam.protocol.Protocol;
import com.phonecam.protocol.WavFormat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Very small HTTP server for the local network.
 *   /              viewer page
 *   /video         live MJPEG stream
 *   /snapshot.jpg  single still image
 *   /torch?on=1|0  switch the flashlight (legacy, used by the browser page)
 *   /api/status    status JSON        (docs/PROTOCOL.md section 3)
 *   /api/control   change settings    (docs/PROTOCOL.md section 3)
 *   /audio         live sound, streaming WAV (docs/PROTOCOL.md section 5)
 */
public final class MjpegServer {

    public interface Controls {
        /** Returns false if the phone has no flashlight for the active camera. */
        boolean setTorch(boolean on);

        /** Current status as described in docs/PROTOCOL.md section 3a. Safe from any thread. */
        JSONObject status();

        /**
         * Applies already validated control parameters (keys are Protocol.P_* names) in the
         * order of the spec. Returns an error message, or null on success.
         */
        String apply(Map<String, String> params);

        /** True when sound is switched on and can work (permission, microphone). */
        boolean audioReady();
    }

    private static final int MAX_CLIENTS = 12;
    private static final String BOUNDARY = Protocol.BOUNDARY;

    private final int port;
    private final String password;
    private final FrameHub hub;
    private final AudioHub audioHub;
    private final Controls controls;
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());

    private volatile boolean running;
    private ServerSocket serverSocket;

    public MjpegServer(int port, String password, FrameHub hub, AudioHub audioHub,
                       Controls controls) {
        this.port = port;
        this.password = password == null ? "" : password;
        this.hub = hub;
        this.audioHub = audioHub;
        this.controls = controls;
    }

    public void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        serverSocket = ss;
        running = true;
        Thread t = new Thread(this::acceptLoop, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        closeQuietly(serverSocket);
        Socket[] open;
        synchronized (clients) {
            open = clients.toArray(new Socket[0]);
        }
        for (Socket s : open) closeQuietly(s);
    }

    private void acceptLoop() {
        while (running) {
            final Socket s;
            try {
                s = serverSocket.accept();
            } catch (IOException e) {
                if (running) continue;
                return;
            }
            if (clients.size() >= MAX_CLIENTS) {
                closeQuietly(s);
                continue;
            }
            clients.add(s);
            Thread t = new Thread(() -> {
                try {
                    handle(s);
                } catch (Exception ignored) {
                    // client went away
                } finally {
                    clients.remove(s);
                    closeQuietly(s);
                }
            }, "http-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void handle(Socket s) throws Exception {
        s.setSoTimeout(10_000);
        s.setTcpNoDelay(true);
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);

        String requestLine = readLine(in);
        if (requestLine == null) return;
        String auth = null;
        for (int i = 0; i < 100; i++) {
            String line = readLine(in);
            if (line == null || line.isEmpty()) break;
            if (line.regionMatches(true, 0, "Authorization:", 0, 14)) {
                auth = line.substring(14).trim();
            }
        }

        String[] parts = requestLine.split(" ");
        if (parts.length < 2 || !(parts[0].equals("GET") || parts[0].equals("HEAD"))) {
            sendText(out, "405 Method Not Allowed", "Method not allowed", null);
            return;
        }
        boolean head = parts[0].equals("HEAD");
        String target = parts[1];
        String path = target;
        String query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            path = target.substring(0, q);
            query = target.substring(q + 1);
        }

        if (!password.isEmpty() && !authorised(auth)) {
            sendText(out, "401 Unauthorized", "Password required",
                    "WWW-Authenticate: Basic realm=\"" + Protocol.AUTH_REALM + "\", charset=\"UTF-8\"\r\n");
            return;
        }

        if (path.equals("/") || path.equals("/index.html")) {
            send(out, "200 OK", "text/html; charset=utf-8",
                    ViewerPage.HTML.getBytes(StandardCharsets.UTF_8), null, head);
        } else if (path.equals(Protocol.PATH_VIDEO)) {
            if (head) {
                send(out, "200 OK", "multipart/x-mixed-replace; boundary=" + BOUNDARY,
                        new byte[0], null, true);
            } else {
                stream(s, out);
            }
        } else if (path.equals(Protocol.PATH_SNAPSHOT)) {
            long before = hub.currentSeq();
            hub.requestSnapshot();
            FrameHub.Frame f = hub.await(before, 3000);
            if (f == null) f = hub.latest();
            if (f == null) {
                sendText(out, "503 Service Unavailable", "Camera not ready", null);
            } else {
                send(out, "200 OK", "image/jpeg", f.jpeg, null, head);
            }
        } else if (path.equals(Protocol.PATH_AUDIO)) {
            if (controls == null || !controls.audioReady()) {
                sendText(out, "503 Service Unavailable", "Sound is off or not available", null);
            } else if (head) {
                send(out, "200 OK", "audio/wav", new byte[0], null, true);
            } else {
                streamAudio(s, out);
            }
        } else if (path.equals("/torch")) {
            boolean on = query.contains("on=1");
            boolean ok = controls != null && controls.setTorch(on);
            sendText(out, "200 OK", ok ? (on ? "on" : "off") : "unsupported", null);
        } else if (path.equals(Protocol.PATH_STATUS)) {
            if (controls == null) {
                sendJson(out, "503 Service Unavailable", "{\"error\":\"not ready\"}", head);
            } else {
                sendJson(out, "200 OK", controls.status().toString(), head);
            }
        } else if (path.equals(Protocol.PATH_CONTROL)) {
            handleControl(out, query, head);
        } else if (path.equals("/status")) {
            sendText(out, "200 OK", "viewers=" + hub.viewerCount(), null);
        } else {
            sendText(out, "404 Not Found", "Not found", null);
        }
    }

    private void handleControl(OutputStream out, String query, boolean head) throws Exception {
        if (controls == null) {
            sendJson(out, "503 Service Unavailable", "{\"error\":\"not ready\"}", head);
            return;
        }
        Map<String, String> params = new LinkedHashMap<>();
        String error = parseParams(query, params);
        if (error == null) error = validate(params);
        if (error == null) error = controls.apply(params);
        if (error != null) {
            sendJson(out, "400 Bad Request", errorJson(error), head);
        } else {
            sendJson(out, "200 OK", controls.status().toString(), head);
        }
    }

    private static String errorJson(String message) {
        try {
            return new JSONObject().put("error", message).toString();
        } catch (JSONException e) {
            return "{\"error\":\"bad request\"}";
        }
    }

    private static String parseParams(String query, Map<String, String> out) {
        if (query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                out.put(k, v);
            } catch (Exception e) {
                return "Malformed query string";
            }
        }
        return null;
    }

    /** Returns an error message for the first unknown parameter or invalid value, else null. */
    static String validate(Map<String, String> params) {
        for (Map.Entry<String, String> e : params.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            switch (k) {
                case Protocol.P_CAMERA:
                    if (!v.equals(Protocol.CAMERA_BACK) && !v.equals(Protocol.CAMERA_FRONT)) {
                        return "camera must be back or front";
                    }
                    break;
                case Protocol.P_QUALITY: {
                    Integer n = parseInt(v);
                    if (n == null || !Protocol.isValidQuality(n)) {
                        return "quality must be 480, 720 or 1080";
                    }
                    break;
                }
                case Protocol.P_FPS: {
                    Integer n = parseInt(v);
                    if (n == null || !Protocol.isValidFps(n)) {
                        return "fps must be 5, 10, 15, 20 or 30";
                    }
                    break;
                }
                case Protocol.P_TORCH:
                case Protocol.P_PAUSE:
                case Protocol.P_AUDIO:
                    if (!v.equals("0") && !v.equals("1")) return k + " must be 0 or 1";
                    break;
                case Protocol.P_ORIENTATION:
                    if (!v.equals(Protocol.ORIENTATION_AUTO) && !v.equals("0") && !v.equals("90")
                            && !v.equals("180") && !v.equals("270")) {
                        return "orientation must be auto, 0, 90, 180 or 270";
                    }
                    break;
                case Protocol.P_ZOOM: {
                    Integer n = parseInt(v);
                    if (n == null || n < 0) return "zoom must be a non-negative integer";
                    break;
                }
                default:
                    return "Unknown parameter: " + k;
            }
        }
        return null;
    }

    private static Integer parseInt(String v) {
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void sendJson(OutputStream out, String status, String json, boolean head)
            throws IOException {
        send(out, status, "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8), null, head);
    }

    private void stream(Socket s, OutputStream out) throws Exception {
        // Writes should fail fast if the viewer disappears.
        s.setSoTimeout(0);
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n"
                + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                + "Pragma: no-cache\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        hub.viewerJoined();
        try {
            long seq = -1;
            while (running) {
                FrameHub.Frame f = hub.await(seq, 5000);
                if (f == null) continue;
                seq = f.seq;
                out.write(("--" + BOUNDARY + "\r\n"
                        + "Content-Type: image/jpeg\r\n"
                        + "Content-Length: " + f.jpeg.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.write(f.jpeg);
                out.write('\r');
                out.write('\n');
                out.flush();
            }
        } finally {
            hub.viewerLeft();
        }
    }

    private void streamAudio(Socket s, OutputStream out) throws Exception {
        // A small send buffer makes a stalled client block us quickly, so the hub's
        // skip-ahead rule (not the kernel) decides how much old sound is kept.
        s.setSoTimeout(0);
        s.setSendBufferSize(8 * 1024);
        AudioHub.Session session = audioHub.join();
        try {
            int rate = audioHub.awaitSampleRate(session.generation, 3000);
            if (rate <= 0) {
                sendText(out, "503 Service Unavailable", "Sound is not available", null);
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: audio/wav\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(WavFormat.header(rate));
            out.flush();
            long seq = session.seq;
            while (running) {
                AudioHub.Chunk c = audioHub.await(seq, session.generation, 1000);
                if (c == null) {
                    if (audioHub.generation() != session.generation) return;
                    continue;
                }
                seq = c.seq;
                out.write(c.pcm);
                out.flush();
            }
        } finally {
            audioHub.leave();
        }
    }

    private boolean authorised(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            byte[] raw = Base64.decode(header.substring(6).trim(), Base64.DEFAULT);
            String pair = new String(raw, StandardCharsets.UTF_8);
            int colon = pair.indexOf(':');
            if (colon < 0) return false;
            // Any user name is accepted; only the password matters.
            byte[] given = sha256(pair.substring(colon + 1));
            byte[] wanted = sha256(password);
            return MessageDigest.isEqual(given, wanted);
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] sha256(String s) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendText(OutputStream out, String status, String body, String extraHeaders)
            throws IOException {
        send(out, status, "text/plain; charset=utf-8",
                body.getBytes(StandardCharsets.UTF_8), extraHeaders, false);
    }

    private static void send(OutputStream out, String status, String type, byte[] body,
                             String extraHeaders, boolean headOnly) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(status).append("\r\n")
                .append("Content-Type: ").append(type).append("\r\n")
                .append("Content-Length: ").append(body.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Connection: close\r\n");
        if (extraHeaders != null) h.append(extraHeaders);
        h.append("\r\n");
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        if (!headOnly) out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new IOException("header too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}
