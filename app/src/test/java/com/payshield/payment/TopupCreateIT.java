package com.payshield.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.support.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.*;
import org.springframework.transaction.support.TransactionTemplate;

class TopupCreateIT extends IntegrationTestBase {
    static final String BODY = "{\"amountPaise\":50000,\"currency\":\"INR\"}";

    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired TopupService topups; @Autowired TransactionTemplate tx;
    Fixtures fx; UUID customer; UUID wallet;

    @BeforeEach void setUp() { fx = new Fixtures(jdbc); customer = fx.customer("CUSTOMER"); wallet = fx.wallet(customer, 0); }

    private ResultActions create(String key, String body) throws Exception { return create(customer, key, body); }

    private ResultActions create(UUID who, String key, String body) throws Exception {
        var req = post("/api/v1/topups").with(user(TestUsers.customer(who))).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content(body);
        if (key != null) req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    private static String id(ResultActions r) throws Exception { return JsonPath.read(r.andReturn().getResponse().getContentAsString(), "$.id"); }

    @Test void createsThenReplaysSameKey() throws Exception {
        String key = UUID.randomUUID().toString();
        String id = id(create(key, BODY).andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("OPEN")).andExpect(jsonPath("$.amountFormatted").value("₹500.00"))
            .andExpect(jsonPath("$.view").value("AWAITING_PAYMENT")));
        create(key, BODY).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
    }

    @Test void createdResponseShape() throws Exception {
        var r = create(UUID.randomUUID().toString(), BODY).andExpect(status().isCreated());
        String id = id(r);
        r.andExpect(header().string("Location", "/api/v1/topups/" + id))
         .andExpect(jsonPath("$.amountPaise").value(50_000))
         .andExpect(content().string(containsString("\"amount\":500.00")))             // BigDecimal scale survives on the wire
         .andExpect(jsonPath("$.currency").value("INR"))
         .andExpect(jsonPath("$.message").value("Check payment health, then pay to add money."))
         .andExpect(jsonPath("$.canPay").value(true))
         .andExpect(jsonPath("$.attempt").value(nullValue()));
        assertThat(jdbc.sql("select count(*) from audit_events where entity_type='topup_intent' and entity_id=? and action='INTENT_CREATED'")
            .param(UUID.fromString(id)).query(Integer.class).single()).isEqualTo(1);
        mvc.perform(get("/api/v1/topups/" + id).with(user(TestUsers.customer(customer))))
           .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id)).andExpect(jsonPath("$.view").value("AWAITING_PAYMENT"));
    }

    @Test void sameKeyDifferentBodyIs409() throws Exception {
        String key = UUID.randomUUID().toString();
        create(key, BODY).andExpect(status().isCreated());
        create(key, "{\"amountPaise\":60000,\"currency\":\"INR\"}").andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
            .andExpect(jsonPath("$.detail").value(not(containsString(key))));
        assertThat(intentCount(customer)).isEqualTo(1);
    }

    /** The key identifies the request, not its outcome: the replay shows where the top-up is NOW. */
    @Test void replayAfterStateChangeReturnsSameIntentWithCurrentView() throws Exception {
        String key = UUID.randomUUID().toString();
        UUID id = UUID.fromString(id(create(key, BODY).andExpect(status().isCreated())));
        UUID attempt = fx.attempt(id, wallet, 50_000, "INITIATED", "NOT_CREDITED");
        jdbc.sql("update topup_intents set status = 'PAYING' where id = ?").param(id).update();
        create(key, BODY).andExpect(status().isOk())
            .andExpect(header().doesNotExist("Location"))
            .andExpect(jsonPath("$.id").value(id.toString()))
            .andExpect(jsonPath("$.status").value("PAYING"))
            .andExpect(jsonPath("$.view").value("VERIFYING"))
            .andExpect(jsonPath("$.canPay").value(false))
            .andExpect(jsonPath("$.attempt.id").value(attempt.toString()));
        assertThat(intentCount(customer)).isEqualTo(1);
    }

    @Test void keyIsScopedPerCustomer() throws Exception {
        String key = UUID.randomUUID().toString();
        UUID other = fx.customer("CUSTOMER"); fx.wallet(other, 0);
        String mine = id(create(key, BODY).andExpect(status().isCreated()));
        String theirs = id(create(other, key, BODY).andExpect(status().isCreated()));
        assertThat(theirs).isNotEqualTo(mine);
        assertThat(intentCount(customer)).isEqualTo(1);
        assertThat(intentCount(other)).isEqualTo(1);
    }

    @Test void concurrentDuplicatesCreateExactlyOneIntent() throws Exception {
        String key = UUID.randomUUID().toString();
        int threads = 8;
        var ready = new CountDownLatch(threads); var start = new CountDownLatch(1);
        var results = new ArrayList<Future<MvcResult>>();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++)
                results.add(pool.submit(() -> { ready.countDown(); start.await(); return create(key, BODY).andReturn(); }));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var statuses = new ArrayList<Integer>(); var ids = new HashSet<String>();
            for (var f : results) {
                var res = f.get(30, TimeUnit.SECONDS).getResponse();
                statuses.add(res.getStatus());
                ids.add(JsonPath.read(res.getContentAsString(), "$.id"));
            }
            assertThat(statuses).containsOnly(201, 200).filteredOn(s -> s == 201).hasSize(1);
            assertThat(ids).hasSize(1);
            assertThat(intentCount(customer)).isEqualTo(1);
            assertThat(jdbc.sql("select count(*) from audit_events where entity_type='topup_intent' and entity_id=? and action='INTENT_CREATED'")
                .param(UUID.fromString(ids.iterator().next())).query(Integer.class).single()).isEqualTo(1);
        }
    }

    @Test void missingKeyIs400() throws Exception {
        create(null, BODY).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISSING"));
    }

    @Test void malformedKeyIs400AndIsNotEchoed() throws Exception {
        for (String key : List.of("short7c", "x".repeat(65), "has space-123", "semi;colon-123", "émoji-key-123"))
            create(key, BODY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISSING"))
                .andExpect(content().string(not(containsString(key))));
        assertThat(intentCount(customer)).isZero();
    }

    @Test void amountOutsideRangeIs422() throws Exception {
        create(UUID.randomUUID().toString(), "{\"amountPaise\":99,\"currency\":\"INR\"}").andExpect(status().isUnprocessableEntity());
        create(UUID.randomUUID().toString(), "{\"amountPaise\":1000001,\"currency\":\"INR\"}").andExpect(jsonPath("$.code").value("AMOUNT_OUT_OF_RANGE"));
        create(UUID.randomUUID().toString(), "{\"amountPaise\":-500,\"currency\":\"INR\"}").andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value("Amount must be between ₹1.00 and ₹10,000.00."));
    }

    @Test void nonInrIs400() throws Exception {
        create(UUID.randomUUID().toString(), "{\"amountPaise\":50000,\"currency\":\"USD\"}").andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test void invalidBodiesAre400ProblemsNot500() throws Exception {
        for (String body : List.of("", "{}", "{\"currency\":\"INR\"}", "{\"amountPaise\":null,\"currency\":\"INR\"}",
                                   "{\"amountPaise\":50000}", "{\"amountPaise\":\"abc\",\"currency\":\"INR\"}", "{\"amountPaise\":\"50000\",\"currency\":\"INR\"}",
                                   "{\"amountPaise\":500.5,\"currency\":\"INR\"}", "{\"amountPaise\":99999999999999999999,\"currency\":\"INR\"}", "not json"))
            create(UUID.randomUUID().toString(), body).andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(content().string(not(containsString("abc"))))
                .andExpect(content().string(not(containsString("Exception"))));
        assertThat(intentCount(customer)).isZero();
    }

    /** Deterministic version of the race: the row appears between the pre-check and the insert. */
    @Test void insertPathReplaysTheRowThatWonTheRace() {
        String key = UUID.randomUUID().toString(), hash = IdempotencyKeys.sha256("v1|50000|INR");
        UUID existing = fx.intent(customer, wallet, 50_000, "OPEN", key, hash);
        var result = topups.insertOrReplay(customer, key, 50_000, hash);
        assertThat(result.created()).isFalse();
        assertThat(result.view().id()).isEqualTo(existing);
        assertThatThrownBy(() -> topups.insertOrReplay(customer, key, 60_000, IdempotencyKeys.sha256("v1|60000|INR")))
            .isInstanceOfSatisfying(PayShieldException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
        assertThat(intentCount(customer)).isEqualTo(1);
    }

    /** Only the idempotency unique index means "someone else won"; any other violation is a real error. */
    @Test void insertPathRethrowsOtherIntegrityViolations() {
        String key = UUID.randomUUID().toString();
        fx.intent(customer, wallet, 50_000, "OPEN", key, IdempotencyKeys.sha256("v1|50000|INR"));
        assertThatThrownBy(() -> topups.insertOrReplay(customer, key, 50_000, "NOT-A-LOWERCASE-HEX-HASH"))   // ck_topup_intents_request_hash
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** A duplicate-key insert would abort the caller's PostgreSQL transaction, so the replay could never run. */
    @Test void createRefusesToRunInsideAnOuterTransaction() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> topups.create(customer, UUID.randomUUID().toString(), 50_000, "INR")))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("outer transaction");
        assertThat(intentCount(customer)).isZero();
    }

    /** A limit change must not turn a legitimate retry of an already-created intent into a 422. */
    @Test void replayIsNotRangeCheckedAgainstCurrentLimits() throws Exception {
        String key = UUID.randomUUID().toString();
        UUID existing = fx.intent(customer, wallet, 2_000_000, "OPEN", key, IdempotencyKeys.sha256("v1|2000000|INR"));
        create(key, "{\"amountPaise\":2000000,\"currency\":\"INR\"}").andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(existing.toString()));
    }

    @Test void nonOwnerGets404() throws Exception {
        String id = id(create(UUID.randomUUID().toString(), BODY).andExpect(status().isCreated()));
        UUID other = fx.customer("CUSTOMER"); fx.wallet(other, 0);
        UUID unknown = UUID.randomUUID();
        String asOther = mvc.perform(get("/api/v1/topups/" + id).with(user(TestUsers.customer(other))))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"))
            .andReturn().getResponse().getContentAsString();
        String asUnknown = mvc.perform(get("/api/v1/topups/" + unknown).with(user(TestUsers.customer(other))))
            .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertThat(asOther.replace(id, "ID")).isEqualTo(asUnknown.replace(unknown.toString(), "ID"));
    }

    private int intentCount(UUID who) {
        return jdbc.sql("select count(*) from topup_intents where customer_id = ?").param(who).query(Integer.class).single();
    }
}
