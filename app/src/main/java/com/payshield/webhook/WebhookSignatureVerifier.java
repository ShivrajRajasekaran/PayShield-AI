package com.payshield.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies {@code PayShield-Signature: t=<unix>,v1=<hex>[,v1=<hex>...]} where v1 = HMAC_SHA256(secret, t + "." + rawBody).
 * The timestamp is inside the MAC, so a captured delivery cannot be re-dated; outside ±tolerance it is a replay.
 * Within the window, replays are absorbed by the (provider, event_id) inbox. Any configured secret may match (rotation).
 */
public final class WebhookSignatureVerifier {
    public enum Result { VALID, MALFORMED, STALE_TIMESTAMP, SIGNATURE_MISMATCH }
    private static final int MAX_HEADER = 1024;
    private final List<byte[]> secrets; private final Duration tolerance;

    public WebhookSignatureVerifier(List<String> secrets, Duration tolerance) {
        this.secrets = secrets.stream().filter(s -> s != null && !s.isBlank()).map(s -> s.getBytes(StandardCharsets.UTF_8)).toList();
        if (this.secrets.isEmpty()) throw new IllegalStateException("at least one webhook secret is required");
        this.tolerance = tolerance;
    }

    public Result verify(String header, byte[] rawBody, Instant now) {
        if (header == null || header.length() > MAX_HEADER) return Result.MALFORMED;
        Long t = null; var sigs = new ArrayList<byte[]>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) return Result.MALFORMED;
            try {
                switch (kv[0]) {
                    case "t" -> { if (t != null) return Result.MALFORMED; t = Long.parseLong(kv[1]); }
                    case "v1" -> sigs.add(HexFormat.of().parseHex(kv[1]));
                    default -> { }                                          // other schemes: ignored (forward-compatible)
                }
            } catch (IllegalArgumentException e) { return Result.MALFORMED; }
        }
        if (t == null || sigs.isEmpty()) return Result.MALFORMED;
        if (Math.abs(now.getEpochSecond() - t) > tolerance.toSeconds()) return Result.STALE_TIMESTAMP;
        for (byte[] secret : secrets) {
            byte[] expected = hmac(secret, t, rawBody);
            for (byte[] sig : sigs) if (MessageDigest.isEqual(expected, sig)) return Result.VALID;   // constant-time
        }
        return Result.SIGNATURE_MISMATCH;
    }

    private static byte[] hmac(byte[] secret, long t, byte[] body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
