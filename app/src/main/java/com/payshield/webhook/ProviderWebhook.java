package com.payshield.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.regex.Pattern;

/** The provider's webhook DTO. Never leaves this package: the inbox converts it to a ProviderPaymentSnapshot. */
@JsonIgnoreProperties(ignoreUnknown = true)
record ProviderWebhook(String eventId, String type, Instant occurredAt, Data data) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Data(String providerReference, String merchantReference, Long amountPaise, String currency, String status, String recovery) {}

    /** Mirrors ck_provider_events_event_id / _event_type and ck_payment_attempts_reference. */
    private static final Pattern EVENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    boolean wellFormed() {
        return eventId != null && EVENT_ID.matcher(eventId).matches() && type != null && !type.isEmpty() && type.length() <= 32
            && data != null && bounded(data.providerReference(), 64) && bounded(data.merchantReference(), 64)
            && data.amountPaise() != null && bounded(data.currency(), 8) && bounded(data.status(), 32) && bounded(data.recovery(), 32);
    }

    private static boolean bounded(String s, int max) { return s != null && !s.isBlank() && s.length() <= max; }
}
