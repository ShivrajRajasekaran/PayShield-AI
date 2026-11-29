package com.payshield.identity;

import com.payshield.common.web.FixedWindowRateLimiter;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Creates throwaway demo customers. The address is random under the reserved {@code .invalid} TLD (RFC 2606: it can never
 * receive mail or belong to anyone) and the password is random and immediately forgotten, so the account lives exactly as
 * long as the browser session that started it. Nothing the visitor types is stored.
 */
@Service
public class GuestAccess {
    static final String DOMAIN = "guest.payshield.invalid";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder GUEST_HASHER = new BCryptPasswordEncoder(4, RANDOM);
    private final CustomerRegistration registration; private final GuestAccessProperties props;
    private final FixedWindowRateLimiter perClient, total;

    GuestAccess(CustomerRegistration registration, GuestAccessProperties props, Clock clock) {
        this.registration = registration; this.props = props;
        this.perClient = new FixedWindowRateLimiter(props.perClientPerHour(), Duration.ofHours(1), clock);
        this.total = new FixedWindowRateLimiter(props.totalPerHour(), Duration.ofHours(1), clock);
    }

    public boolean enabled() { return props.enabled(); }

    /** @return the new guest's principal, or empty when this client (or everyone together) is over the hourly budget */
    public Optional<CustomerPrincipal> start(String clientAddress) {
        if (perClient.tryAcquire(clientAddress).isPresent() || total.tryAcquire("all").isPresent()) return Optional.empty();
        byte[] id = new byte[8], secret = new byte[32];
        RANDOM.nextBytes(id); RANDOM.nextBytes(secret);
        String email = "guest-" + HexFormat.of().formatHex(id) + "@" + DOMAIN;
        // The secret is 256 random bits that nobody ever sees: a work factor cannot make it any harder to guess, so the
        // cheapest bcrypt cost is used (64x less CPU than the human-password default on a 0.1 CPU instance).
        String hash = "{bcrypt}" + GUEST_HASHER.encode(Base64.getEncoder().encodeToString(secret));
        var customerId = registration.registerHashed(email, hash, Role.CUSTOMER);
        return Optional.of(new CustomerPrincipal(customerId, null, Role.CUSTOMER));
    }
}
