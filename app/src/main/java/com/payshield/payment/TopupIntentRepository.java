package com.payshield.payment;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface TopupIntentRepository extends JpaRepository<TopupIntent, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TopupIntent i where i.id = :id")
    Optional<TopupIntent> findByIdForUpdate(UUID id);
}
