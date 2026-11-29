package com.payshield.payment.provider.razorpay;

import java.net.URI;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code payshield.provider.razorpay.*}. Off unless {@code enabled}; when on, the keys are validated at startup (names only in
 * the message, never values). {@code webhookSecret} may be blank in local development: webhooks are then refused, and the
 * checkout-confirm and lookup paths still settle payments. {@code abandonAfter}: how long an order with no successful payment
 * waits for the customer before it counts as failed (no money moved).
 */
@ConfigurationProperties("payshield.provider.razorpay")
public record RazorpayProperties(boolean enabled, URI baseUrl, String keyId, String keySecret, String webhookSecret,
                                 Duration connectTimeout, Duration readTimeout, Duration abandonAfter, String checkoutName) {
    private static final Pattern KEY_ID = Pattern.compile("rzp_(test|live)_[A-Za-z0-9]{8,32}");

    public RazorpayProperties {
        if (baseUrl == null) baseUrl = URI.create("https://api.razorpay.com");
        if (connectTimeout == null || !connectTimeout.isPositive()) connectTimeout = Duration.ofSeconds(2);
        if (readTimeout == null || !readTimeout.isPositive()) readTimeout = Duration.ofSeconds(5);
        if (abandonAfter == null || !abandonAfter.isPositive()) abandonAfter = Duration.ofMinutes(20);
        if (checkoutName == null || checkoutName.isBlank()) checkoutName = "PayShield";
        if (enabled) {
            if (keyId == null || !KEY_ID.matcher(keyId).matches())
                throw new IllegalStateException("payshield.provider.razorpay.key-id (RAZORPAY_KEY_ID) must look like rzp_test_... or rzp_live_...");
            if (keySecret == null || keySecret.length() < 16)
                throw new IllegalStateException("payshield.provider.razorpay.key-secret (RAZORPAY_KEY_SECRET) must be set");
        }
    }

    public boolean webhooksConfigured() { return webhookSecret != null && !webhookSecret.isBlank(); }
    public boolean testMode() { return keyId != null && keyId.startsWith("rzp_test_"); }

    @Override public String toString() {
        return "RazorpayProperties[enabled=" + enabled + ", baseUrl=" + baseUrl + ", keyId=" + keyId + ", keySecret=<redacted>, webhookSecret="
            + (webhooksConfigured() ? "<redacted>" : "<unset>") + ", connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout
            + ", abandonAfter=" + abandonAfter + "]";
    }
}
