package com.payshield.payment.provider;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Validated at bind time so a missing/weak key fails startup, not the first payment. Messages never echo values. */
@ConfigurationProperties("payshield.provider.simupi")
public record SimUpiProperties(URI baseUrl, String apiKey, Duration connectTimeout, Duration readTimeout) {
    static final int MIN_API_KEY_LENGTH = 32;

    public SimUpiProperties {
        if (baseUrl == null || baseUrl.getHost() == null || baseUrl.getUserInfo() != null
                || !("http".equals(baseUrl.getScheme()) || "https".equals(baseUrl.getScheme())))
            throw new IllegalArgumentException("payshield.provider.simupi.base-url (SIM_BASE_URL) must be an absolute http(s) URL without credentials");
        if (apiKey == null || apiKey.isBlank() || apiKey.length() < MIN_API_KEY_LENGTH)
            throw new IllegalArgumentException("payshield.provider.simupi.api-key (SIM_API_KEY) must be set and at least "
                + MIN_API_KEY_LENGTH + " characters long");
        connectTimeout = positive(connectTimeout, Duration.ofSeconds(1), "connect-timeout");
        readTimeout = positive(readTimeout, Duration.ofSeconds(3), "read-timeout");
    }

    private static Duration positive(Duration value, Duration fallback, String name) {
        if (value == null) return fallback;
        if (!value.isPositive()) throw new IllegalArgumentException("payshield.provider.simupi." + name + " must be positive");
        return value;
    }

    @Override public String toString() {
        return "SimUpiProperties[baseUrl=" + baseUrl + ", apiKey=<redacted>, connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout + "]";
    }
}
