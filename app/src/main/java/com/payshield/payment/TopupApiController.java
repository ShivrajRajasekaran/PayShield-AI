package com.payshield.payment;

import com.payshield.identity.CustomerPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 201 + Location for a new intent, 200 for an idempotent replay (same key, same body). */
@RestController
@RequestMapping("/api/v1/topups")
class TopupApiController {
    record CreateTopupRequest(@NotNull Long amountPaise, @NotBlank String currency) {}

    private final TopupService topups;
    TopupApiController(TopupService topups) { this.topups = topups; }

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
}
