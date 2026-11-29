package com.payshield.identity;

import com.payshield.wallet.Wallet;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CustomerRegistration {
    private final CustomerRepository customers;
    private final WalletRepository wallets;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final TransactionTemplate tx;

    CustomerRegistration(CustomerRepository customers, WalletRepository wallets, PasswordEncoder encoder, Clock clock,
                         PlatformTransactionManager transactions) {
        this.customers = customers; this.wallets = wallets; this.encoder = encoder; this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    /**
     * Hashes FIRST, then writes the customer (and wallet) in one short transaction. bcrypt is deliberately slow; inside the
     * transaction it would hold a pooled connection for its whole run, and concurrent sign-ups starved the pool (50-user
     * load test, PERFORMANCE_REPORT.md).
     */
    public UUID register(String email, String rawPassword, Role role) {
        return registerHashed(email, encoder.encode(rawPassword), role);
    }

    /** For a caller that already holds a DelegatingPasswordEncoder-format hash ({@code {id}...}), e.g. {@link GuestAccess}. */
    UUID registerHashed(String email, String encodedPassword, Role role) {
        return tx.execute(status -> {
            var now = clock.instant();
            var c = customers.save(new Customer(UUID.randomUUID(), Emails.normalise(email), encodedPassword, role, now));
            if (role == Role.CUSTOMER) wallets.save(new Wallet(UUID.randomUUID(), c.getId(), now));
            return c.getId();
        });
    }
}
