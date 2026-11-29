package com.payshield.support;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.payshield.common.audit.Actor;
import com.payshield.common.audit.AuditLog;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.identity.CustomerPrincipal;
import com.payshield.reconciliation.ReconciliationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * §14 admin API (ADMIN role, enforced by SecurityConfig for /api/v1/admin/**). Actions are recheck and escalate only:
 * there is deliberately no endpoint that marks a payment paid or moves money; only verified provider evidence does that.
 */
@RestController
@RequestMapping("/api/v1/admin/reconciliation")
@Tag(name = "Admin: reconciliation", description = "ADMIN only. Recheck and escalate; there is deliberately no way to mark a payment paid.")
class AdminReconciliationApiController {
    record EscalateRequest(@Size(max = 200) String note) {}
    record Report(String format, Instant generatedAt, String generatedBy, String statement, @JsonProperty("case") AdminCases.Detail caseFile) {}
    static final String STATEMENT = "Facts are as recorded by PayShield from verified provider evidence. PayShield cannot see bank ledgers; "
        + "a missing credit or a debit not shown here is a reconciliation question for the provider, not a confirmed outcome.";

    private final AdminCases cases; private final ReconciliationService reconciliation; private final AuditLog audit; private final Clock clock;
    AdminReconciliationApiController(AdminCases cases, ReconciliationService reconciliation, AuditLog audit, Clock clock) {
        this.cases = cases; this.reconciliation = reconciliation; this.audit = audit; this.clock = clock;
    }

    @GetMapping
    @Operation(summary = "List reconciliation cases", description = "Filters: status, reason, and exact search by support reference, provider reference or case id.")
    AdminCases.Page list(@RequestParam(defaultValue = "ACTIVE") AdminCases.StatusFilter status, @RequestParam(required = false) AdminCases.Reason reason,
                         @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page) {
        return cases.list(filter(status, reason, q, page), clock.instant());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Case detail", description = "Facts, provider events (no payloads), ledger entries and the full audit timeline.")
    AdminCases.Detail detail(@PathVariable UUID id) { return cases.detail(id, clock.instant()); }

    @PostMapping("/{id}/recheck")
    @Operation(summary = "Queue a provider status recheck", description = "Runs on the next worker cycle. On a disputed payment it refreshes evidence once and never credits.")
    @ApiResponses({@ApiResponse(responseCode = "202", description = "Queued; returns the case detail."), @ApiResponse(responseCode = "409", description = "`CASE_RESOLVED`.")})
    ResponseEntity<AdminCases.Detail> recheck(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        reconciliation.adminRecheck(id, me.id());
        return ResponseEntity.accepted().body(cases.detail(id, clock.instant()));
    }

    @PostMapping("/{id}/escalate")
    @Operation(summary = "Escalate to a person", description = "Freezes automatic crediting; the customer sees Under review. Optional note of at most 200 characters, no personal data.")
    @ApiResponses({@ApiResponse(responseCode = "202", description = "Escalated; returns the case detail."), @ApiResponse(responseCode = "409", description = "`CASE_RESOLVED`.")})
    ResponseEntity<AdminCases.Detail> escalate(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id,
                                               @Valid @RequestBody(required = false) EscalateRequest body) {
        reconciliation.adminEscalate(id, me.id(), body == null ? null : body.note());
        return ResponseEntity.accepted().body(cases.detail(id, clock.instant()));
    }

    /** A downloadable, self-describing evidence file. Exporting is itself audited (who took which facts out, and when). */
    @GetMapping(path = "/{id}/report", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Download the evidence report", description = "A JSON attachment of the verified facts and timeline. The export itself is audited.")
    ResponseEntity<Report> report(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id) {
        var now = clock.instant();
        var detail = cases.detail(id, now);
        var actor = Actor.admin(me.id());
        audit.record("reconciliation_case", id, actor, "REPORT_EXPORTED", Map.of("attemptId", detail.facts().attemptId().toString()));
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("case-" + id + ".json").build().toString())
            .body(new Report("payshield-case-evidence/1", now, actor.id(), STATEMENT, detail));
    }

    static AdminCases.Filter filter(AdminCases.StatusFilter status, AdminCases.Reason reason, String q, int page) {
        try { return new AdminCases.Filter(status, reason, q, page); }
        catch (IllegalArgumentException e) {
            throw new PayShieldException(ErrorCode.VALIDATION_FAILED, "Search by support reference, provider reference or case id (letters, digits, hyphen).");
        }
    }
}
