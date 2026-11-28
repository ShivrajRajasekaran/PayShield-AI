package com.payshield.simulator.webhook;

import java.time.Instant;

public record WebhookEvent(String eventId, String type, Instant occurredAt, Data data) {
    public record Data(String providerReference, String merchantReference, long amountPaise, String currency, String status, String recovery) {}
}
