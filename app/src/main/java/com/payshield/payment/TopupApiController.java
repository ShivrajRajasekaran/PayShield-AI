package com.payshield.payment;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.web.Cooldowns;
import com.payshield.identity.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Clock;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * 201 + Location for a new intent, 200 for an idempotent replay (same key, same body). Every {id} route is owner-scoped:
 * another customer's intent is a 404 identical to an unknown one.
 */
@RestController
@RequestMapping("/api/v1/topups")
class TopupApiController {
    record CreateTopupRequest(@NotNull Long amountPaise, @NotBlank String currency) {}
    record PayRequest(boolean acknowledgeRisk) {}

    private final TopupService topups; private final PaymentOrchestrator orchestrator; private final PaymentVerificationService verification;
    private final PaymentAttemptRepository attempts; private final Clock clock; private final Cooldowns statusChecks;

    TopupApiController(TopupService topups, PaymentOrchestrator orchestrator, PaymentVerificationService verification,
                       PaymentAttemptRepository attempts, PaymentProperties props, Clock clock) {
        this.topups = topups; this.orchestrator = orchestrator; this.verification = verification; this.attempts = attempts; this.clock = clock;
        this.statusChecks = new Cooldowns(props.statusCheckCooldown(), ErrorCode.STATUS_CHECK_TOO_SOON);
    }

    @PostMapping
    ResponseEntity<TopupViews.TopupView> create(@AuthenticationPrincipal CustomerPrincipal me,
                                                @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                @Valid @RequestBody CreateTopupRequest body) {
        var result = topups.create(me.id(), key, body.amountPaise(), body.currency());
        return result.created() ? ResponseEntity.created(URI.create("/api/v1/topups/" + result.view().id())).body(result.view())
                                : ResponseEntity.ok(result.view());
    }

    @GetMapping("/{id}")
    TopupViews.TopupView get(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) { return topups.get(me.id(), id); }

    /**
     * Returns the intent's current view (200) — also for a repeated or concurrent click, which joins the one live attempt.
     * The Idempotency-Key keeps the mutating-API contract uniform; deduplication itself is per intent (one live attempt).
     */
    @PostMapping("/{id}/pay")
    TopupViews.TopupView pay(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @RequestBody(required = false) PayRequest body) {
        IdempotencyKeys.require(key);
        orchestrator.pay(me.id(), id, body != null && body.acknowledgeRisk());
        return topups.get(me.id(), id);
    }

    /** Asks the provider for the live attempt's status; at most once per intent per cooldown (429 + Retry-After). */
    @PostMapping("/{id}/status-check")
    TopupViews.TopupView statusCheck(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        topups.get(me.id(), id);                                       // ownership first: a stranger gets 404, never a 429
        statusChecks.acquire(id, clock.instant());
        attempts.findLiveByIntentId(id).ifPresent(a -> verification.verify(a.getId()));
        return topups.get(me.id(), id);
    }
}
