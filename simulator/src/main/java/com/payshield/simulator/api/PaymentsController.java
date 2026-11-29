package com.payshield.simulator.api;

import com.payshield.simulator.ledger.SimPayment;
import com.payshield.simulator.ledger.SimPaymentStore;
import com.payshield.simulator.ledger.SimPaymentStore.CreateResult;
import com.payshield.simulator.scenario.Scenario;
import com.payshield.simulator.scenario.ScenarioEngine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Provider create (idempotent: 201 new, 200 replay, 409 key reused with another body or merchant reference taken) and lookup. */
@RestController
@RequestMapping("/sim/v1/payments")
class PaymentsController {
    /** merchantReference must round-trip through GET /{merchantReference}: no '/', '?', '#' etc. (the app sends a UUID). */
    record CreatePaymentRequest(@NotNull @Pattern(regexp = "[A-Za-z0-9-]{8,64}") String merchantReference, @Positive long amountPaise,
                                @NotNull @Pattern(regexp = "INR") String currency) {}
    record PaymentResponse(String providerReference, String merchantReference, long amountPaise, String currency, String status, String recovery) {
        static PaymentResponse of(SimPayment p) { return new PaymentResponse(p.providerReference(), p.merchantReference(), p.amountPaise(), p.currency(), p.status().name(), p.recovery().name()); }
    }
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PaymentsController.class);
    private final SimPaymentStore store; private final ScenarioEngine engine; private final boolean forcingAllowed;
    PaymentsController(SimPaymentStore store, ScenarioEngine engine, Environment env) {
        this.store = store; this.engine = engine; this.forcingAllowed = env.matchesProfiles("chaos | test");
    }

    /** X-Sim-Scenario overrides the magic amount, but only under the chaos/test profiles (D4); elsewhere it is ignored. */
    @PostMapping
    ResponseEntity<?> create(@RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9-]{8,64}") String key,
                             @RequestHeader(name = "X-Sim-Scenario", required = false) String forced,
                             @Valid @RequestBody CreatePaymentRequest req) {
        var scenario = forced != null && forcingAllowed ? parse(forced) : Scenario.fromAmount(req.amountPaise());
        if (scenario == null) return ResponseEntity.badRequest().body(Map.of("error", "UNKNOWN_SCENARIO"));
        if (scenario == Scenario.TIMEOUT_BEFORE_ACCEPT && engine.firstTimeoutFor(key)) {
            engine.holdReply();                                           // the merchant times out; nothing was recorded
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String hash = sha256(req.merchantReference() + "|" + req.amountPaise() + "|" + req.currency());
        // AMOUNT_MISMATCH: the provider records (and reports everywhere) a different whole-paise amount than requested
        long recorded = scenario == Scenario.AMOUNT_MISMATCH ? req.amountPaise() + 100 : req.amountPaise();
        return switch (store.create(key, req.merchantReference(), recorded, req.currency(), hash, scenario)) {
            case CreateResult.Created c -> {
                log.info("payment created merchantRef={} scenario={} status={}", c.p().merchantReference(), scenario, c.p().status());
                if (engine.onCreated(c.p())) engine.holdReply();          // accepted, but answered after the merchant gave up
                yield ResponseEntity.status(HttpStatus.CREATED).body(PaymentResponse.of(c.p()));
            }
            case CreateResult.Replayed r -> ResponseEntity.ok(PaymentResponse.of(r.p()));
            case CreateResult.Conflict x -> ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", x.reason().name()));
        };
    }

    @GetMapping("/{merchantReference}")
    ResponseEntity<PaymentResponse> lookup(@PathVariable String merchantReference) {
        var found = store.find(merchantReference);
        log.info("payment lookup found={} status={}", found.isPresent(), found.map(p -> p.status().name()).orElse("-"));
        return found.map(PaymentResponse::of).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    private static Scenario parse(String name) {
        try { return Scenario.valueOf(name); } catch (IllegalArgumentException e) { return null; }
    }

    private static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
