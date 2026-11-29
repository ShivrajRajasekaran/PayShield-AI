package com.payshield.risk;

/** D3 graduated consent: what the customer may do for a given assessment. */
public enum Gate {
    PAY("PROCEED"), PAY_WITH_CAUTION("PROCEED_WITH_CAUTION"), ACKNOWLEDGE_TO_CONTINUE("RECHECK_BEFORE_PAYING"), BLOCKED("PAYMENT_UNAVAILABLE");

    public final String recommendation;
    Gate(String recommendation) { this.recommendation = recommendation; }

    public static Gate of(RiskLevel level, boolean hardOutage) {
        if (hardOutage) return BLOCKED;
        return switch (level) { case LOW -> PAY; case MEDIUM -> PAY_WITH_CAUTION; case HIGH, UNKNOWN -> ACKNOWLEDGE_TO_CONTINUE; };
    }
}
