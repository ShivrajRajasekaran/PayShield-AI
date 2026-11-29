package com.payshield.wallet;

import com.payshield.common.error.PayShieldException;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reads are keyed by the authenticated customer's id only, so one customer can never address another's wallet. */
@Service
@Transactional(readOnly = true)
public class WalletQueryService {
    public static final int MAX_PAGE_SIZE = 100;
    private final WalletRepository wallets; private final WalletEntryRepository entries;
    WalletQueryService(WalletRepository wallets, WalletEntryRepository entries) { this.wallets = wallets; this.entries = entries; }

    public WalletViews.Balance balance(UUID customerId) {
        return wallets.findByCustomerId(customerId).map(WalletViews.Balance::of).orElseThrow(PayShieldException::notFound);
    }

    /**
     * {@code size} is clamped to 1..{@value #MAX_PAGE_SIZE}; a negative {@code page} reads the first page. A page whose
     * offset exceeds int range (Spring Data would throw) is necessarily past the end, so it is empty like any other.
     */
    public WalletViews.EntryPage entries(UUID customerId, int page, int size) {
        var wallet = wallets.findByCustomerId(customerId).orElseThrow(PayShieldException::notFound);
        int capped = Math.clamp(size, 1, MAX_PAGE_SIZE), from = Math.max(page, 0);
        if ((long) from * capped > Integer.MAX_VALUE) return new WalletViews.EntryPage(List.of(), from, capped, false);
        var result = entries.findByWalletIdOrderByCreatedAtDescIdAsc(wallet.getId(), PageRequest.of(from, capped));
        return new WalletViews.EntryPage(result.map(WalletViews.Entry::of).toList(), result.getNumber(), capped, result.hasNext());
    }
}
