package com.phonecam.protocol;

/** Dependency-free self test. Throws AssertionError (non-zero exit) on failure. */
public final class SelfTest {

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void roundTrip(int port, boolean auth, String name) {
        String text = Protocol.buildDiscoveryReply(port, auth, name);
        Protocol.DiscoveryReply r = Protocol.parseDiscoveryReply(text);
        check(r != null, "parse failed for: " + text);
        check(r.port == port, "port mismatch: " + text);
        check(r.authRequired == auth, "auth mismatch: " + text);
        check(name.equals(r.name), "name mismatch: " + text);
    }

    public static void main(String[] args) {
        roundTrip(8080, false, "Kitchen");
        roundTrip(1, true, "Front Door Cam");
        roundTrip(65535, false, "Café Cam");
        roundTrip(8080, true, "");
        roundTrip(8080, false, "100% +odd & name");

        check(Protocol.parseDiscoveryReply(null) == null, "null");
        check(Protocol.parseDiscoveryReply("") == null, "empty");
        check(Protocol.parseDiscoveryReply("FOO 1 1 x") == null, "bad prefix");
        check(Protocol.parseDiscoveryReply("PHONECAM_V1 0 1 x") == null, "port 0");
        check(Protocol.parseDiscoveryReply("PHONECAM_V1 70000 1 x") == null, "port too big");
        check(Protocol.parseDiscoveryReply("PHONECAM_V1 abc 1 x") == null, "port NaN");
        check(Protocol.parseDiscoveryReply("PHONECAM_V1 8080 2 x") == null, "bad auth flag");
        check(Protocol.parseDiscoveryReply("PHONECAM_V1 8080") == null, "too short");

        for (int q : Protocol.QUALITIES) check(Protocol.isValidQuality(q), "quality " + q);
        check(!Protocol.isValidQuality(0), "quality 0");
        check(!Protocol.isValidQuality(360), "quality 360");
        for (int f : Protocol.FPS_VALUES) check(Protocol.isValidFps(f), "fps " + f);
        check(!Protocol.isValidFps(0), "fps 0");
        check(!Protocol.isValidFps(25), "fps 25");

        MjpegStreamReaderTest.run();
        WavFormatTest.run();
        RemotePairingTest.run();
        FirebaseRestTest.run();

        System.out.println("ALL PASSED");
    }
}
