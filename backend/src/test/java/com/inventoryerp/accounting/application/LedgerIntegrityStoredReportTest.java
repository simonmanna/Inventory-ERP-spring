package com.inventoryerp.accounting.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService.IntegrityCheck;
import com.inventoryerp.accounting.application.LedgerIntegrityService.IntegrityReport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Accounting Wave D (D7): the ledger integrity report as the monitor keeps it. */
class LedgerIntegrityStoredReportTest {

    @Test
    @DisplayName("a check with more rows than the stored limit keeps the first ones, says truncated and keeps its count")
    void storedReportIsTrimmed() {
        List<Map<String, Object>> many = IntStream.range(0, 250).<Map<String, Object>>mapToObj(i -> Map.of("n", i))
                .toList();
        IntegrityCheck big = new IntegrityCheck("entry_balanced", false, false, "every entry balances", null, 250, false,
                many, null);
        IntegrityCheck small = new IntegrityCheck("trial_balance", true, false, "debits equal credits", null, 0, false,
                List.of(), "note");
        Instant at = Instant.parse("2026-12-15T03:10:00Z");

        IntegrityReport stored = LedgerIntegrityMonitor.stored(new IntegrityReport(at, false, 5000, List.of(big, small)));

        assertThat(stored.checkedAt()).isEqualTo(at);
        assertThat(stored.ok()).isFalse();
        assertThat(stored.rowLimit()).isEqualTo(LedgerIntegrityMonitor.STORED_ROWS);
        IntegrityCheck kept = stored.checks().get(0);
        assertThat(kept.rows()).hasSize(LedgerIntegrityMonitor.STORED_ROWS).first().isEqualTo(Map.of("n", 0));
        assertThat(kept.truncated()).isTrue();
        assertThat(kept.failures()).isEqualTo(250);
        assertThat(stored.checks().get(1)).isSameAs(small);
    }
}
