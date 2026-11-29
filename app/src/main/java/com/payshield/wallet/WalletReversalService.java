package com.payshield.wallet;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.PayShieldException;
import com.payshield.payment.PaymentAttempt;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The compensating half of the ledger (§13: one full credit and at most one full reversal per attempt). Runs inside the
 * caller's transaction, which already holds intent → attempt; the wallet lock comes last. uq(attempt_id, entry_type) is
 * the backstop against a second REVERSAL, as it is for CREDIT.
 */
@Service
public class WalletReversalService {
    private final WalletRepository wallets; private final WalletEntryRepository entries; private final AuditLog audit;
    WalletReversalService(WalletRepository wallets, WalletEntryRepository entries, AuditLog audit) {
        this.wallets = wallets; this.entries = entries; this.audit = audit;
    }

    /**
     * Debits the credited amount back with a REVERSAL entry and marks the attempt's wallet REVERSED.
     *
     * @return false, changing nothing, when the wallet no longer holds the amount (it was spent): never a negative balance
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reverseCredit(PaymentAttempt locked, String source, Instant now) {
        var wallet = wallets.findByIdForUpdate(locked.getWalletId()).orElseThrow(PayShieldException::notFound);
        long after;
        try { after = wallet.debit(locked.getAmountPaise()); }
        catch (Wallet.InsufficientBalanceException e) { return false; }
        entries.save(WalletEntry.reversal(wallet.getId(), locked.getId(), locked.getAmountPaise(), after, now));
        locked.markWalletReversed(now);
        audit.record("payment_attempt", locked.getId(), Actor.SYSTEM, "WALLET_REVERSED", Map.of("amountPaise", locked.getAmountPaise(), "source", source));
        return true;
    }
}
