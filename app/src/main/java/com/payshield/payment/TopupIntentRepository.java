package com.payshield.payment;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface TopupIntentRepository extends JpaRepository<TopupIntent, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TopupIntent i where i.id = :id")
    Optional<TopupIntent> findByIdForUpdate(UUID id);

    Optional<TopupIntent> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    /** Ownership is part of the lookup: another customer's intent is indistinguishable from a missing one. */
    Optional<TopupIntent> findByIdAndCustomerId(UUID id, UUID customerId);

    /** The wallet page's recent history, newest first. */
    List<TopupIntent> findTop10ByCustomerIdOrderByCreatedAtDesc(UUID customerId);

    /** Owner-scoped AND locked: the first load of the intent in a pay transaction (lock order intent → attempt). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TopupIntent i where i.id = :id and i.customerId = :customerId")
    Optional<TopupIntent> findByIdAndCustomerIdForUpdate(UUID id, UUID customerId);
}
