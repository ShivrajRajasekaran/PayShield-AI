package com.payshield.payment;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.common.money.Money;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotency-Key semantics (scoped per customer, enforced by uq_topup_intents_customer_idem): the first request creates
 * the intent; a replay with the same body returns that intent in its CURRENT state; the same key with a different body
 * is a 409. Concurrent duplicates race on the unique index — exactly one insert wins, the rest replay it.
 */
@Service
public class TopupService {
    public record CreateResult(TopupViews.TopupView view, boolean created) {}

    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final WalletRepository wallets;
    private final PayShieldTopupProperties props; private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;

    TopupService(TopupIntentRepository intents, PaymentAttemptRepository attempts, WalletRepository wallets, PayShieldTopupProperties props,
                 TransactionTemplate tx, AuditLog audit, Clock clock) {
        this.intents = intents; this.attempts = attempts; this.wallets = wallets; this.props = props; this.tx = tx; this.audit = audit; this.clock = clock;
    }

    public CreateResult create(UUID customerId, String idempotencyKey, long amountPaise, String currency) {
        IdempotencyKeys.require(idempotencyKey);
        if (!"INR".equals(currency)) throw new PayShieldException(ErrorCode.VALIDATION_FAILED, "Only INR is supported.");
        if (amountPaise < props.minPaise() || amountPaise > props.maxPaise())
            throw new PayShieldException(ErrorCode.AMOUNT_OUT_OF_RANGE, "Amount must be between %s and %s."
                .formatted(Money.formatInr(props.minPaise()), Money.formatInr(props.maxPaise())));
        String hash = IdempotencyKeys.sha256("v1|" + amountPaise + "|" + currency);
        return intents.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey)
            .map(existing -> replay(existing, hash))
            .orElseGet(() -> insertOrReplay(customerId, idempotencyKey, amountPaise, hash));
    }

    private CreateResult insertOrReplay(UUID customerId, String key, long amountPaise, String hash) {
        try {
            return tx.execute(s -> {
                var wallet = wallets.findByCustomerId(customerId).orElseThrow(PayShieldException::notFound);
                var now = clock.instant();
                var intent = intents.saveAndFlush(TopupIntent.open(customerId, wallet.getId(), amountPaise, key, hash, now, now.plus(props.intentTtl())));
                audit.record("topup_intent", intent.getId(), Actor.customer(customerId), "INTENT_CREATED", Map.of("amountPaise", amountPaise));
                return new CreateResult(TopupViews.of(intent, null, now), true);
            });
        } catch (DataIntegrityViolationException race) {
            // PostgreSQL blocks the losing insert until the winner commits, so the winner's row is visible here.
            return intents.findByCustomerIdAndIdempotencyKey(customerId, key).map(e -> replay(e, hash)).orElseThrow(() -> race);
        }
    }

    private CreateResult replay(TopupIntent existing, String hash) {
        if (!existing.getRequestHash().equals(hash))
            throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used with a different request.");
        var latest = attempts.findFirstByIntentIdOrderByCreatedAtDesc(existing.getId()).orElse(null);
        return new CreateResult(TopupViews.of(existing, latest, clock.instant()), false);
    }

    public TopupViews.TopupView get(UUID customerId, UUID intentId) {
        var intent = intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound);
        var latest = attempts.findFirstByIntentIdOrderByCreatedAtDesc(intentId).orElse(null);
        return TopupViews.of(intent, latest, clock.instant());
    }
}
