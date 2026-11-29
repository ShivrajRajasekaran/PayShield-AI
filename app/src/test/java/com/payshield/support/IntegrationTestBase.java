package com.payshield.support;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * All shared-context ITs extend this. One WireMock "provider" per JVM + one inherited @DynamicPropertySource means every
 * subclass shares ONE cached Spring context (and one PostgreSQL container). ITs that need their own profile/properties
 * (e.g. DemoDataSeederIT) use {@link IntegrationTest} directly and pay for a second context.
 * The app's {@code Clock} is the shared {@link MutableClock}: frozen per test (reset before each), moved with {@code clock.advance}.
 */
@IntegrationTest
public abstract class IntegrationTestBase {
    protected static final WireMockServer PROVIDER = new WireMockServer(wireMockConfig().dynamicPort());
    static { PROVIDER.start(); }

    @Autowired protected MutableClock clock;

    @DynamicPropertySource
    static void providerProps(DynamicPropertyRegistry r) {
        r.add("payshield.provider.simupi.base-url", PROVIDER::baseUrl);
    }

    @BeforeEach
    void resetProvider() { PROVIDER.resetAll(); clock.reset(); }
}
