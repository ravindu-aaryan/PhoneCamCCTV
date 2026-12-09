package com.phonecam.protocol;

import java.security.SecureRandom;

public final class RemotePairingTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void bad(String code, String why) {
        try {
            RemotePairing.decode(code);
        } catch (IllegalArgumentException e) {
            check(e.getMessage() != null && !e.getMessage().isEmpty(), "message for " + why);
            return;
        }
        throw new AssertionError("decode should fail: " + why);
    }

    private static String b64(String payload) {
        return Protocol.PAIRING_PREFIX
                + RemotePairing.b64urlEncode(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static void run() {
        String db = "https://myproj-default-rtdb.firebaseio.com";
        String tok = "0123456789abcdef0123456789abcdef";

        String[] names = {"Kitchen", "", "Café 庭園 📷", "a", "ab", "abc", "abcd"};
        for (String n : names) {
            String code = RemotePairing.encode(db, tok, n);
            check(code.startsWith("PHONECAM1-"), "prefix");
            check(code.indexOf('=') < 0 && code.indexOf('+') < 0 && code.indexOf('/') < 0, "url-safe");
            RemotePairing.Result r = RemotePairing.decode(code);
            check(r.db.equals(db) && r.token.equals(tok) && r.name.equals(n), "round trip " + n);
        }
        // matches the JDK codec (cross-check of own implementation)
        String payload = db + "\n" + tok + "\nName é";
        String ref = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        check(RemotePairing.encode(db, tok, "Name é").equals("PHONECAM1-" + ref), "same as JDK base64url");

        // trailing slash stripped
        check(RemotePairing.decode(RemotePairing.encode(db + "/", tok, "x")).db.equals(db), "slash");
        // newline in name replaced by a space
        RemotePairing.Result nl = RemotePairing.decode(RemotePairing.encode(db, tok, "A\nB\r\nC"));
        check(nl.name.equals("A B  C") && nl.token.equals(tok), "newline name: " + nl.name);

        // embedded in shared text
        String code = RemotePairing.encode(db, tok, "Front door");
        RemotePairing.Result e = RemotePairing.decode("Watch my camera: " + code + " thanks");
        check(e.name.equals("Front door") && e.db.equals(db), "embedded");
        e = RemotePairing.decode("  \n" + code + "\r\n");
        check(e.token.equals(tok), "whitespace");
        e = RemotePairing.decode("see " + code + ".");
        check(e.token.equals(tok), "trailing dot");

        bad(null, "null");
        bad("", "empty");
        bad("PHONECAM2-abcd", "bad prefix");
        bad("PHONECAM1-", "empty body");
        bad("PHONECAM1-!!!!", "bad base64");
        bad("PHONECAM1-abcde", "bad base64 length");
        bad(b64(db + "\n" + "XYZ" + "\nn"), "bad token");
        bad(b64("http://x.example.com\n" + tok + "\nn"), "http db");
        bad(b64("https://\n" + tok + "\nn"), "no host");
        bad(b64(db + "\n" + tok), "missing name field");
        try {
            RemotePairing.encode("http://x.example.com", tok, "n");
            throw new AssertionError("http encode");
        } catch (IllegalArgumentException ok) {
            // expected
        }
        try {
            RemotePairing.encode(db, "short", "n");
            throw new AssertionError("token encode");
        } catch (IllegalArgumentException ok) {
            // expected
        }
        try {
            RemotePairing.encode(null, tok, "n");
            throw new AssertionError("null db");
        } catch (IllegalArgumentException ok) {
            // expected
        }

        SecureRandom sr = new SecureRandom();
        for (int i = 0; i < 50; i++) {
            String t = RemotePairing.newToken(sr);
            check(t.length() == 32 && Protocol.isValidToken(t), "token " + t);
            String s = RemotePairing.newSid(sr);
            check(s.length() == 16 && s.matches("[0-9a-f]{16}"), "sid " + s);
        }
        check(!RemotePairing.newToken(sr).equals(RemotePairing.newToken(sr)), "tokens differ");
    }
}
