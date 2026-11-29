package com.payshield.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerTest {
    record Body(@NotBlank String name) {}

    @RestController
    static class Probe {
        @PostMapping("/probe") String echo(@Valid @RequestBody Body body) { return body.name(); }
        @GetMapping("/probe/header") String header(@RequestHeader("X-Required") String value) { return value; }
        @GetMapping("/probe/slow") void slow() { throw new PayShieldException(ErrorCode.RECHECK_TOO_SOON, "Try again shortly.", Duration.ofMillis(1500)); }
        @GetMapping("/probe/unwritable") Body unwritable() { throw new HttpMessageNotWritableException("cannot write"); }
        @GetMapping("/probe/boom") void boom() { throw new IllegalStateException("org.secret.Thing failed for user@example.com"); }
        @GetMapping("/probe/db-down") void dbDown() {
            throw new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 30000ms"));
        }
        /** A pooled connection that died while idle (e.g. Neon scaled to zero): SQLState class 08, wrapped by JPA. */
        @GetMapping("/probe/io-down") void ioDown() {
            throw new org.springframework.orm.jpa.JpaSystemException(new RuntimeException(
                new java.sql.SQLException("An I/O error occurred while sending to the backend.", "08006")));
        }
        /** The I/O error masked by the failed rollback on the (already evicted) connection: what DatabaseOutageIT observed. */
        @GetMapping("/probe/rollback-down") void rollbackDown() {
            throw new org.springframework.orm.jpa.JpaSystemException(new RuntimeException("Unable to rollback against JDBC Connection",
                new java.sql.SQLException("Connection is closed")));
        }
        @GetMapping("/probe/tx-down") void txDown() {
            throw new org.springframework.transaction.CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new RuntimeException(new java.net.ConnectException("Connection refused to db.internal:5432")));
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Probe()).setControllerAdvice(new ApiExceptionHandler()).build();

    @Test void malformedJsonIs400Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.APPLICATION_JSON).content("{\"name\":")), 400, "VALIDATION_FAILED")
            .andExpect(jsonPath("$.title").value("Validation failed"));
    }
    @Test void beanValidationFailureIs400Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \"}")), 400, "VALIDATION_FAILED");
    }
    @Test void unsupportedContentTypeIs415Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.TEXT_PLAIN).content("x")), 415, "UNSUPPORTED_MEDIA_TYPE")
            .andExpect(jsonPath("$.title").value("Unsupported media type"));
    }
    @Test void missingRequiredHeaderIs400Problem() throws Exception {
        expectProblem(mvc.perform(get("/probe/header")), 400, "VALIDATION_FAILED");
    }
    @Test void domainExceptionKeepsCodeDetailAndRetryAfterRoundedUp() throws Exception {
        expectProblem(mvc.perform(get("/probe/slow")), 429, "RECHECK_TOO_SOON")
            .andExpect(jsonPath("$.detail").value("Try again shortly.")).andExpect(jsonPath("$.title").value("Recheck too soon"))
            .andExpect(header().string("Retry-After", "2"));
    }
    @Test void unexpectedExceptionIs500ProblemWithoutItsMessage() throws Exception {
        expectProblem(mvc.perform(get("/probe/boom")), 500, "INTERNAL")
            .andExpect(content().string(not(containsString("secret"))))
            .andExpect(content().string(not(containsString("@example.com"))));
    }

    /** A database that is briefly unreachable (Neon cold start, dropped connection) is a retryable 503, not a 500 bug. */
    @Test void databaseUnavailableIs503WithRetryAfterAndIsAWarningNotAnError(CapturedOutput output) throws Exception {
        for (String path : new String[] {"/probe/db-down", "/probe/tx-down", "/probe/io-down", "/probe/rollback-down"})
            expectProblem(mvc.perform(get(path)), 503, "SERVICE_UNAVAILABLE")
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(content().string(not(containsString("Hikari"))))
                .andExpect(content().string(not(containsString("5432"))));
        assertThat(output.getOut()).contains("WARN").contains("database unavailable").doesNotContain("ERROR").doesNotContain("db.internal");
    }

    @Test void frameworkServerErrorIs500ProblemAndIsLogged(CapturedOutput output) throws Exception {
        expectProblem(mvc.perform(get("/probe/unwritable")), 500, "INTERNAL").andExpect(jsonPath("$.title").value("Internal error"));
        assertThat(output.getOut()).containsPattern("ERROR.*type=org.springframework.http.converter.HttpMessageNotWritableException");
    }
    @Test void frameworkClientErrorsAreNotLoggedAsErrors(CapturedOutput output) throws Exception {
        mvc.perform(get("/probe/header"));
        assertThat(output.getOut()).doesNotContain("ERROR");
    }
    @Test void everyCodeHasAHumanTitle() {
        assertThat(Problems.of(ErrorCode.CSRF_INVALID, "x").getTitle()).isEqualTo("CSRF token invalid");
        assertThat(Problems.of(ErrorCode.IDEMPOTENCY_KEY_REUSED, "x").getTitle()).isEqualTo("Idempotency key reused");
        for (var code : ErrorCode.values())
            assertThat(Problems.of(code, "x").getTitle()).as(code.name()).matches("[A-Z][^_]*");   // sentence case, not a code name
    }

    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
              .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
              .andExpect(jsonPath("$.type").value("urn:payshield:problem:" + code))
              .andExpect(jsonPath("$.code").value(code))
              .andExpect(content().string(not(containsString("Exception"))))
              .andExpect(content().string(not(containsString("org."))));
    }
}
