package com.payshield.reconciliation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/** Rows are created by {@link CaseOpener} (SQL); this entity only moves an existing case forward under its row lock. */
@Entity
@Table(name = "reconciliation_cases")
public class ReconciliationCase {
    public enum Status { OPEN, ESCALATED, RESOLVED }

    @Id private UUID id;
    @Column(name = "attempt_id", nullable = false, updatable = false) private UUID attemptId;
    @Column(nullable = false, updatable = false) private String reason;
    @Enumerated(EnumType.STRING) @Column(nullable = false) private Status status;
    @Column(name = "retry_count", nullable = false) private int retryCount;
    @Column(name = "next_check_at", nullable = false) private Instant nextCheckAt;
    @Column(name = "lease_owner") private String leaseOwner;
    @Column(name = "lease_until") private Instant leaseUntil;
    @Column(name = "last_error") private String lastError;
    @Column(name = "recheck_requested_by") private String recheckRequestedBy;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "resolved_at") private Instant resolvedAt;
    @Version private long version;

    protected ReconciliationCase() {}

    /** The lease check after a network call: a crashed-and-reclaimed (or simply slow) worker's result is discarded. */
    boolean heldBy(String owner, Instant now) { return owner.equals(leaseOwner) && leaseUntil != null && leaseUntil.isAfter(now); }

    void resolve(Instant now) { status = Status.RESOLVED; resolvedAt = now; recheckRequestedBy = null; release(now); }

    void retryLater(Instant at, String error, Instant now) {
        retryCount++; nextCheckAt = at; lastError = error; recheckRequestedBy = null; release(now);
    }

    /** OPEN → ESCALATED; idempotent. Returns whether it changed. */
    boolean escalate(Instant now) {
        if (status != Status.OPEN) return false;
        status = Status.ESCALATED; updatedAt = now;
        return true;
    }

    void requestRecheck(String adminActor, Instant now) {
        recheckRequestedBy = adminActor; nextCheckAt = now; leaseOwner = null; leaseUntil = null; updatedAt = now;
    }

    private void release(Instant now) { leaseOwner = null; leaseUntil = null; updatedAt = now; }

    public UUID getId() { return id; } public UUID getAttemptId() { return attemptId; } public String getReason() { return reason; }
    public Status getStatus() { return status; } public int getRetryCount() { return retryCount; } public Instant getNextCheckAt() { return nextCheckAt; }
    public Instant getCreatedAt() { return createdAt; } public String getLastError() { return lastError; } public Instant getResolvedAt() { return resolvedAt; }
}
