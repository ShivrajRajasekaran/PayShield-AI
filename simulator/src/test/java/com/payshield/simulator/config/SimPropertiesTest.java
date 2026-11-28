package com.payshield.simulator.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payshield.simulator.SimulatorApplication;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SimPropertiesTest {
    static final String KEY = "k".repeat(32), SECRET = "s".repeat(32);

    static SimProperties props(String apiKey, String secret) {
        return new SimProperties(apiKey, null, URI.create("http://localhost:8080/hook"), secret, 1, 1.0, Duration.ofSeconds(1), Duration.ofSeconds(3), null, null, null, null);
    }

    @ParameterizedTest @NullSource @ValueSource(strings = {"", "short-api-key-31-characters-xxx"})
    void refusesAMissingOrShortApiKeyWithoutEchoingIt(String apiKey) {
        assertThatIllegalStateException().isThrownBy(() -> props(apiKey, SECRET))
            .withMessageContaining("SIM_API_KEY").satisfies(e -> {
                if (apiKey != null && !apiKey.isEmpty()) assertThat(e.getMessage()).doesNotContain(apiKey);
            });
    }

    @ParameterizedTest @NullSource @ValueSource(strings = {"", "short-webhook-secret-31-chars-x"})
    void refusesAMissingOrShortWebhookSecretWithoutEchoingIt(String secret) {
        assertThatIllegalStateException().isThrownBy(() -> props(KEY, secret))
            .withMessageContaining("PAYSHIELD_WEBHOOK_SECRET").satisfies(e -> {
                if (secret != null && !secret.isEmpty()) assertThat(e.getMessage()).doesNotContain(secret);
            });
    }

    @Test void acceptsThirtyTwoCharacterSecretsAndNeverPrintsThem() {
        assertThat(props(KEY, SECRET).toString()).doesNotContain(KEY).doesNotContain(SECRET);
    }

    @Test void scalesDelays() {
        var p = new SimProperties(KEY, null, URI.create("http://localhost/h"), SECRET, 1, 0.05, null, null, null, null, null, null);
        assertThat(p.scaled(Duration.ofSeconds(2))).isEqualTo(Duration.ofMillis(100));
        assertThat(p.callbackDelayMin()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test void faultTimingsDefaultToTheD4Values() {
        var p = props(KEY, SECRET);
        assertThat(p.timeoutSleep()).as("must exceed the app's 3 s read timeout; never scaled").isEqualTo(Duration.ofSeconds(5));
        assertThat(p.longPending()).isEqualTo(Duration.ofSeconds(90));
        assertThat(p.recoveryDelay()).isEqualTo(Duration.ofSeconds(20));
        assertThat(p.chaosHorizon()).isEqualTo(Duration.ofDays(7));
    }

    @Test void refusesNonPositiveFaultTimings() {
        assertThatIllegalStateException().isThrownBy(() -> new SimProperties(KEY, null, URI.create("http://localhost/h"), SECRET, 1, 1, null, null,
            Duration.ZERO, null, null, null)).withMessageContaining("sim.timeout-sleep");
        assertThatIllegalStateException().isThrownBy(() -> new SimProperties(KEY, null, URI.create("http://localhost/h"), SECRET, 1, 1, null, null,
            null, null, null, Duration.ofSeconds(-1))).withMessageContaining("sim.chaos-horizon");
    }

    @ParameterizedTest @ValueSource(doubles = {0, -1, Double.NaN, Double.POSITIVE_INFINITY})
    void refusesAnExplicitNonPositiveOrNonFiniteDelayScale(double scale) {
        assertThatIllegalStateException()
            .isThrownBy(() -> new SimProperties(KEY, null, URI.create("http://localhost/h"), SECRET, 1, scale, null, null, null, null, null, null))
            .withMessageContaining("sim.delay-scale");
    }

    @Test void absentDelayScaleDefaultsToOneButAnExplicitZeroFailsStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Cfg.class)
            .withPropertyValues("sim.api-key=" + KEY, "sim.webhook-secret=" + SECRET, "sim.webhook-url=http://localhost/h");
        runner.run(ctx -> assertThat(ctx.getBean(SimProperties.class).delayScale()).isEqualTo(1.0));
        runner.withPropertyValues("sim.delay-scale=0").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Configuration(proxyBeanMethods = false) @EnableConfigurationProperties(SimProperties.class) static class Cfg {}

    @Test void contextRefusesToStartWithAShortKeyAndTheFailureNeverContainsIt() {
        String shortKey = "only-twenty-chars-xx";
        new ApplicationContextRunner().withUserConfiguration(Cfg.class)
            .withPropertyValues("sim.api-key=" + shortKey, "sim.webhook-secret=" + SECRET, "sim.webhook-url=http://localhost/h")
            .run(ctx -> {
                assertThat(ctx).hasFailed();
                var trace = new StringWriter();
                ctx.getStartupFailure().printStackTrace(new PrintWriter(trace));
                assertThat(trace.toString()).contains("SIM_API_KEY").doesNotContain(shortKey);
            });
    }

    /** Boot's failure analyzer prints "Property/Value" for bind errors: make sure neither secret reaches the startup log. */
    @Test @ExtendWith(OutputCaptureExtension.class)
    void startupFailureReportNamesTheVariableButNoSecret(CapturedOutput output) {
        String shortSecret = "whsec_only_twenty_xx";
        assertThatThrownBy(() -> new SpringApplicationBuilder(SimulatorApplication.class).web(WebApplicationType.NONE)
            .run("--sim.api-key=" + KEY, "--sim.webhook-secret=" + shortSecret)).isInstanceOf(RuntimeException.class);
        assertThat(output.getAll()).contains("PAYSHIELD_WEBHOOK_SECRET").doesNotContain(shortSecret).doesNotContain(KEY);
    }
}
