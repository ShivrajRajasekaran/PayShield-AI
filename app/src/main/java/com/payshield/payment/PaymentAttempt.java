package com.payshield.payment;

import com.payshield.payment.state.*;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;

@Entity
@Table(name = "payment_attempts")
public class PaymentAttempt {
    @Id private UUID id;
    @Column(name = "intent_id", nullable = false, updatable = false) private UUID intentId;
    @Column(name = "wallet_id", nullable = false, updatable = false) private UUID walletId;
    @Column(name = "risk_assessment_id", updatable = false) private UUID riskAssessmentId;
    @Column(name = "amount_paise", nullable = false, updatable = false) private long amountPaise;
    @Column(nullable = false, updatable = false) private String currency;
    @Column(nullable = false, updatable = false) private String provider;
    @Column(name = "provider_reference") private String providerReference;
    @Column(name = "idempotency_key", nullable = false, updatable = false) private String idempotencyKey;
    @Enumerated(EnumType.STRING) @Column(name = "provider_status", nullable = false) private ProviderStatus providerStatus;
    @Enumerated(EnumType.STRING) @Column(name = "wallet_status", nullable = false) private WalletStatus walletStatus;
    @Enumerated(EnumType.STRING) @Column(name = "recovery_status", nullable = false) private RecoveryStatus recoveryStatus;
    @Enumerated(EnumType.STRING) @Column(name = "initiation_outcome") private InitiationOutcome initiationOutcome;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "initiated_at") private Instant initiatedAt;
    @Column(name = "provider_verified_at") private Instant providerVerifiedAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;
    @Column(name = "next_check_at") private Instant nextCheckAt;
    @Version private long version;

    protected PaymentAttempt() {}

    public static PaymentAttempt start(TopupIntent intent, UUID riskAssessmentId, String provider, Instant now) {
        var a = new PaymentAttempt();
        a.id = UUID.randomUUID(); a.intentId = intent.getId(); a.walletId = intent.getWalletId(); a.riskAssessmentId = riskAssessmentId;
        a.amountPaise = intent.getAmountPaise(); a.currency = intent.getCurrency(); a.provider = provider;
        a.idempotencyKey = "ps-" + a.id;                       // stable across safe re-initiations
        a.providerStatus = ProviderStatus.NOT_STARTED; a.walletStatus = WalletStatus.NOT_CREDITED; a.recoveryStatus = RecoveryStatus.NONE;
        a.createdAt = now; a.updatedAt = now;
        return a;
    }

    public TransitionResult applyProviderStatus(ProviderStatus to, Instant now) {
        var r = ProviderStatusTransitions.evaluate(providerStatus, to);
        if (r == TransitionResult.APPLIED) {
            providerStatus = to; updatedAt = now;
            if (to.isTerminal()) { providerVerifiedAt = now; nextCheckAt = null; }
        }
        return r;
    }

    public void accepted(String providerReference, Instant now, Instant confirmationDeadline) {
        bindProviderReference(providerReference);
        initiationOutcome = InitiationOutcome.ACCEPTED;
        if (initiatedAt == null) initiatedAt = now;
        if (providerStatus.isUnresolved()) nextCheckAt = confirmationDeadline;
        updatedAt = now;
    }
    public void rejected(Instant now) {
        initiationOutcome = InitiationOutcome.REJECTED; if (initiatedAt == null) initiatedAt = now;
        applyProviderStatus(ProviderStatus.FAILED, now);
    }
    /** A late timeout answer for an already verified attempt changes nothing but the recorded initiation outcome. */
    public void indeterminate(Instant now, Instant nextCheck) {
        initiationOutcome = InitiationOutcome.INDETERMINATE; if (initiatedAt == null) initiatedAt = now;
        applyProviderStatus(ProviderStatus.UNKNOWN, now);
        if (providerStatus.isTerminal()) return;
        if (recoveryStatus == RecoveryStatus.NONE) recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING;
        nextCheckAt = nextCheck; updatedAt = now;
    }
    public void bindProviderReference(String ref) {
        if (providerReference == null) providerReference = ref;
        else if (!providerReference.equals(ref)) throw new IllegalStateException("provider reference changed");
    }

    public boolean isCreditEligible() {
        return providerStatus == ProviderStatus.SUCCEEDED
            && (walletStatus == WalletStatus.NOT_CREDITED || walletStatus == WalletStatus.CREDIT_EXCEPTION)
            && EnumSet.of(RecoveryStatus.NONE, RecoveryStatus.RECONCILIATION_PENDING, RecoveryStatus.ESCALATED).contains(recoveryStatus);
    }
    public void markWalletCredited(Instant now) {
        walletStatus = WalletStatus.CREDITED; updatedAt = now;
        if (recoveryStatus == RecoveryStatus.RECONCILIATION_PENDING) recoveryStatus = RecoveryStatus.NONE;
        nextCheckAt = null;
    }
    public void markCreditException(Instant now, Instant nextCheck) {
        walletStatus = WalletStatus.CREDIT_EXCEPTION; recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING; nextCheckAt = nextCheck; updatedAt = now;
    }
    public void markWalletReversed(Instant now) { walletStatus = WalletStatus.REVERSED; updatedAt = now; }
    public void setRecovery(RecoveryStatus status, Instant now) { recoveryStatus = status; updatedAt = now; }
    public void escalate(Instant now) {
        if (EnumSet.of(RecoveryStatus.NONE, RecoveryStatus.RECONCILIATION_PENDING).contains(recoveryStatus)) recoveryStatus = RecoveryStatus.ESCALATED;
        updatedAt = now;
    }
    public void scheduleCheck(Instant at) { nextCheckAt = at; }
    public CustomerView view() { return CustomerView.derive(providerStatus, walletStatus, recoveryStatus); }

    public UUID getId() { return id; } public UUID getIntentId() { return intentId; } public UUID getWalletId() { return walletId; }
    public long getAmountPaise() { return amountPaise; } public String getCurrency() { return currency; } public String getProvider() { return provider; }
    public String getProviderReference() { return providerReference; } public String getIdempotencyKey() { return idempotencyKey; }
    public ProviderStatus getProviderStatus() { return providerStatus; } public WalletStatus getWalletStatus() { return walletStatus; }
    public RecoveryStatus getRecoveryStatus() { return recoveryStatus; } public Instant getCreatedAt() { return createdAt; }
    public Instant getInitiatedAt() { return initiatedAt; } public Instant getProviderVerifiedAt() { return providerVerifiedAt; }
    public Instant getNextCheckAt() { return nextCheckAt; }
}
