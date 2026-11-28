package com.payshield.payment;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from PaymentAttempt a where a.id = :id")
    Optional<PaymentAttempt> findByIdForUpdate(UUID id);

    /** Unlocked scalar read: intent_id is immutable, so it is safe to resolve before taking the intent lock. */
    @Query("select a.intentId from PaymentAttempt a where a.id = :id")
    Optional<UUID> findIntentIdById(UUID id);

    Optional<PaymentAttempt> findFirstByIntentIdOrderByCreatedAtDesc(UUID intentId);

    /** The one non-FAILED attempt of an intent, if any (uq_payment_attempts_one_live_per_intent). Unlocked. */
    @Query("select a from PaymentAttempt a where a.intentId = :intentId and a.providerStatus <> com.payshield.payment.state.ProviderStatus.FAILED")
    Optional<PaymentAttempt> findLiveByIntentId(UUID intentId);
}
