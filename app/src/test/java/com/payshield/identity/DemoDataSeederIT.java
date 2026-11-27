package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.payshield.support.IntegrationTest;
import com.payshield.wallet.WalletRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/** Own context (extra profile + properties) and therefore its own Postgres container. */
@IntegrationTest
@ActiveProfiles({"test", "demo"})
@TestPropertySource(properties = {
    "PAYSHIELD_DEMO_CUSTOMER_PASSWORD=demo-customer-pw-for-tests",
    "PAYSHIELD_DEMO_ADMIN_PASSWORD=demo-admin-pw-for-tests"})
class DemoDataSeederIT {
    @Autowired CustomerRepository customers;
    @Autowired WalletRepository wallets;
    @Autowired PasswordEncoder encoder;
    @Autowired @Qualifier("seedDemoUsers") ApplicationRunner seeder;

    @Test void seedsHashedDemoUsersWithCustomerWalletIdempotently() throws Exception {
        seeder.run(new DefaultApplicationArguments());   // startup already ran it once

        assertThat(customers.count()).isEqualTo(2);
        var customer = customers.findByEmailIgnoreCase(DemoDataSeeder.CUSTOMER_EMAIL).orElseThrow();
        var admin = customers.findByEmailIgnoreCase(DemoDataSeeder.ADMIN_EMAIL).orElseThrow();
        assertThat(customer.getRole()).isEqualTo(Role.CUSTOMER);
        assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
        assertThat(wallets.findByCustomerId(customer.getId())).isPresent();
        assertThat(wallets.findByCustomerId(admin.getId())).isEmpty();
        assertThat(customer.getPasswordHash()).startsWith("{bcrypt}").doesNotContain("demo-customer-pw-for-tests");
        assertThat(encoder.matches("demo-customer-pw-for-tests", customer.getPasswordHash())).isTrue();
        assertThat(encoder.matches("demo-admin-pw-for-tests", admin.getPasswordHash())).isTrue();
    }

    @Test void refusesBlankPasswords() {
        var runner = new DemoDataSeeder().seedDemoUsers(null, customers, "demo-customer-pw-for-tests", " ");
        assertThatIllegalStateException().isThrownBy(() -> runner.run(new DefaultApplicationArguments()));
    }
}
