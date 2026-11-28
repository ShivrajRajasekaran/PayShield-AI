package com.payshield.wallet;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.PayShieldException;
import com.payshield.payment.PaymentLocks;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.WalletStatus;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WalletCreditService {
    public enum Outcome { CREDITED, ALREADY_CREDITED, NOT_ELIGIBLE }
    private final PaymentLocks locks; private final WalletRepository wallets; private final WalletEntryRepository entries;
    private final AuditLog audit; private final Clock clock; private final CreditFaultHook faultHook;

    WalletCreditService(PaymentLocks locks, WalletRepository wallets, WalletEntryRepository entries, AuditLog audit, Clock clock,
                        ObjectProvider<CreditFaultHook> faultHook) {
        this.locks = locks; this.wallets = wallets; this.entries = entries; this.audit = audit; this.clock = clock;
        this.faultHook = faultHook.getIfAvailable(() -> CreditFaultHook.NONE);
    }

    /**
     * Credits a provider-verified attempt exactly once. Lock order intent → attempt → wallet; the attempt row lock
     * serialises callers and uq(attempt_id, entry_type) is the final backstop. No network I/O happens in here.
     * <p>Never call this inside an outer transaction: it must own its transaction so a fault rolls back only the credit
     * (a joined outer transaction would be marked rollback-only) and so its row locks are the first loads of these rows.
     */
    @Transactional
    public Outcome creditVerifiedAttempt(UUID attemptId) {
        var locked = locks.lockAttempt(attemptId);
        var attempt = locked.attempt();
        if (attempt.getWalletStatus() == WalletStatus.CREDITED) return Outcome.ALREADY_CREDITED;
        // Week-1 hard stop (docs/decisions.md): every escalation is contradicted evidence, so no automatic credit.
        if (!attempt.isCreditEligible() || attempt.getRecoveryStatus() == RecoveryStatus.ESCALATED) return Outcome.NOT_ELIGIBLE;
        faultHook.beforeCredit(attempt);
        var wallet = wallets.findByIdForUpdate(attempt.getWalletId()).orElseThrow(PayShieldException::notFound);
        var now = clock.instant();
        long balanceAfter = wallet.credit(attempt.getAmountPaise());
        entries.save(WalletEntry.credit(wallet.getId(), attemptId, attempt.getAmountPaise(), balanceAfter, now));
        attempt.markWalletCredited(now);
        locked.intent().close(now);
        audit.record("payment_attempt", attemptId, Actor.SYSTEM, "WALLET_CREDITED", Map.of("amountPaise", attempt.getAmountPaise()));
        return Outcome.CREDITED;
    }
}
