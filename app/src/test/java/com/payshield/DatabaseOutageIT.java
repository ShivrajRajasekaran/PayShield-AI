package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.identity.Role;
import com.payshield.support.Fixtures;
import com.payshield.support.MutableClock;
import com.payshield.support.TestClockConfiguration;
import com.payshield.support.TestWebhooks;
import com.payshield.support.TestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Brief §9 #15 "database connection interruption" (and #7, the merchant side failing): the database freezes (container
 * paused) while a verified success webhook arrives. The app must answer a quick, retryable 503 (never a 500, never a
 * hang), credit nothing it could not record, and apply the provider's retry exactly once when the database is back.
 * Own context and own PostgreSQL container: pausing the shared one would break every other IT.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({DatabaseOutageIT.OwnDatabase.class, TestClockConfiguration.class})
@TestPropertySource(properties = {
    "spring.datasource.hikari.connection-timeout=2000", "spring.datasource.hikari.validation-timeout=1000",
    "spring.datasource.hikari.data-source-properties.loginTimeout=2", "spring.datasource.hikari.data-source-properties.socketTimeout=3"})
class DatabaseOutageIT {
    static final String SECRET = "whsec_test_primary_00000000000000000";

    @TestConfiguration(proxyBeanMethods = false)
    static class OwnDatabase {
        @Bean @ServiceConnection PostgreSQLContainer outagePostgres() { return new PostgreSQLContainer(TestcontainersConfiguration.POSTGRES); }
    }

    @Autowired MockMvc mvc; @Autowired JdbcClient jdbc; @Autowired MutableClock clock; @Autowired PostgreSQLContainer postgres;

    @Test void aVerifiedWebhookDuringADatabaseOutageIs503ThenItsRetryCreditsExactlyOnce() throws Exception {
        var fx = new Fixtures(jdbc);
        var c = fx.customer("CUSTOMER"); var w = fx.wallet(c, 0); var i = fx.intent(c, w, 50_000, "PAYING");
        var attempt = fx.attempt(i, w, 50_000, "PENDING", "NOT_CREDITED");
        String ref = jdbc.sql("select provider_reference from payment_attempts where id = ?").param(attempt).query(String.class).single();
        String body = """
            {"eventId":"evt_outage_%s","type":"payment.succeeded","occurredAt":"%s","data":{"providerReference":"%s","merchantReference":"%s","amountPaise":50000,"currency":"INR","status":"SUCCEEDED","recovery":"NONE"}}"""
            .formatted(UUID.randomUUID().toString().replace("-", "").substring(0, 16), clock.instant(), ref, attempt);
        var customer = new CustomerPrincipal(c, null, Role.CUSTOMER);

        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            deliver(body).andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
            mvc.perform(get("/api/v1/wallet").with(user(customer))).andExpect(status().isServiceUnavailable());
            assertThat((System.nanoTime() - started) / 1_000_000_000).as("seconds: fails fast, never hangs").isLessThan(20);
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        deliver(body).andExpect(status().isOk());                 // the provider's retry
        deliver(body).andExpect(status().isOk());                 // and a duplicate of it
        assertThat(fx.entries(attempt, "CREDIT")).isEqualTo(1);
        assertThat(fx.balance(w)).isEqualTo(50_000);
        mvc.perform(get("/api/v1/wallet").with(user(customer))).andExpect(status().isOk()).andExpect(jsonPath("$.balancePaise").value(50_000));
    }

    ResultActions deliver(String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return mvc.perform(post("/api/v1/webhooks/simupi").contentType(MediaType.APPLICATION_JSON).content(bytes)
            .header("PayShield-Signature", TestWebhooks.sign(SECRET, clock.instant().getEpochSecond(), bytes)));
    }
}
