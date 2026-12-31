package com.digitalzombie.camstream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** Optional HTTP/RTSP Basic authentication. Disabled while the password is empty. */
final class Auth {
    private volatile byte[] expected; // "user:password" bytes, or null when disabled

    void set(String user, String password) {
        if (password == null || password.isEmpty()) {
            expected = null;
        } else {
            expected = ((user == null ? "" : user) + ":" + password).getBytes(StandardCharsets.UTF_8);
        }
    }

    boolean enabled() {
        return expected != null;
    }

    /** @param header value of the Authorization header (may be null) */
    boolean check(String header) {
        byte[] exp = expected;
        if (exp == null) return true;
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            byte[] got = Base64.getDecoder().decode(header.substring(6).trim());
            return MessageDigest.isEqual(got, exp);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
