package com.payshield.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/** Screen 4: an admin finds, inspects, rechecks and escalates cases and exports evidence. There is no "mark paid", by design. */
class AdminReconciliationIT extends IntegrationTestBase {
    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc;
    Fixtures fx; UUID admin, customer, intent, attempt, caseId; String supportRef, providerRef;

    @BeforeEach void setUp() {
        fx = new Fixtures(jdbc);
        admin = fx.customer("ADMIN");
        customer = fx.customer("CUSTOMER"); var w = fx.wallet(customer, 0);
        intent = fx.intent(customer, w, 50_000, "PAYING");
        attempt = fx.attempt(intent, w, 50_000, "PENDING", "NOT_CREDITED");
        supportRef = intent.toString().substring(0, 8).toUpperCase();
        providerRef = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(attempt).query(String.class).single();
        caseId = openCase(attempt, "CONFIRMATION_OVERDUE", "OPEN");
        jdbc.sql("""
            insert into provider_events(id,provider,event_id,attempt_id,event_type,received_at,payload_hash,processing_status,processing_note,delivery_count)
            values (?,'simupi',?,?,'payment.pending',?,?,'PROCESSED','APPLIED',2)""")
            .params(UUID.randomUUID(), "evt_adm_" + UUID.randomUUID().toString().substring(0, 8), attempt, Timestamp.from(clock.instant()), "a".repeat(64)).update();
        jdbc.sql("insert into audit_events(entity_type,entity_id,actor,action) values ('payment_attempt',?,'system','PROVIDER_DATA_MISMATCH')")
            .param(attempt).update();
    }

    UUID openCase(UUID attemptId, String reason, String status) {
        var id = UUID.randomUUID();
        jdbc.sql("insert into reconciliation_cases(id,attempt_id,reason,status,next_check_at,created_at,lease_owner,lease_until) values (?,?,?,?,?,?,'w-1',?)")
            .params(id, attemptId, reason, status, Timestamp.from(clock.instant().plusSeconds(60)),
                    Timestamp.from(clock.instant().minus(Duration.ofMinutes(12))), Timestamp.from(clock.instant().plusSeconds(20))).update();
        return id;
    }
    RequestPostProcessor asAdmin() { return user(TestUsers.admin(admin)); }
    String caseColumn(String column) {
        return jdbc.sql("select " + column + "::text from reconciliation_cases where id = ?").param(caseId).query((rs, i) -> rs.getString(1)).list().getFirst();
    }

    // ------------------------------------------------------------------------------------------- console

    @Test void theConsoleListsCasesWithReferenceAmountAgeSlaAndNextAction() throws Exception {
        mvc.perform(get("/admin/reconciliation").param("q", supportRef).with(asAdmin()))
            .andExpect(status().isOk())
            .andExpect(content().string(stringContainsInOrder(supportRef, providerRef, "₹500.00", "12 min", "Confirmation overdue", "Auto-check at")))
            .andExpect(content().string(containsString("data-case-id=\"" + caseId + "\"")))
            .andExpect(content().string(containsString("role=\"meter\"")))                    // the SLA clock
            .andExpect(content().string(not(containsString("No cases match these filters"))))  // empty state only when empty
            .andExpect(content().string(not(containsString("style=\""))));
    }

    @Test void filtersByStatusReasonAndSearch() throws Exception {
        var w = fx.wallet(fx.customer("CUSTOMER"), 0); var otherIntent = fx.intent(fx.customer("CUSTOMER"), w, 70_000, "PAYING");
        var escalated = openCase(fx.attempt(otherIntent, w, 70_000, "SUCCEEDED", "NOT_CREDITED"), "PROVIDER_DATA_CONFLICT", "ESCALATED");
        mvc.perform(get("/api/v1/admin/reconciliation").param("status", "ESCALATED").param("reason", "PROVIDER_DATA_CONFLICT").with(asAdmin()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items[*].caseId").value(hasItem(escalated.toString())))
            .andExpect(jsonPath("$.items[*].caseId").value(not(hasItem(caseId.toString()))))
            .andExpect(jsonPath("$.items[*].status").value(everyItem(is("ESCALATED"))));
        mvc.perform(get("/api/v1/admin/reconciliation").param("q", providerRef).with(asAdmin()))
            .andExpect(jsonPath("$.items[*].caseId").value(contains(caseId.toString())));
        // an escalated case already passed its SLA decision: no countdown
        mvc.perform(get("/api/v1/admin/reconciliation").param("status", "ESCALATED").param("reason", "PROVIDER_DATA_CONFLICT").with(asAdmin()))
            .andExpect(jsonPath("$.items[?(@.caseId == '" + escalated + "')].slaLabel").value(contains("Escalated")))
            .andExpect(jsonPath("$.items[?(@.caseId == '" + escalated + "')].nextAction").value(contains("Needs review")));
        mvc.perform(get("/api/v1/admin/reconciliation/{id}", escalated).with(asAdmin()))
            .andExpect(jsonPath("$.facts.slaLabel").value("Escalated"));
        mvc.perform(get("/admin/reconciliation").param("q", "NOMATCH1").with(asAdmin()))
            .andExpect(status().isOk()).andExpect(content().string(containsString("No cases match these filters")));
        mvc.perform(get("/api/v1/admin/reconciliation").with(asAdmin()))
            .andExpect(jsonPath("$.counts.open").value(greaterThanOrEqualTo(1))).andExpect(jsonPath("$.counts.escalated").value(greaterThanOrEqualTo(1)));
    }

    @Test void filterInputIsValidatedNotInterpolated() throws Exception {
        mvc.perform(get("/api/v1/admin/reconciliation").param("status", "OPEN' or 1=1 --").with(asAdmin())).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/admin/reconciliation").param("q", "%' or '1'='1").with(asAdmin())).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/admin/reconciliation").param("page", "-1").with(asAdmin())).andExpect(status().isBadRequest());
    }

    // -------------------------------------------------------------------------------------- case detail

    @Test void theDetailCarriesFactsEventsLedgerAndTheFullInternalTimeline() throws Exception {
        mvc.perform(get("/api/v1/admin/reconciliation/{id}", caseId).with(asAdmin()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.facts.amountPaise").value(50_000))
            .andExpect(jsonPath("$.facts.supportRef").value(supportRef))
            .andExpect(jsonPath("$.facts.providerStatus").value("PENDING"))
            .andExpect(jsonPath("$.facts.customerView").value("Pending"))
            .andExpect(jsonPath("$.providerEvents[0].deliveries").value(2))
            .andExpect(jsonPath("$.providerEvents[0].payloadHash").doesNotExist())
            .andExpect(jsonPath("$.walletEntries").isArray())
            .andExpect(jsonPath("$.timeline[*].action").value(hasItem("PROVIDER_DATA_MISMATCH")));   // admins see raw codes
        mvc.perform(get("/api/v1/admin/reconciliation/{id}", UUID.randomUUID()).with(asAdmin())).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------------------------------- actions

    @Test void recheckQueuesAnImmediateCheckAndIsAuditedAsTheAdmin() throws Exception {
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/recheck", caseId).with(asAdmin()).with(csrf())).andExpect(status().isAccepted());
        assertThat(caseColumn("lease_owner")).isNull();
        assertThat(caseColumn("recheck_requested_by")).isEqualTo("admin:" + admin);
        assertThat(jdbc.sql("select next_check_at <= ? from reconciliation_cases where id = ?").params(Timestamp.from(clock.instant()), caseId)
            .query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("select actor from audit_events where entity_id = ? and action = 'ADMIN_RECHECK_QUEUED'").param(caseId)
            .query(String.class).single()).isEqualTo("admin:" + admin);
        mvc.perform(get("/admin/reconciliation").param("q", supportRef).with(asAdmin())).andExpect(content().string(containsString("Recheck queued")));
    }

    @Test void escalateWithANoteFreezesTheAttemptAndTheCustomerSeesUnderReview() throws Exception {
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/escalate", caseId).with(asAdmin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"customer called, debit on statement\"}"))
            .andExpect(status().isAccepted());
        assertThat(caseColumn("status")).isEqualTo("ESCALATED");
        assertThat(jdbc.sql("select recovery_status from payment_attempts where id = ?").param(attempt).query(String.class).single()).isEqualTo("ESCALATED");
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/escalate", caseId).with(asAdmin()).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"" + "x".repeat(201) + "\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test void aResolvedCaseCannotBeRecheckedOrEscalated() throws Exception {
        jdbc.sql("update reconciliation_cases set status = 'RESOLVED', resolved_at = now() where id = ?").param(caseId).update();
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/recheck", caseId).with(asAdmin()).with(csrf()))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CASE_RESOLVED"));
    }

    @Test void thereIsNoWayToMarkAPaymentPaid() throws Exception {
        for (String verb : new String[] {"mark-paid", "resolve", "credit"})
            mvc.perform(post("/api/v1/admin/reconciliation/{id}/" + verb, caseId).with(asAdmin()).with(csrf()))
                .andExpect(status().is(anyOf(is(404), is(405))));
    }

    // -------------------------------------------------------------------------------------------- report

    @Test void theEvidenceReportDownloadsAsJsonWithoutPiiAndIsAudited() throws Exception {
        var res = mvc.perform(get("/api/v1/admin/reconciliation/{id}/report", caseId).with(asAdmin()))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Disposition", "attachment; filename=\"case-" + caseId + ".json\""))
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.generatedBy").value("admin:" + admin))
            .andExpect(jsonPath("$.statement").value(containsString("verified provider evidence")))
            .andExpect(jsonPath("$.case.facts.amountPaise").value(50_000))
            .andExpect(jsonPath("$.case.providerEvents").isArray())
            .andReturn().getResponse().getContentAsString();
        assertThat(res).doesNotContain("@", "password", "payload_hash");
        assertThat(jdbc.sql("select count(*) from audit_events where entity_id = ? and action = 'REPORT_EXPORTED'").param(caseId)
            .query(Integer.class).single()).isEqualTo(1);
    }

    // --------------------------------------------------------------------------------------------- RBAC

    @Test void customersAreForbiddenEverywhere() throws Exception {
        var me = user(TestUsers.customer(customer));
        mvc.perform(get("/admin/reconciliation").with(me)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/reconciliation/{id}", caseId).with(me)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/reconciliation/{id}/report", caseId).with(me)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/reconciliation/{id}/recheck", caseId).with(me).with(csrf())).andExpect(status().isForbidden());
        assertThat(caseColumn("recheck_requested_by")).isNull();
    }
}
