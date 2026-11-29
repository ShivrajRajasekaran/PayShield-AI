package com.payshield.wallet;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "wallets")
public class Wallet {
    @Id private UUID id;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "balance_paise", nullable = false) private long balancePaise;
    @Version private long version;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;

    protected Wallet() {}
    public Wallet(UUID id, UUID customerId, Instant createdAt) { this.id = id; this.customerId = customerId; this.createdAt = createdAt; }

    /** @return balance after credit. Caller must hold the PESSIMISTIC_WRITE lock. */
    public long credit(long amountPaise) {
        requirePositive(amountPaise);
        balancePaise = Math.addExact(balancePaise, amountPaise); return balancePaise;
    }
    /** @return balance after debit; throws if it would go negative (DB CHECK is the backstop). */
    public long debit(long amountPaise) {
        requirePositive(amountPaise);
        if (amountPaise > balancePaise) throw new InsufficientBalanceException();
        balancePaise = Math.subtractExact(balancePaise, amountPaise); return balancePaise;
    }
    private static void requirePositive(long amountPaise) {
        if (amountPaise <= 0) throw new IllegalArgumentException("amount must be positive");
    }
    public UUID getId() { return id; }
    public UUID getCustomerId() { return customerId; }
    public long getBalancePaise() { return balancePaise; }

    public static class InsufficientBalanceException extends RuntimeException {}
}
