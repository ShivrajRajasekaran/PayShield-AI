package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.payshield.wallet.Wallet;
import com.payshield.wallet.WalletRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Found by the 50-user load test: hashing inside the transaction held a pooled DB connection for the whole bcrypt run
 * (about a second of CPU on a 0.1 CPU instance), so concurrent sign-ups exhausted the pool. The hash must happen first.
 */
class CustomerRegistrationTest {
    /** Real transaction bookkeeping (so "a transaction is active" is observable), no database. */
    static final class RecordingTxManager extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx, TransactionDefinition definition) {}
        @Override protected void doCommit(DefaultTransactionStatus status) {}
        @Override protected void doRollback(DefaultTransactionStatus status) {}
    }

    @Test void thePasswordIsHashedBeforeTheTransactionTakesAConnectionAndTheRowsAreWrittenInsideIt() {
        List<String> seen = new ArrayList<>();
        PasswordEncoder encoder = new PasswordEncoder() {
            @Override public String encode(CharSequence raw) { seen.add("encode tx=" + TransactionSynchronizationManager.isActualTransactionActive()); return "{noop}h"; }
            @Override public boolean matches(CharSequence raw, String encoded) { return false; }
        };
        var customers = mock(CustomerRepository.class); var wallets = mock(WalletRepository.class);
        when(customers.save(any(Customer.class))).thenAnswer(i -> { seen.add("customer tx=" + TransactionSynchronizationManager.isActualTransactionActive()); return i.getArgument(0); });
        when(wallets.save(any(Wallet.class))).thenAnswer(i -> { seen.add("wallet tx=" + TransactionSynchronizationManager.isActualTransactionActive()); return i.getArgument(0); });

        new CustomerRegistration(customers, wallets, encoder, Clock.systemUTC(), new RecordingTxManager())
            .register("A@payshield.test", "a-long-password", Role.CUSTOMER);

        assertThat(seen).containsExactly("encode tx=false", "customer tx=true", "wallet tx=true");
    }
}
