package com.payshield.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Seeds demo users from env vars. Profile `demo` only; refuses unusable passwords. Logs no credentials. */
@Configuration(proxyBeanMethods = false)
@Profile("demo")
class DemoDataSeeder {
    static final String CUSTOMER_EMAIL = "customer@payshield.test";
    static final String ADMIN_EMAIL = "admin@payshield.test";
    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    @Bean
    ApplicationRunner seedDemoUsers(CustomerRegistration registration, CustomerRepository customers,
                                    @Value("${PAYSHIELD_DEMO_CUSTOMER_PASSWORD:}") String customerPw,
                                    @Value("${PAYSHIELD_DEMO_ADMIN_PASSWORD:}") String adminPw) {
        return args -> {
            requireUsable("PAYSHIELD_DEMO_CUSTOMER_PASSWORD", customerPw);
            requireUsable("PAYSHIELD_DEMO_ADMIN_PASSWORD", adminPw);
            if (customers.findByEmailIgnoreCase(CUSTOMER_EMAIL).isEmpty()) registration.register(CUSTOMER_EMAIL, customerPw, Role.CUSTOMER);
            if (customers.findByEmailIgnoreCase(ADMIN_EMAIL).isEmpty()) registration.register(ADMIN_EMAIL, adminPw, Role.ADMIN);
            log.info("Demo users present");
        };
    }

    /** Messages name the variable, never the value. BCryptPasswordEncoder rejects > 72 bytes; fail early with a clear message. */
    private static void requireUsable(String env, String password) {
        var problem = password.isBlank() ? "is not set"
            : password.equals("replace-me") ? "still holds the .env.example placeholder"
            : password.length() < 12 ? "must be at least 12 characters"
            : password.getBytes(UTF_8).length > 72 ? "must be at most 72 bytes (bcrypt limit)"
            : null;
        if (problem != null) throw new IllegalStateException(env + " " + problem + " (see .env.example)");
    }
}
