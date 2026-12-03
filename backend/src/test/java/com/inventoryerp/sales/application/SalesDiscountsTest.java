package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/** SF-29: a derived discount percent is rounded to the stored scale (NUMERIC(9, 4)) before it prices the line. */
class SalesDiscountsTest {

    @Test
    void combinedPercentFitsTheColumn() {
        BigDecimal p = SalesDiscounts.combine(new BigDecimal("7.5"), new BigDecimal("2.25"));
        assertThat(p).isEqualByComparingTo("9.5813");
        assertThat(p.scale()).isEqualTo(4);
        assertThat(SalesDiscounts.lineAmountToPercent(new BigDecimal("1000"), new BigDecimal("3"), new BigDecimal("10000"))
                .scale()).isEqualTo(4);
    }
}
