package com.payshield.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** Seeds demo users from env vars. Profile `demo` only; refuses blank passwords. Logs no credentials. */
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
            if (customerPw.isBlank() || adminPw.isBlank()) throw new IllegalStateException("Demo passwords must be set via env (see .env.example)");
            if (customers.findByEmailIgnoreCase(CUSTOMER_EMAIL).isEmpty()) registration.register(CUSTOMER_EMAIL, customerPw, Role.CUSTOMER);
            if (customers.findByEmailIgnoreCase(ADMIN_EMAIL).isEmpty()) registration.register(ADMIN_EMAIL, adminPw, Role.ADMIN);
            log.info("Demo users present");
        };
    }
}
