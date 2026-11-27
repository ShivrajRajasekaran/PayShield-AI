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
}
