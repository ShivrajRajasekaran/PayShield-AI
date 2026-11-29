package com.payshield.payment;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class IdempotencyKeys {
    /** Mirrors ck_topup_intents_idem_key. */
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private IdempotencyKeys() {}

    /** The detail never echoes the key: a client may have put something sensitive in the header. */
    public static String require(String key) {
        if (key == null || !VALID.matcher(key).matches())
            throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_MISSING, "Send an Idempotency-Key header (8-64 chars, letters, digits, hyphen).");
        return key;
    }

    /** Lowercase hex, as ck_topup_intents_request_hash requires. */
    public static String sha256(String canonical) { return sha256Bytes(canonical.getBytes(StandardCharsets.UTF_8)); }

    public static String sha256Bytes(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
