package com.payshield.payment.provider.razorpay;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RazorpaySignaturesTest {
    static final String KEY_SECRET = "test_key_secret_0000000000";
    static final String WEBHOOK_SECRET = "test_webhook_secret_000000";

    @Test void checkoutSignatureIsHmacOfOrderPipePaymentWithTheKeySecret() {
        String sig = RazorpaySignatures.hmacHex(KEY_SECRET, "order_A|pay_B".getBytes(UTF_8));
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_B", sig)).isTrue();
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_B", sig.toUpperCase())).isTrue();   // hex is case-insensitive
    }

    @Test void checkoutSignatureIsBoundToBothIdsAndTheSecret() {
        String sig = RazorpaySignatures.hmacHex(KEY_SECRET, "order_A|pay_B".getBytes(UTF_8));
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_X", "pay_B", sig)).isFalse();
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_X", sig)).isFalse();
        assertThat(RazorpaySignatures.checkoutValid(WEBHOOK_SECRET, "order_A", "pay_B", sig)).isFalse();
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, null, "pay_B", sig)).isFalse();
    }

    @Test void malformedOrMissingInputsNeverVerify() {
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_B", null)).isFalse();
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_B", "zz".repeat(32))).isFalse();
        assertThat(RazorpaySignatures.checkoutValid(KEY_SECRET, "order_A", "pay_B", "ab")).isFalse();
        String sig = "ab".repeat(32);
        assertThat(RazorpaySignatures.checkoutValid("", "order_A", "pay_B", sig)).isFalse();       // a blank secret verifies nothing
        assertThat(RazorpaySignatures.webhookValid(" ", new byte[0], sig)).isFalse();
    }

    @Test void webhookSignatureCoversTheExactRawBytes() {
        byte[] body = "{\"event\":\"payment.captured\",\"x\": 1}".getBytes(UTF_8);
        String sig = RazorpaySignatures.hmacHex(WEBHOOK_SECRET, body);
        assertThat(RazorpaySignatures.webhookValid(WEBHOOK_SECRET, body, sig)).isTrue();
        // re-serialised JSON (same meaning, different bytes) must not verify
        assertThat(RazorpaySignatures.webhookValid(WEBHOOK_SECRET, "{\"event\":\"payment.captured\",\"x\":1}".getBytes(UTF_8), sig)).isFalse();
        assertThat(RazorpaySignatures.webhookValid(KEY_SECRET, body, sig)).isFalse();
        assertThat(RazorpaySignatures.webhookValid(WEBHOOK_SECRET, null, sig)).isFalse();
    }
}
