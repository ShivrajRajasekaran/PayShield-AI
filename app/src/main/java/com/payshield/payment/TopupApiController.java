package com.payshield.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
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
@Tag(name = "Top-ups", description = "Create a wallet top-up, pay it, and read its status as verified from provider evidence.")
class TopupApiController {
    record CreateTopupRequest(@NotNull Long amountPaise, @NotBlank String currency) {}
    /** Boxed: Jackson 3 rejects a missing primitive, and the body (or the field) is optional: absent means "not acknowledged". */
    record PayRequest(Boolean acknowledgeRisk) {}

    private final TopupService topups; private final PaymentOrchestrator orchestrator; private final PaymentVerificationService verification;
    private final PaymentAttemptRepository attempts; private final Clock clock; private final Cooldowns statusChecks;

    TopupApiController(TopupService topups, PaymentOrchestrator orchestrator, PaymentVerificationService verification,
                       PaymentAttemptRepository attempts, PaymentProperties props, Clock clock) {
        this.topups = topups; this.orchestrator = orchestrator; this.verification = verification; this.attempts = attempts; this.clock = clock;
        this.statusChecks = new Cooldowns(props.statusCheckCooldown(), ErrorCode.STATUS_CHECK_TOO_SOON);
    }

    @PostMapping
    @Operation(summary = "Create a top-up intent", description = "Amount in integer paise, INR only. Idempotent per customer and Idempotency-Key.")
    @ApiResponses({@ApiResponse(responseCode = "201", description = "Created; `Location` points at the new top-up."),
                   @ApiResponse(responseCode = "200", description = "Idempotent replay (same key and body): the intent in its current state."),
                   @ApiResponse(responseCode = "409", description = "`IDEMPOTENCY_KEY_REUSED`: the key was used with a different body."),
                   @ApiResponse(responseCode = "422", description = "`AMOUNT_OUT_OF_RANGE`.")})
    ResponseEntity<TopupViews.TopupView> create(@AuthenticationPrincipal CustomerPrincipal me,
                                                @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                                @Valid @RequestBody CreateTopupRequest body) {
        var result = topups.create(me.id(), key, body.amountPaise(), body.currency());
        return result.created() ? ResponseEntity.created(URI.create("/api/v1/topups/" + result.view().id())).body(result.view())
                                : ResponseEntity.ok(result.view());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Read a top-up", description = "`view` and `message` are derived only from verified provider and ledger facts.")
    TopupViews.TopupView get(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) { return topups.get(me.id(), id); }

    /**
     * Returns the intent's current view (200). Idempotent per (customer, Idempotency-Key): the same key + body replays
     * (header {@code Idempotent-Replayed: true}) and never charges again; the same key with a different body is a 409.
     * A different key on an intent with a live attempt joins that attempt (one live attempt per intent).
     */
    @PostMapping("/{id}/pay")
    @Operation(summary = "Pay (idempotent initiation)", description = "Needs a fresh payment-health assessment. HIGH/UNKNOWN need `acknowledgeRisk: true`; "
        + "a hard outage blocks. A repeated or concurrent click joins the one live attempt: never a second provider charge for an unresolved top-up.")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "The top-up's current view.", headers = @Header(name = "Idempotent-Replayed",
                       description = "`true` when this key already paid: nothing was sent again.")),
                   @ApiResponse(responseCode = "409", description = "`IDEMPOTENCY_KEY_REUSED`, `INTENT_NOT_PAYABLE`, `RISK_ASSESSMENT_REQUIRED`, "
                       + "`RISK_ASSESSMENT_EXPIRED`, `ACKNOWLEDGEMENT_REQUIRED` or `HARD_OUTAGE`. Nothing was sent to the provider.")})
    ResponseEntity<TopupViews.TopupView> pay(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id,
                                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                             @RequestBody(required = false) PayRequest body) {
        var outcome = orchestrator.pay(me.id(), id, IdempotencyKeys.require(key), body != null && Boolean.TRUE.equals(body.acknowledgeRisk()));
        var response = ResponseEntity.ok();
        if (outcome == PaymentOrchestrator.PayOutcome.REPLAYED) response.header("Idempotent-Replayed", "true");
        return response.body(topups.get(me.id(), id));
    }

    /** Asks the provider for the live attempt's status; at most once per intent per cooldown (429 + Retry-After). */
    @PostMapping("/{id}/status-check")
    @Operation(summary = "Ask the provider for the latest status", description = "Never re-sends a confirmed payment; at most once per cooldown.")
    @ApiResponse(responseCode = "429", description = "`STATUS_CHECK_TOO_SOON`, with `Retry-After`.")
    TopupViews.TopupView statusCheck(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        topups.get(me.id(), id);                                       // ownership first: a stranger gets 404, never a 429
        statusChecks.acquire(id, clock.instant());
        attempts.findLiveByIntentId(id).ifPresent(a -> verification.verify(a.getId()));
        return topups.get(me.id(), id);
    }
}
