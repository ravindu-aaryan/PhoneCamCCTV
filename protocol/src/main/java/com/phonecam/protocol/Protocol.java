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

    // Orientation (docs/REMOTE.md section 8)
    public static final String P_ORIENTATION = "orientation";
    public static final String ORIENTATION_AUTO = "auto";

    // Remote access (docs/REMOTE.md)
    public static final String PATH_REMOTE = "/api/remote";
    public static final int REMOTE_VERSION = 1;
    public static final String PAIRING_PREFIX = "PHONECAM1-";
    public static final int TOKEN_HEX_LENGTH = 32;
    public static final int SID_HEX_LENGTH = 16;
    public static final long PRESENCE_INTERVAL_MS = 60_000;
    public static final long PRESENCE_ONLINE_MS = 180_000;
    public static final int MAX_REMOTE_SESSIONS = 3;
    public static final long ICE_GATHER_TIMEOUT_MS = 6_000;
    public static final long VIEWER_CONNECT_TIMEOUT_MS = 30_000;
    public static final long CAMERA_SESSION_SETUP_TIMEOUT_MS = 60_000;
    public static final String DATA_CHANNEL_LABEL = "ctl";
    public static final int SNAPSHOT_CHUNK_BYTES = 16 * 1024;
    public static final int DATA_SAVER_KBPS = 400;
    public static final int FULL_QUALITY_KBPS = 1500;
    public static final String STUN_URL = "stun:stun.cloudflare.com:3478";
    public static final String TURN_CREDENTIALS_URL =
            "https://rtc.live.cloudflare.com/v1/turn/keys/%s/credentials/generate-ice-servers";
    public static final int TURN_TTL_SECONDS = 86400;

    /** Firebase paths relative to the database root, for a pairing token. */
    public static String remoteRoot(String token) {
        return "/p/" + token;
    }

    public static boolean isValidToken(String t) {
        return t != null && t.matches("[0-9a-f]{" + TOKEN_HEX_LENGTH + "}");
    }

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
