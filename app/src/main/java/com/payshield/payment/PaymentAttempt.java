package com.payshield.payment;

import com.payshield.payment.state.*;
import jakarta.persistence.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Entity
@Table(name = "payment_attempts")
public class PaymentAttempt {
    /**
     * Due-sweep safety net for a verified-but-uncredited attempt: if the process dies between committing SUCCEEDED and
     * crediting, the sweep still finds the attempt via next_check_at. Crediting clears it.
     */
    public static final Duration CREDIT_SAFETY_NET = Duration.ofSeconds(30);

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
            switch (to) {
                case SUCCEEDED -> {
                    providerVerifiedAt = now;
                    var safetyNet = now.plus(CREDIT_SAFETY_NET);
                    if (nextCheckAt == null || nextCheckAt.isAfter(safetyNet)) nextCheckAt = safetyNet;
                }
                case FAILED -> { providerVerifiedAt = now; nextCheckAt = null; }
                default -> {}
            }
        }
        return r;
    }

    /** @return CONFLICT (and escalates) if the provider answers with a reference other than the one already bound. */
    public TransitionResult accepted(String providerReference, Instant now, Instant confirmationDeadline) {
        if (this.providerReference != null && !this.providerReference.equals(providerReference)) {
            escalate(now); updatedAt = now;
            return TransitionResult.CONFLICT;
        }
        bindProviderReference(providerReference);
        recordInitiation(InitiationOutcome.ACCEPTED, now);
        if (providerStatus.isUnresolved()) nextCheckAt = confirmationDeadline;
        return TransitionResult.APPLIED;
    }

    /**
     * @return APPLIED when the attempt is now FAILED — callers reopen the intent ONLY then; CONFLICT (and escalates,
     *         keeping the recorded initiation outcome) when the provider already confirmed success.
     */
    public TransitionResult rejected(Instant now) {
        var r = applyProviderStatus(ProviderStatus.FAILED, now);
        if (r == TransitionResult.CONFLICT) { escalate(now); updatedAt = now; }
        else recordInitiation(InitiationOutcome.REJECTED, now);
        return r;
    }

    /**
     * A late timeout answer changes nothing already known: it never overwrites an ACCEPTED outcome, and once the provider
     * confirmed the payment (PENDING or terminal) it neither reopens reconciliation nor reschedules the check.
     */
    public void indeterminate(Instant now, Instant nextCheck) {
        applyProviderStatus(ProviderStatus.UNKNOWN, now);
        boolean confirmed = providerStatus.isTerminal() || providerStatus == ProviderStatus.PENDING;
        if (initiationOutcome == null || (!confirmed && initiationOutcome != InitiationOutcome.ACCEPTED))
            recordInitiation(InitiationOutcome.INDETERMINATE, now);
        if (confirmed) return;
        if (recoveryStatus == RecoveryStatus.NONE) recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING;
        nextCheckAt = nextCheck;
    }

    private void recordInitiation(InitiationOutcome outcome, Instant now) {
        initiationOutcome = outcome; if (initiatedAt == null) initiatedAt = now; updatedAt = now;
    }

    /**
     * Claims the right to re-send a never-confirmed initiation (same idempotency key). Allowed only once {@code grace} has
     * passed since the first send (or creation) AND no lease is running; a successful claim leases {@code next_check_at}
     * to {@code now + grace}, so overlapping verifiers cannot both send and the next re-send waits a full grace after this one.
     * {@code grace} must exceed the provider call's total timeout.
     */
    public boolean claimResend(Instant now, Duration grace) {
        boolean neverConfirmed = providerStatus == ProviderStatus.NOT_STARTED || providerStatus == ProviderStatus.INITIATED
            || providerStatus == ProviderStatus.UNKNOWN;
        boolean quiet = recoveryStatus == RecoveryStatus.NONE || recoveryStatus == RecoveryStatus.RECONCILIATION_PENDING;
        Instant firstSend = initiatedAt != null ? initiatedAt : createdAt;
        if (!neverConfirmed || !quiet || now.isBefore(firstSend.plus(grace)) || (nextCheckAt != null && now.isBefore(nextCheckAt))) return false;
        nextCheckAt = now.plus(grace); updatedAt = now;
        return true;
    }

    /** @throws IllegalStateException on a different reference; use {@link #accepted} for provider answers. */
    public void bindProviderReference(String ref) {
        if (providerReference == null) providerReference = ref;
        else if (!providerReference.equals(ref)) throw new IllegalStateException("provider reference changed");
    }

    /** Verified success, not yet credited, and no money-returning recovery under way. */
    public static boolean isCreditEligible(ProviderStatus p, WalletStatus w, RecoveryStatus r) {
        return p == ProviderStatus.SUCCEEDED
            && (w == WalletStatus.NOT_CREDITED || w == WalletStatus.CREDIT_EXCEPTION)
            && EnumSet.of(RecoveryStatus.NONE, RecoveryStatus.RECONCILIATION_PENDING, RecoveryStatus.ESCALATED).contains(r);
    }
    public boolean isCreditEligible() { return isCreditEligible(providerStatus, walletStatus, recoveryStatus); }

    public void markWalletCredited(Instant now) {
        if (!isCreditEligible()) throw new IllegalStateException("attempt is not credit-eligible");
        walletStatus = WalletStatus.CREDITED; updatedAt = now;
        if (recoveryStatus == RecoveryStatus.RECONCILIATION_PENDING) recoveryStatus = RecoveryStatus.NONE;
        nextCheckAt = null;
    }
    /** Opens reconciliation from NONE only: a credit failure never de-escalates or overrides a money-returning recovery. */
    public void markCreditException(Instant now, Instant nextCheck) {
        walletStatus = WalletStatus.CREDIT_EXCEPTION; nextCheckAt = nextCheck; updatedAt = now;
        if (recoveryStatus == RecoveryStatus.NONE) recoveryStatus = RecoveryStatus.RECONCILIATION_PENDING;
    }
    /** Only a credit can be reversed. */
    public void markWalletReversed(Instant now) {
        if (walletStatus != WalletStatus.CREDITED) throw new IllegalStateException("wallet is " + walletStatus + ", not CREDITED");
        walletStatus = WalletStatus.REVERSED; updatedAt = now;
    }

    /**
     * Forward-only: REFUNDED/REVERSED are final, REFUND_PENDING may only resolve or escalate. RECONCILIATION_PENDING → NONE
     * stays allowed (reconciliation resolving a case). Setting the current value is a no-op.
     */
    public void setRecovery(RecoveryStatus to, Instant now) {
        if (to == recoveryStatus) return;
        boolean allowed = switch (recoveryStatus) {
            case REFUNDED, REVERSED -> false;
            case REFUND_PENDING -> to == RecoveryStatus.REFUNDED || to == RecoveryStatus.REVERSED || to == RecoveryStatus.ESCALATED;
            case NONE, RECONCILIATION_PENDING, ESCALATED -> true;
        };
        if (!allowed) throw new IllegalStateException("recovery " + recoveryStatus + " -> " + to + " not allowed");
        recoveryStatus = to; updatedAt = now;
    }
    public void escalate(Instant now) {
        if (recoveryStatus == RecoveryStatus.NONE || recoveryStatus == RecoveryStatus.RECONCILIATION_PENDING) {
            recoveryStatus = RecoveryStatus.ESCALATED; updatedAt = now;
        }
    }
    public void scheduleCheck(Instant at) { nextCheckAt = at; }
    public CustomerView view() { return CustomerView.derive(providerStatus, walletStatus, recoveryStatus); }

    public UUID getId() { return id; } public UUID getIntentId() { return intentId; } public UUID getWalletId() { return walletId; }
    public long getAmountPaise() { return amountPaise; } public String getCurrency() { return currency; } public String getProvider() { return provider; }
    public String getProviderReference() { return providerReference; } public String getIdempotencyKey() { return idempotencyKey; }
    public ProviderStatus getProviderStatus() { return providerStatus; } public WalletStatus getWalletStatus() { return walletStatus; }
    public RecoveryStatus getRecoveryStatus() { return recoveryStatus; } public InitiationOutcome getInitiationOutcome() { return initiationOutcome; }
    public Instant getCreatedAt() { return createdAt; } public Instant getUpdatedAt() { return updatedAt; }
    public Instant getInitiatedAt() { return initiatedAt; } public Instant getProviderVerifiedAt() { return providerVerifiedAt; }
    public Instant getNextCheckAt() { return nextCheckAt; }
}
