package com.payshield.wallet;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/** Immutable ledger row (DB trigger forbids UPDATE/DELETE). Persistable so save() inserts without a merge pre-SELECT. */
@Entity
@Table(name = "wallet_entries")
public class WalletEntry implements Persistable<UUID> {
    @Id private UUID id;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "attempt_id", nullable = false, updatable = false) private UUID attemptId;
    @Enumerated(EnumType.STRING) @Column(name = "entry_type", nullable = false, updatable = false) private EntryType entryType;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(name = "balance_after_paise", nullable = false, updatable = false) private long balanceAfterPaise;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Transient private boolean isNew = true;

    protected WalletEntry() {}
    private WalletEntry(UUID walletId, UUID attemptId, EntryType type, long amount, long balanceAfter, Instant at) {
        this.id = UUID.randomUUID(); this.walletId = walletId; this.attemptId = attemptId; this.entryType = type;
        this.amountPaise = amount; this.balanceAfterPaise = balanceAfter; this.createdAt = at;
    }
    public static WalletEntry credit(UUID walletId, UUID attemptId, long amount, long balanceAfter, Instant at) { return new WalletEntry(walletId, attemptId, EntryType.CREDIT, amount, balanceAfter, at); }
    public static WalletEntry reversal(UUID walletId, UUID attemptId, long amount, long balanceAfter, Instant at) { return new WalletEntry(walletId, attemptId, EntryType.REVERSAL, amount, balanceAfter, at); }

    @PostPersist @PostLoad void markNotNew() { isNew = false; }
    @Override public boolean isNew() { return isNew; }

    @Override public UUID getId() { return id; } public UUID getAttemptId() { return attemptId; } public EntryType getEntryType() { return entryType; }
    public long getAmountPaise() { return amountPaise; } public long getBalanceAfterPaise() { return balanceAfterPaise; } public Instant getCreatedAt() { return createdAt; }
}
