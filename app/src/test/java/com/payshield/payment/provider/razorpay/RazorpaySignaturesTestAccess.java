package com.payshield.payment.provider.razorpay;

/** Lets tests in other packages sign like Razorpay does (the reference HMAC stays package-private in main code). */
public final class RazorpaySignaturesTestAccess {
    private RazorpaySignaturesTestAccess() {}
    public static String hmacHex(String secret, byte[] message) { return RazorpaySignatures.hmacHex(secret, message); }
}
