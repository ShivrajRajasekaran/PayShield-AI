package com.payshield.simulator.ledger;

import com.payshield.simulator.scenario.Scenario;
import java.time.Instant;

public record SimPayment(String providerReference, String merchantReference, String idempotencyKey, String requestHash,
                         long amountPaise, String currency, Scenario scenario, Status status, Recovery recovery, Instant createdAt) {
    public enum Status { PENDING, SUCCEEDED, FAILED }
    public enum Recovery { NONE, REVERSED, REFUND_PENDING, REFUNDED }
    public SimPayment withStatus(Status s) { return new SimPayment(providerReference, merchantReference, idempotencyKey, requestHash, amountPaise, currency, scenario, s, recovery, createdAt); }
    public SimPayment withRecovery(Recovery r) { return new SimPayment(providerReference, merchantReference, idempotencyKey, requestHash, amountPaise, currency, scenario, status, r, createdAt); }
}
