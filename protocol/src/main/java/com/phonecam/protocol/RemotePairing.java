package com.phonecam.protocol;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Pairing code for remote access (docs/REMOTE.md section 2):
 * {@code PHONECAM1-} + base64url (no padding) of {@code db "\n" token "\n" name} in UTF-8.
 *
 * <p>Newlines (and CR) in the name are replaced by a space on encode so they can never break
 * decoding. Dependency-free and Android API 21 safe (own base64url codec).
 */
public final class RemotePairing {

    private RemotePairing() {}

    public static final class Result {
        public final String db;
        public final String token;
        public final String name;

        public Result(String db, String token, String name) {
            this.db = db;
            this.token = token;
            this.name = name;
        }
    }

    private static final char[] ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();
    private static final int[] REVERSE = new int[128];

    static {
        java.util.Arrays.fill(REVERSE, -1);
        for (int i = 0; i < ALPHABET.length; i++) REVERSE[ALPHABET[i]] = i;
    }

    /** Validates a database URL; returns it normalised (one trailing slash stripped). */
    private static String checkDb(String db) {
        if (db == null) throw new IllegalArgumentException("Database address is missing");
        String d = db.trim();
        if (d.endsWith("/")) d = d.substring(0, d.length() - 1);
        if (!d.startsWith("https://")) {
            throw new IllegalArgumentException("Database address must start with https://");
        }
        String host = null;
        try {
            host = new URI(d).getHost();
        } catch (Exception e) {
            // handled below
        }
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("Database address has no host");
        }
        if (d.endsWith("/")) throw new IllegalArgumentException("Database address is invalid");
        return d;
    }

    public static String encode(String db, String token, String name) {
        String d = checkDb(db);
        if (!Protocol.isValidToken(token)) throw new IllegalArgumentException("Invalid token");
        String n = name == null ? "" : name.replace('\r', ' ').replace('\n', ' ');
        String payload = d + "\n" + token + "\n" + n;
        return Protocol.PAIRING_PREFIX + b64urlEncode(payload.getBytes(StandardCharsets.UTF_8));
    }

    public static Result decode(String code) {
        if (code == null) throw new IllegalArgumentException("Not a pairing code");
        int at = code.indexOf(Protocol.PAIRING_PREFIX);
        if (at < 0) throw new IllegalArgumentException("Not a PhoneCam pairing code");
        int start = at + Protocol.PAIRING_PREFIX.length();
        int end = start;
        while (end < code.length()) {
            char c = code.charAt(end);
            if (c < 128 && REVERSE[c] >= 0) end++;
            else break;
        }
        if (end == start) throw new IllegalArgumentException("Pairing code is empty");
        byte[] raw = b64urlDecode(code.substring(start, end));
        String payload = new String(raw, StandardCharsets.UTF_8);
        int a = payload.indexOf('\n');
        int b = a < 0 ? -1 : payload.indexOf('\n', a + 1);
        if (a < 0 || b < 0) throw new IllegalArgumentException("Pairing code is damaged");
        String db = payload.substring(0, a);
        String token = payload.substring(a + 1, b);
        String name = payload.substring(b + 1);
        if (db.endsWith("/")) throw new IllegalArgumentException("Database address is invalid");
        String d = checkDb(db);
        if (!Protocol.isValidToken(token)) throw new IllegalArgumentException("Invalid token");
        return new Result(d, token, name.replace('\n', ' ').replace('\r', ' '));
    }

    public static String newToken(SecureRandom r) {
        return randomHex(r, Protocol.TOKEN_HEX_LENGTH);
    }

    public static String newSid(SecureRandom r) {
        return randomHex(r, Protocol.SID_HEX_LENGTH);
    }

    private static String randomHex(SecureRandom r, int chars) {
        byte[] b = new byte[chars / 2];
        r.nextBytes(b);
        char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(chars);
        for (byte x : b) {
            sb.append(hex[(x >> 4) & 0xF]).append(hex[x & 0xF]);
        }
        return sb.toString();
    }

    static String b64urlEncode(byte[] in) {
        StringBuilder sb = new StringBuilder((in.length * 4 + 2) / 3);
        int i = 0;
        for (; i + 2 < in.length; i += 3) {
            int v = ((in[i] & 0xFF) << 16) | ((in[i + 1] & 0xFF) << 8) | (in[i + 2] & 0xFF);
            sb.append(ALPHABET[v >> 18]).append(ALPHABET[(v >> 12) & 63])
                    .append(ALPHABET[(v >> 6) & 63]).append(ALPHABET[v & 63]);
        }
        int rem = in.length - i;
        if (rem == 1) {
            int v = (in[i] & 0xFF) << 16;
            sb.append(ALPHABET[v >> 18]).append(ALPHABET[(v >> 12) & 63]);
        } else if (rem == 2) {
            int v = ((in[i] & 0xFF) << 16) | ((in[i + 1] & 0xFF) << 8);
            sb.append(ALPHABET[v >> 18]).append(ALPHABET[(v >> 12) & 63])
                    .append(ALPHABET[(v >> 6) & 63]);
        }
        return sb.toString();
    }

    static byte[] b64urlDecode(String s) {
        int n = s.length();
        if (n % 4 == 1) throw new IllegalArgumentException("Pairing code is damaged");
        byte[] out = new byte[n * 3 / 4];
        int o = 0;
        int acc = 0;
        int bits = 0;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            int v = c < 128 ? REVERSE[c] : -1;
            if (v < 0) throw new IllegalArgumentException("Pairing code is damaged");
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[o++] = (byte) ((acc >> bits) & 0xFF);
                acc &= (1 << bits) - 1;
            }
        }
        return java.util.Arrays.copyOf(out, o);
    }
}
