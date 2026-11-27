package com.payshield.payment;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "topup_intents")
public class TopupIntent {
    @Id private UUID id;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(nullable = false, updatable = false) private String currency;
    @Column(name = "idempotency_key", nullable = false, updatable = false) private String idempotencyKey;
    @Column(name = "request_hash", nullable = false, updatable = false) private String requestHash;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private IntentStatus status;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "expires_at", nullable = false, updatable = false) private Instant expiresAt;
    @Version private long version;

    protected TopupIntent() {}
    public static TopupIntent open(UUID customerId, UUID walletId, long amountPaise, String idemKey, String requestHash, Instant now, Instant expiresAt) {
        var i = new TopupIntent();
        i.id = UUID.randomUUID(); i.customerId = customerId; i.walletId = walletId; i.amountPaise = amountPaise; i.currency = "INR";
        i.idempotencyKey = idemKey; i.requestHash = requestHash; i.status = IntentStatus.OPEN;
        i.createdAt = now; i.updatedAt = now; i.expiresAt = expiresAt;
        return i;
    }
    /** Payable = OPEN and not expired. An intent with a FAILED attempt returns to OPEN (retry eligible). */
    public boolean isPayable(Instant now) { return status == IntentStatus.OPEN && now.isBefore(expiresAt); }
    public void markPaying(Instant now) {
        if (status != IntentStatus.OPEN) throw new IllegalStateException("intent is " + status + ", not OPEN");
        status = IntentStatus.PAYING; updatedAt = now;
    }
    public void reopen(Instant now) { if (status == IntentStatus.PAYING) { status = IntentStatus.OPEN; updatedAt = now; } }
    public void close(Instant now) { status = IntentStatus.CLOSED; updatedAt = now; }
    public void expire(Instant now) { if (status == IntentStatus.OPEN) { status = IntentStatus.EXPIRED; updatedAt = now; } }

    public UUID getId() { return id; } public UUID getCustomerId() { return customerId; } public UUID getWalletId() { return walletId; }
    public long getAmountPaise() { return amountPaise; } public String getCurrency() { return currency; } public String getRequestHash() { return requestHash; }
    public IntentStatus getStatus() { return status; } public Instant getCreatedAt() { return createdAt; } public Instant getExpiresAt() { return expiresAt; }
}
