package com.payshield.simulator.scenario;

/**
 * D4 magic amounts: the paise part (.01–.11) selects the scenario, in declaration order. Whole rupees and every other paise
 * value are HEALTHY. ₹x.12 (WALLET_DB_FAIL) is an app-side hook, so it is HEALTHY here.
 */
public enum Scenario {
    HEALTHY, CALLBACK_LOST, CALLBACK_DUPLICATE, CALLBACK_OUT_OF_ORDER, PENDING_LONG, TIMEOUT_AFTER_ACCEPT,
    TIMEOUT_BEFORE_ACCEPT, FINAL_FAILURE, SUCCESS_THEN_REVERSAL, REFUND_AFTER_SUCCESS, AMOUNT_MISMATCH, BAD_SIGNATURE;

    public static Scenario fromAmount(long amountPaise) {
        int paise = (int) (amountPaise % 100);
        return paise >= 1 && paise < values().length ? values()[paise] : HEALTHY;
    }
}
