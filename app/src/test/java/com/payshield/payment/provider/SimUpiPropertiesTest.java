package com.payshield.payment.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class SimUpiPropertiesTest {
    static final URI URL = URI.create("http://localhost:8090");
    static final String KEY = "k".repeat(32);

    @Test void defaultsTimeoutsAndKeepsValues() {
        var p = new SimUpiProperties(URL, KEY, null, null);
        assertThat(p.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(p.readTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(new SimUpiProperties(URI.create("https://sim.example"), KEY, Duration.ofMillis(200), Duration.ofSeconds(2)).readTimeout())
            .isEqualTo(Duration.ofSeconds(2));
    }

    @ParameterizedTest @NullSource @ValueSource(strings = {"", "   ", "short-secret-value", "kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"})
    void rejectsMissingOrShortKeyWithoutEchoingIt(String key) {
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(URL, key, null, null))
            .withMessageContaining("payshield.provider.simupi.api-key").withMessageContaining("SIM_API_KEY")
            .satisfies(e -> { if (key != null && !key.isBlank()) assertThat(e.getMessage()).doesNotContain(key); });
    }

    @ParameterizedTest @ValueSource(strings = {"ftp://localhost:8090", "file:///etc/passwd", "localhost:8090", "/sim", "http://user:pw@localhost:8090"})
    void rejectsNonHttpBaseUrl(String url) {
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(URI.create(url), KEY, null, null))
            .withMessageContaining("payshield.provider.simupi.base-url");
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(null, KEY, null, null));
    }

    @Test void rejectsNonPositiveTimeouts() {
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(URL, KEY, Duration.ZERO, null)).withMessageContaining("connect-timeout");
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(URL, KEY, null, Duration.ofSeconds(-1))).withMessageContaining("read-timeout");
    }

    @Test void toStringRedactsKey() {
        assertThat(new SimUpiProperties(URL, KEY, null, null).toString()).doesNotContain(KEY).contains("<redacted>").contains(URL.toString());
    }

    /** A copied-but-unedited .env must fail the startup check rather than run with a published placeholder key. */
    @Test void envExamplePlaceholderKeyIsRejected() throws Exception {
        String placeholder = Files.readAllLines(Path.of("../.env.example")).stream().filter(l -> l.startsWith("SIM_API_KEY="))
            .map(l -> l.substring("SIM_API_KEY=".length())).findFirst().orElseThrow();
        assertThatIllegalArgumentException().isThrownBy(() -> new SimUpiProperties(URL, placeholder, null, null));
    }

    /** Boot's startup failure report prints the value of the offending property when the BindException names one. */
    @Test void bindFailureNeitherNamesNorEchoesTheKey() {
        var source = new MapConfigurationPropertySource(Map.of(
            "payshield.provider.simupi.base-url", "http://localhost:8090",
            "payshield.provider.simupi.api-key", "short-secret-value"));
        assertThatThrownBy(() -> new Binder(source).bind("payshield.provider.simupi", SimUpiProperties.class))
            .isInstanceOfSatisfying(BindException.class, e -> {
                assertThat(e.getProperty()).isNull();
                for (Throwable t = e; t != null; t = t.getCause()) assertThat(String.valueOf(t.getMessage())).doesNotContain("short-secret-value");
            })
            .rootCause().hasMessageContaining("SIM_API_KEY");
    }
}
