package com.payshield.common.money;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class MoneyTest {
    @ParameterizedTest
    @CsvSource({
        "0, ₹0.00", "5, ₹0.05", "50000, ₹500.00", "100000, '₹1,000.00'",
        "12000000, '₹1,20,000.00'", "123456789, '₹12,34,567.89'", "100000000000, '₹1,00,00,00,000.00'", "-50000, -₹500.00"
    })
    void formatsWithIndianGrouping(long paise, String expected) {
        assertThat(Money.formatInr(paise)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"500, 50000", "500.1, 50010", "500.01, 50001", "500.10, 50010", "0.01, 1"})
    void convertsRupeesToPaiseExactly(String rupees, long paise) {
        assertThat(Money.toPaise(new BigDecimal(rupees))).isEqualTo(paise);
    }

    @Test
    void rejectsSubPaise() {
        assertThatIllegalArgumentException().isThrownBy(() -> Money.toPaise(new BigDecimal("500.001")));
    }

    @Test
    void convertsPaiseToRupeesWithScale2() {
        assertThat(Money.toRupees(50001)).isEqualByComparingTo("500.01").hasScaleOf(2);
    }

    @Test
    void formatterRendersInstantInIstAndDashForNull() {
        var fmt = new MoneyFormatter();
        assertThat(fmt.dateTime(Instant.parse("2026-01-15T10:00:00Z"))).isEqualTo("15 Jan 2026, 15:30 IST");
        assertThat(fmt.dateTime(null)).isEqualTo("—");
        assertThat(fmt.inr(12000000)).isEqualTo("₹1,20,000.00");
    }
}
