package com.payshield.payment;

import com.payshield.common.error.CauseChain;
import com.payshield.payment.provider.ProviderPaymentSnapshot;
import com.payshield.wallet.WalletCreditService;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

/**
 * State commit and wallet credit are SEPARATE transactions: a credit failure never rolls back the verified provider status,
 * it stays visible (CREDIT_EXCEPTION) for the next status check or reconciliation.
 * Both methods refuse to run inside a transaction (e.g. a webhook handler wrapping them in one would join the two).
 */
@Service
public class PaymentSettlement {
    private static final Logger log = LoggerFactory.getLogger(PaymentSettlement.class);
    private final PaymentStateService state; private final WalletCreditService credit;

    PaymentSettlement(PaymentStateService state, WalletCreditService credit) { this.state = state; this.credit = credit; }

    public PaymentStateService.ApplyResult settle(UUID attemptId, ProviderPaymentSnapshot snapshot, String source) {
        requireNoTransaction();
        var result = state.applySnapshot(attemptId, snapshot, source);
        if (result.creditDue()) creditSafely(attemptId);
        return result;
    }

    /** Credits a verified attempt; on failure records CREDIT_EXCEPTION instead of throwing. */
    public void creditSafely(UUID attemptId) {
        requireNoTransaction();
        try {
            credit.creditVerifiedAttempt(attemptId);
        } catch (RuntimeException e) {
            log.warn("wallet credit failed attempt={} cause={}", attemptId, CauseChain.of(e));
            state.markCreditFailed(attemptId, e.getClass().getSimpleName());
        }
    }

    private static void requireNoTransaction() {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(), "PaymentSettlement must run outside any transaction");
    }
}
