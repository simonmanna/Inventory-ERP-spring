package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Accounting readiness Wave C (C6, P2-8): report latency on a large ledger. Seeds {@code -Dgl.volume.entries}
 * (default 100 000) balanced two-line entries spread over the last twelve months, then times the trial balance,
 * profit and loss, balance sheet, a paged account ledger (first and last page) and the live integrity check. Run with
 * {@code ./gradlew perfTest --tests '*GlVolumePerfIT'}; the p95 budget ({@code -Dgl.volume.p95.ms}, default 3000) is
 * asserted only with {@code -Dgl.volume.assert=true}, because a Testcontainers database is not a production box.
 */
@Tag("perf")
class GlVolumePerfIT extends AccountingFixtures {

    private static final int RUNS = 5;

    @Test
    void reportsOnALargeLedger() {
        int entries = Integer.getInteger("gl.volume.entries", 100_000);
        long budget = Long.getLong("gl.volume.p95.ms", 3_000);
        Books b = freshBooks();
        String cash = account(b.org(), "1100");
        String revenue = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        String journal = jdbc.sql("SELECT id FROM \"Journal\" WHERE \"organizationId\" = ? ORDER BY code LIMIT 1")
                .param(b.org()).query(String.class).single();

        long seedStart = System.nanoTime();
        int batch = 20_000;
        for (int done = 0; done < entries; done += batch) {
            int n = Math.min(batch, entries - done);
            String prefix = "VOL" + done + "-";
            jdbc.sql("INSERT INTO \"JournalEntry\" (id, \"organizationId\", \"journalId\", \"entryNumber\","
                    + " \"postingDate\", description, status, \"updatedAt\") SELECT ? || g, ?, ?, ? || g,"
                    + " now() - (g % 365) * interval '1 day', 'volume', 'draft', now() FROM generate_series(1, ?) g")
                    .params(prefix, b.org(), journal, prefix, n).update();
            jdbc.sql("INSERT INTO \"JournalLine\" (id, \"organizationId\", \"journalEntryId\", \"accountId\","
                    + " \"lineNumber\", debit, credit, \"baseDebit\", \"baseCredit\") SELECT ? || g || '-' || side, ?,"
                    + " ? || g, CASE side WHEN 1 THEN ? ELSE ? END, side, CASE side WHEN 1 THEN 10 + g % 90 ELSE 0 END,"
                    + " CASE side WHEN 2 THEN 10 + g % 90 ELSE 0 END, CASE side WHEN 1 THEN 10 + g % 90 ELSE 0 END,"
                    + " CASE side WHEN 2 THEN 10 + g % 90 ELSE 0 END FROM generate_series(1, ?) g,"
                    + " generate_series(1, 2) side")
                    .params(prefix, b.org(), prefix, cash, revenue, n).update();
            jdbc.sql("UPDATE \"JournalEntry\" SET status = 'posted', \"postedAt\" = now() WHERE \"organizationId\" = ?"
                    + " AND \"entryNumber\" LIKE ? AND status::text = 'draft'").params(b.org(), prefix + "%").update();
        }
        jdbc.sql("ANALYZE \"JournalEntry\"").update();
        jdbc.sql("ANALYZE \"JournalLine\"").update();
        System.out.printf("GL volume: seeded %d entries (%d lines) in %d ms%n", entries, entries * 2,
                (System.nanoTime() - seedStart) / 1_000_000);

        String from = LocalDate.now().minusYears(1).toString();
        String to = today();
        int lastPage = (int) Math.ceil(entries / 1000.0);
        Map<String, String> routes = new LinkedHashMap<>();
        routes.put("trial balance", "/reports/accounting/trial-balance?from=" + from + "&to=" + to);
        routes.put("profit and loss", "/reports/accounting/profit-and-loss?from=" + from + "&to=" + to);
        routes.put("balance sheet", "/reports/accounting/balance-sheet?asOf=" + to);
        routes.put("account ledger, first page", "/reports/accounting/account-ledger/" + cash + "?from=" + from
                + "&to=" + to + "&page=1&pageSize=1000");
        routes.put("account ledger, last page", "/reports/accounting/account-ledger/" + cash + "?from=" + from
                + "&to=" + to + "&page=" + lastPage + "&pageSize=1000");
        routes.put("integrity (live)", "/reports/accounting/integrity");

        List<String> over = new ArrayList<>();
        for (Map.Entry<String, String> r : routes.entrySet()) {
            okAs(b, 200, "GET", r.getValue(), null); // warm-up
            long[] ms = new long[RUNS];
            for (int i = 0; i < RUNS; i++) {
                long t = System.nanoTime();
                okAs(b, 200, "GET", r.getValue(), null);
                ms[i] = (System.nanoTime() - t) / 1_000_000;
            }
            java.util.Arrays.sort(ms);
            long p95 = ms[(int) Math.ceil(0.95 * RUNS) - 1];
            System.out.printf("GL volume: %-28s p50 %5d ms  p95 %5d ms%n", r.getKey(), ms[RUNS / 2], p95);
            if (p95 > budget) {
                over.add(r.getKey() + " " + p95 + " ms");
            }
        }
        // An unpaged ledger past the cap is refused, not loaded.
        if (entries > com.inventoryerp.accounting.application.FinancialReportsService.ACCOUNT_LEDGER_UNPAGED_MAX) {
            assertThat(as(b, "GET", "/reports/accounting/account-ledger/" + cash, null).status()).isEqualTo(400);
        }
        if (Boolean.getBoolean("gl.volume.assert")) {
            assertThat(over).as("p95 over " + budget + " ms").isEmpty();
        }
    }
}
