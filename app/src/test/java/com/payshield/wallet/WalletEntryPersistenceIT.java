package com.payshield.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.Fixtures;
import com.payshield.support.IntegrationTestBase;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class WalletEntryPersistenceIT extends IntegrationTestBase {
    @Autowired WalletEntryRepository entries; @Autowired JdbcClient jdbc;

    /** Ledger rows are insert-only: save() must persist (same instance, no pre-SELECT), never merge a copy. */
    @Test void newEntryIsPersistedNotMerged() {
        var g = new Fixtures(jdbc).succeededUncredited(50_000);
        var entry = WalletEntry.credit(g.walletId(), g.attemptId(), 50_000, 50_000, Instant.now());

        assertThat(entries.save(entry)).isSameAs(entry);
        assertThat(entries.findById(entry.getId())).get().extracting(WalletEntry::getAmountPaise).isEqualTo(50_000L);
    }
}
