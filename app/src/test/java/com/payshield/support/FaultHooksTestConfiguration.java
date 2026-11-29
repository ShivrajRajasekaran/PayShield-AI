package com.payshield.support;

import com.payshield.wallet.CreditFaultHook;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * D4 magic amount ₹x.12 = WALLET_DB_FAIL, an app-side fault: the FIRST credit of each such attempt throws (as a database
 * failure inside the credit transaction would), every later one succeeds. Keyed per attempt, so tests are independent.
 * Importing this gives a class its own Spring context (and PostgreSQL container): only the ITs that need the fault do.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FaultHooksTestConfiguration {
    public static final long WALLET_DB_FAIL_PAISE = 50_012;

    @Bean CreditFaultHook walletDbFailOnce() {
        Set<java.util.UUID> failed = ConcurrentHashMap.newKeySet();
        return attempt -> {
            if (attempt.getAmountPaise() % 100 == 12 && failed.add(attempt.getId()))
                throw new IllegalArgumentException("simulated wallet DB failure");
        };
    }
}
