package com.payshield.payment.provider.razorpay;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Razorpay's two HMAC-SHA256 signatures, compared in constant time:
 * <ul>
 *   <li>checkout: hex HMAC of {@code order_id + "|" + payment_id} keyed with the API <b>key secret</b>;</li>
 *   <li>webhook: hex HMAC of the <b>raw request body</b> keyed with the <b>webhook secret</b> (a different secret).</li>
 * </ul>
 * A valid checkout signature only proves the browser completed Razorpay's checkout for that order; money is credited only
 * after Razorpay's API reports the payment captured.
 */
public final class RazorpaySignatures {
    private RazorpaySignatures() {}

    public static boolean checkoutValid(String keySecret, String orderId, String paymentId, String signatureHex) {
        if (orderId == null || paymentId == null) return false;
        return matches(keySecret, (orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8), signatureHex);
    }

    public static boolean webhookValid(String webhookSecret, byte[] rawBody, String signatureHex) {
        return rawBody != null && matches(webhookSecret, rawBody, signatureHex);
    }

    /** Test helper and the reference implementation: lowercase hex HMAC-SHA256. */
    static String hmacHex(String secret, byte[] message) { return HexFormat.of().formatHex(hmac(secret, message)); }

    private static boolean matches(String secret, byte[] message, String signatureHex) {
        if (secret == null || secret.isBlank() || signatureHex == null || signatureHex.length() != 64) return false;
        byte[] given;
        try { given = HexFormat.of().parseHex(signatureHex); } catch (IllegalArgumentException e) { return false; }
        return MessageDigest.isEqual(hmac(secret, message), given);
    }

    private static byte[] hmac(String secret, byte[] message) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
