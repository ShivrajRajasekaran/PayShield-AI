package com.payshield.payment.state;

/** Rank defines monotonic order. SUCCEEDED and FAILED are terminal peers. */
public enum ProviderStatus {
    NOT_STARTED(0), INITIATED(1), UNKNOWN(2), PENDING(3), SUCCEEDED(4), FAILED(4);

    final int rank;

    ProviderStatus(int rank) { this.rank = rank; }

    public boolean isTerminal() { return this == SUCCEEDED || this == FAILED; }

    public boolean isUnresolved() { return !isTerminal(); }
}
