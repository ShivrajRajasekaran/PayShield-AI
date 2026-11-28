package com.payshield.payment;

import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.common.money.Money;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

/**
 * Idempotency-Key semantics (scoped per customer, enforced by uq_topup_intents_customer_idem): the first request creates
 * the intent; a replay with the same body returns that intent in its CURRENT state; the same key with a different body
 * is a 409. Concurrent duplicates race on the unique index — exactly one insert wins, the rest replay it.
 */
@Service
public class TopupService {
    public record CreateResult(TopupViews.TopupView view, boolean created) {}
    private static final String IDEMPOTENCY_CONSTRAINT = "uq_topup_intents_customer_idem";

    private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts; private final WalletRepository wallets;
    private final PayShieldTopupProperties props; private final TransactionTemplate tx; private final AuditLog audit; private final Clock clock;

    TopupService(TopupIntentRepository intents, PaymentAttemptRepository attempts, WalletRepository wallets, PayShieldTopupProperties props,
                 TransactionTemplate tx, AuditLog audit, Clock clock) {
        this.intents = intents; this.attempts = attempts; this.wallets = wallets; this.props = props; this.tx = tx; this.audit = audit; this.clock = clock;
    }

    /** @throws IllegalStateException inside an outer transaction: a duplicate-key insert would abort it before the replay. */
    public CreateResult create(UUID customerId, String idempotencyKey, long amountPaise, String currency) {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(), "TopupService.create must not run inside an outer transaction");
        IdempotencyKeys.require(idempotencyKey);
        if (!"INR".equals(currency)) throw new PayShieldException(ErrorCode.VALIDATION_FAILED, "Only INR is supported.");
        // v1 canonical form; if fields are added, keep the v1 byte form when they are absent/default, or store the hash
        // version, so in-flight retries don't get false 409s.
        String hash = IdempotencyKeys.sha256("v1|" + amountPaise + "|" + currency);
        return intents.findByCustomerIdAndIdempotencyKey(customerId, idempotencyKey)
            .map(existing -> replay(existing, hash))
            .orElseGet(() -> insertOrReplay(customerId, idempotencyKey, amountPaise, hash));
    }

    /** Package-private so the lost-race path is testable without the pre-check. Limits apply to new intents only. */
    CreateResult insertOrReplay(UUID customerId, String key, long amountPaise, String hash) {
        if (amountPaise < props.minPaise() || amountPaise > props.maxPaise())
            throw new PayShieldException(ErrorCode.AMOUNT_OUT_OF_RANGE, "Amount must be between %s and %s."
                .formatted(Money.formatInr(props.minPaise()), Money.formatInr(props.maxPaise())));
        try {
            return tx.execute(s -> {
                var wallet = wallets.findByCustomerId(customerId).orElseThrow(PayShieldException::notFound);
                var now = clock.instant();
                var intent = intents.saveAndFlush(TopupIntent.open(customerId, wallet.getId(), amountPaise, key, hash, now, now.plus(props.intentTtl())));
                audit.record("topup_intent", intent.getId(), Actor.customer(customerId), "INTENT_CREATED", Map.of("amountPaise", amountPaise));
                return new CreateResult(TopupViews.of(intent, null, now), true);
            });
        } catch (DataIntegrityViolationException e) {
            if (!violates(e, IDEMPOTENCY_CONSTRAINT)) throw e;
            // PostgreSQL blocks the losing insert until the winner commits, so the winner's row is visible here.
            return intents.findByCustomerIdAndIdempotencyKey(customerId, key).map(existing -> replay(existing, hash)).orElseThrow(() -> e);
        }
    }

    private static boolean violates(Throwable e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof ConstraintViolationException c) return constraint.equals(c.getConstraintName());
        return false;
    }

    private CreateResult replay(TopupIntent existing, String hash) {
        if (!existing.getRequestHash().equals(hash))
            throw new PayShieldException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used with a different request.");
        return new CreateResult(view(existing, clock.instant()), false);
    }

    public TopupViews.TopupView get(UUID customerId, UUID intentId) {
        return view(intents.findByIdAndCustomerId(intentId, customerId).orElseThrow(PayShieldException::notFound), clock.instant());
    }

    /** The customer's 10 latest top-ups, newest first. One current-attempt query per row: N+1 (<= 10) accepted for the MVP. */
    public List<TopupViews.TopupView> recent(UUID customerId) {
        var now = clock.instant();
        return intents.findTop10ByCustomerIdOrderByCreatedAtDesc(customerId).stream().map(i -> view(i, now)).toList();
    }

    /** The single place an intent becomes a customer view: always with its current (live-first) attempt. */
    private TopupViews.TopupView view(TopupIntent intent, Instant now) {
        return TopupViews.of(intent, attempts.findCurrentByIntentId(intent.getId()).orElse(null), now);
    }
}
