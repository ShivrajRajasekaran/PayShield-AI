package com.payshield.reconciliation;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

interface ReconciliationCaseRepository extends JpaRepository<ReconciliationCase, UUID> {
    /** A projection, so the locked load below is the transaction's FIRST load of the case (see PaymentLocks). */
    @Query("select c.attemptId from ReconciliationCase c where c.id = :id")
    Optional<UUID> findAttemptIdById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ReconciliationCase c where c.id = :id")
    Optional<ReconciliationCase> findByIdForUpdate(UUID id);
}
