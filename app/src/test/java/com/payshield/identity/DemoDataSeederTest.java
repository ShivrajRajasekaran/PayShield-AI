package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.DefaultApplicationArguments;

/** Validation runs before any repository call, so no database is needed. */
class DemoDataSeederTest {
    private static final String GOOD = "a-good-demo-password";

    static Stream<Arguments> badPasswords() {
        return Stream.of("", "   ", "replace-me", "elevenchars", "x".repeat(73), "é".repeat(37))   // é = 2 bytes -> 74 bytes
            .flatMap(bad -> Stream.of(
                Arguments.of("PAYSHIELD_DEMO_CUSTOMER_PASSWORD", bad, GOOD),
                Arguments.of("PAYSHIELD_DEMO_ADMIN_PASSWORD", GOOD, bad)));
    }

    @ParameterizedTest(name = "{0} rejected: \"{1}\"/\"{2}\"")
    @MethodSource("badPasswords")
    void refusesUnusablePasswordsWithoutEchoingThem(String env, String customerPw, String adminPw) {
        var runner = new DemoDataSeeder().seedDemoUsers(null, null, customerPw, adminPw);
        var bad = env.contains("CUSTOMER") ? customerPw : adminPw;
        var thrown = assertThatIllegalStateException().isThrownBy(() -> runner.run(new DefaultApplicationArguments()))
            .withMessageContaining(env);
        if (!bad.isBlank()) thrown.withMessageNotContaining(bad);
    }
}
