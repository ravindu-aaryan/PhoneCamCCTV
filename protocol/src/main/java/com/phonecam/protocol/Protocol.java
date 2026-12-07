package com.phonecam.protocol;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;

/** Shared constants and helpers for the camera and viewer apps. See docs/PROTOCOL.md. */
public final class Protocol {

    private Protocol() {
    }

    public static final int VERSION = 1;
    public static final int DEFAULT_HTTP_PORT = 8080;

    // Discovery
    public static final String NSD_SERVICE_TYPE = "_phonecam._tcp.";
    public static final int DISCOVERY_PORT = 39888;
    public static final String DISCOVERY_REQUEST = "PHONECAM_DISCOVER_V1";
    public static final String DISCOVERY_REPLY_PREFIX = "PHONECAM_V1";

    // HTTP
    public static final String BOUNDARY = "phonecamframe";
    public static final String AUTH_REALM = "PhoneCam CCTV";
    public static final String PATH_VIDEO = "/video";
    public static final String PATH_SNAPSHOT = "/snapshot.jpg";
    public static final String PATH_STATUS = "/api/status";
    public static final String PATH_CONTROL = "/api/control";

    // Control parameter names
    public static final String P_CAMERA = "camera";
    public static final String P_QUALITY = "quality";
    public static final String P_FPS = "fps";
    public static final String P_TORCH = "torch";
    public static final String P_ZOOM = "zoom";
    public static final String P_PAUSE = "pause";
    public static final String P_AUDIO = "audio";

    // Sound (see docs/PROTOCOL.md section 5)
    public static final String PATH_AUDIO = "/audio";
    public static final int AUDIO_SAMPLE_RATE = 16000;
    /** Tried in order when the preferred rate is not supported by the microphone. */
    public static final int[] AUDIO_FALLBACK_RATES = {16000, 22050, 44100, 8000};
    /** Size of one chunk the camera publishes: 40 ms of audio at 16 kHz, 16-bit mono. */
    public static final int AUDIO_CHUNK_MS = 40;

    public static final String CAMERA_BACK = "back";
    public static final String CAMERA_FRONT = "front";
    public static final int[] QUALITIES = {480, 720, 1080};
    public static final int[] FPS_VALUES = {5, 10, 15, 20, 30};

    public static boolean isValidQuality(int q) {
        for (int v : QUALITIES) if (v == q) return true;
        return false;
    }

    public static boolean isValidFps(int f) {
        for (int v : FPS_VALUES) if (v == f) return true;
        return false;
    }

    /** A camera found by UDP discovery. */
    public static final class DiscoveryReply {
        public final int port;
        public final boolean authRequired;
        public final String name;

        public DiscoveryReply(int port, boolean authRequired, String name) {
            this.port = port;
            this.authRequired = authRequired;
            this.name = name;
        }
    }

    public static String buildDiscoveryReply(int port, boolean authRequired, String name) {
        try {
            return DISCOVERY_REPLY_PREFIX + " " + port + " " + (authRequired ? 1 : 0) + " "
                    + URLEncoder.encode(name == null ? "" : name, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns null if the text is not a valid reply. */
    public static DiscoveryReply parseDiscoveryReply(String text) {
        if (text == null) return null;
        String[] p = text.trim().split(" ", 4);
        if (p.length < 3 || !DISCOVERY_REPLY_PREFIX.equals(p[0])) return null;
        try {
            int port = Integer.parseInt(p[1]);
            if (port < 1 || port > 65535) return null;
            if (!p[2].equals("0") && !p[2].equals("1")) return null;
            String name = p.length == 4 ? URLDecoder.decode(p[3], "UTF-8") : "";
            return new DiscoveryReply(port, p[2].equals("1"), name);
        } catch (Exception e) {
            return null;
        }
    }
}
