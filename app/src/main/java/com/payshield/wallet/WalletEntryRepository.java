package com.payshield.wallet;

import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WalletEntryRepository extends JpaRepository<WalletEntry, UUID> {
    /** Matches ix_wallet_entries_wallet_created (wallet_id, created_at DESC, id); id only makes ties stable. Slice: no count query. */
    Slice<WalletEntry> findByWalletIdOrderByCreatedAtDescIdAsc(UUID walletId, Pageable page);
}
