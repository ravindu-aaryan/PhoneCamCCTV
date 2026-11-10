package com.phonecam.cctv;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Very small HTTP server for the local network.
 *   /              viewer page
 *   /video         live MJPEG stream
 *   /snapshot.jpg  single still image
 *   /torch?on=1|0  switch the flashlight
 */
public final class MjpegServer {

    public interface Controls {
        /** Returns false if the phone has no flashlight for the active camera. */
        boolean setTorch(boolean on);
    }

    private static final int MAX_CLIENTS = 12;
    private static final String BOUNDARY = "phonecamframe";

    private final int port;
    private final String password;
    private final FrameHub hub;
    private final Controls controls;
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());

    private volatile boolean running;
    private ServerSocket serverSocket;

    public MjpegServer(int port, String password, FrameHub hub, Controls controls) {
        this.port = port;
        this.password = password == null ? "" : password;
        this.hub = hub;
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
                    "WWW-Authenticate: Basic realm=\"PhoneCam CCTV\", charset=\"UTF-8\"\r\n");
            return;
        }

        if (path.equals("/") || path.equals("/index.html")) {
            send(out, "200 OK", "text/html; charset=utf-8",
                    ViewerPage.HTML.getBytes(StandardCharsets.UTF_8), null, head);
        } else if (path.equals("/video")) {
            if (head) {
                send(out, "200 OK", "multipart/x-mixed-replace; boundary=" + BOUNDARY,
                        new byte[0], null, true);
            } else {
                stream(s, out);
            }
        } else if (path.equals("/snapshot.jpg")) {
            long before = hub.currentSeq();
            hub.requestSnapshot();
            FrameHub.Frame f = hub.await(before, 3000);
            if (f == null) f = hub.latest();
            if (f == null) {
                sendText(out, "503 Service Unavailable", "Camera not ready", null);
            } else {
                send(out, "200 OK", "image/jpeg", f.jpeg, null, head);
            }
        } else if (path.equals("/torch")) {
            boolean on = query.contains("on=1");
            boolean ok = controls != null && controls.setTorch(on);
            sendText(out, "200 OK", ok ? (on ? "on" : "off") : "unsupported", null);
        } else if (path.equals("/status")) {
            sendText(out, "200 OK", "viewers=" + hub.viewerCount(), null);
        } else {
            sendText(out, "404 Not Found", "Not found", null);
        }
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
