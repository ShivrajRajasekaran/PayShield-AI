package com.payshield.common.money;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Objects;

/** INR as long paise. java.text.DecimalFormat cannot do Indian grouping (it honours only one grouping size). */
public final class Money {
    private Money() {}

    /**
     * Exact rupees to paise. Negatives are allowed; range/sign checks are the caller's job.
     *
     * @throws IllegalArgumentException if the amount has more than 2 decimal places or does not fit in a long
     */
    public static long toPaise(BigDecimal rupees) {
        Objects.requireNonNull(rupees, "rupees");
        if (rupees.stripTrailingZeros().scale() > 2) throw new IllegalArgumentException("Amount has more than 2 decimal places");
        try {
            // scaleByPowerOfTen only adjusts the scale; movePointRight would materialise 1E+20000000 as a huge BigInteger.
            return rupees.scaleByPowerOfTen(2).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Amount out of range", e);
        }
    }

    public static BigDecimal toRupees(long paise) { return BigDecimal.valueOf(paise, 2); }

    public static String formatInr(long paise) {
        if (paise == Long.MIN_VALUE) throw new IllegalArgumentException("out of range");
        long abs = Math.abs(paise);
        return (paise < 0 ? "-" : "") + "₹" + groupIndian(Long.toString(abs / 100)) + "." + String.format(Locale.ROOT, "%02d", abs % 100);
    }

    static String groupIndian(String digits) {
        if (digits.length() <= 3) return digits;
        String head = digits.substring(0, digits.length() - 3), last3 = digits.substring(digits.length() - 3);
        var out = new StringBuilder();
        int first = head.length() % 2;
        if (first > 0) out.append(head, 0, first);
        for (int i = first; i < head.length(); i += 2) {
            if (!out.isEmpty()) out.append(',');
            out.append(head, i, i + 2);
        }
        return out.append(',').append(last3).toString();
    }
}
