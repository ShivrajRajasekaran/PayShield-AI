package com.payshield.wallet;

import com.payshield.common.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class WalletViews {
    private WalletViews() {}
    public record Balance(UUID walletId, long balancePaise, BigDecimal balance, String balanceFormatted) {
        static Balance of(Wallet w) { return new Balance(w.getId(), w.getBalancePaise(), Money.toRupees(w.getBalancePaise()), Money.formatInr(w.getBalancePaise())); }
    }
    public record Entry(UUID id, UUID attemptId, EntryType type, long amountPaise, String amountFormatted, long balanceAfterPaise, Instant createdAt) {
        static Entry of(WalletEntry e) { return new Entry(e.getId(), e.getAttemptId(), e.getEntryType(), e.getAmountPaise(), Money.formatInr(e.getAmountPaise()), e.getBalanceAfterPaise(), e.getCreatedAt()); }
    }
    public record EntryPage(List<Entry> items, int page, int size, boolean hasNext) {}
}
