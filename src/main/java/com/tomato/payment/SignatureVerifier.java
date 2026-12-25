package com.tomato.payment;

import com.tomato.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;

/** Header: X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")> */
public final class SignatureVerifier {
    private static final long TOLERANCE_SECONDS = 300;

    private SignatureVerifier() {}

    public static void verify(String secret, String header, byte[] rawBody, long nowSeconds) {
        String t = null;
        String v1 = null;
        if (header != null) {
            for (String part : header.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals("t")) t = kv[1];
                if (kv.length == 2 && kv[0].equals("v1")) v1 = kv[1];
            }
        }
        if (t == null || v1 == null || !t.matches("\\d{1,12}")) throw rejected("Missing or malformed X-Signature");

        byte[] expected = hmac(secret, t, rawBody);
        byte[] given;
        try {
            given = HexFormat.of().parseHex(v1);
        } catch (IllegalArgumentException e) {
            throw rejected("Signature does not match");
        }
        // Constant-time comparison, so response timing does not leak how many bytes matched.
        if (!MessageDigest.isEqual(expected, given)) throw rejected("Signature does not match");
        // The timestamp is inside the signed text, so an old captured request cannot be re-dated.
        if (Math.abs(nowSeconds - Long.parseLong(t)) > TOLERANCE_SECONDS) throw rejected("Signature timestamp is too old");
    }

    /** The header a payment provider would send for this body. */
    public static String header(String secret, long seconds, byte[] rawBody) {
        return "t=" + seconds + ",v1=" + HexFormat.of().formatHex(hmac(secret, Long.toString(seconds), rawBody));
    }

    static byte[] hmac(String secret, String t, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException rejected(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE", message);
    }
}
