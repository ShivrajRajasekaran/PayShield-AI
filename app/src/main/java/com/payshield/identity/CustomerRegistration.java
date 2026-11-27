package com.payshield.identity;

import com.payshield.wallet.Wallet;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.util.Locale;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerRegistration {
    private final CustomerRepository customers;
    private final WalletRepository wallets;
    private final PasswordEncoder encoder;
    private final Clock clock;

    CustomerRegistration(CustomerRepository customers, WalletRepository wallets, PasswordEncoder encoder, Clock clock) {
        this.customers = customers; this.wallets = wallets; this.encoder = encoder; this.clock = clock;
    }

    @Transactional
    public UUID register(String email, String rawPassword, Role role) {
        var now = clock.instant();
        var c = customers.save(new Customer(UUID.randomUUID(), email.trim().toLowerCase(Locale.ROOT), encoder.encode(rawPassword), role, now));
        if (role == Role.CUSTOMER) wallets.save(new Wallet(UUID.randomUUID(), c.getId(), now));
        return c.getId();
    }
}
