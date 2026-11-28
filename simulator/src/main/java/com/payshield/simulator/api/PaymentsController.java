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
    private final SimPaymentStore store; private final ScenarioEngine engine;
    PaymentsController(SimPaymentStore store, ScenarioEngine engine) { this.store = store; this.engine = engine; }

    @PostMapping
    ResponseEntity<?> create(@RequestHeader("Idempotency-Key") @Pattern(regexp = "[A-Za-z0-9-]{8,64}") String key,
                             @Valid @RequestBody CreatePaymentRequest req) {
        String hash = sha256(req.merchantReference() + "|" + req.amountPaise() + "|" + req.currency());
        return switch (store.create(key, req.merchantReference(), req.amountPaise(), req.currency(), hash, Scenario.fromAmount(req.amountPaise()))) {
            case CreateResult.Created c -> { engine.onCreated(c.p()); yield ResponseEntity.status(HttpStatus.CREATED).body(PaymentResponse.of(c.p())); }
            case CreateResult.Replayed r -> ResponseEntity.ok(PaymentResponse.of(r.p()));
            case CreateResult.Conflict x -> ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", x.reason().name()));
        };
    }

    @GetMapping("/{merchantReference}")
    ResponseEntity<PaymentResponse> lookup(@PathVariable String merchantReference) {
        return store.find(merchantReference).map(PaymentResponse::of).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    private static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
