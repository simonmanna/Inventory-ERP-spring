package com.inventoryerp.accounting.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/** SF-15: invoice PDF dates and amounts. */
class InvoicePdfFormatTest {

    @Test
    void dueDateStoredAtLocalMidnightPrintsItsOwnDay() {
        // 30 days from 2026-12-01 in Kampala: stored as 2026-12-31T00:00+03:00 = 2026-12-30T21:00Z
        Instant due = LocalDate.parse("2026-12-31").atStartOfDay(ZoneId.of("Africa/Kampala")).toInstant();
        assertThat(ReportExportService.docDay(due, ZoneId.of("Africa/Kampala"))).isEqualTo("2026-12-31");
        assertThat(ReportExportService.docDay(Instant.parse("2026-12-01T00:00:00Z"), ZoneId.of("Africa/Kampala")))
                .isEqualTo("2026-12-01");
    }

    @Test
    void amountsInTheCurrencyDecimals() {
        assertThat(ReportExportService.money(new BigDecimal("425980.000000"), 0, false)).isEqualTo("425,980");
        assertThat(ReportExportService.money(new BigDecimal("38000"), 0, true)).isEqualTo("38,000");
        assertThat(ReportExportService.money(new BigDecimal("2575.5"), 0, true)).isEqualTo("2,575.5");
        assertThat(ReportExportService.money(new BigDecimal("12.3"), 2, false)).isEqualTo("12.30");
    }
}
