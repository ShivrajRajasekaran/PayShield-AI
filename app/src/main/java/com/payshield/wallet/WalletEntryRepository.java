package com.payshield.wallet;

import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WalletEntryRepository extends JpaRepository<WalletEntry, UUID> {
    Page<WalletEntry> findByWalletIdOrderByCreatedAtDescIdDesc(UUID walletId, Pageable page);
    List<WalletEntry> findByAttemptIdOrderByCreatedAt(UUID attemptId);
}
