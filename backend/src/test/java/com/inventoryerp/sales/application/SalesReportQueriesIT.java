package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What keeps the reports quick when there are years of sales, where a small database shows no difference: a query leaves
 * out what it has no use for, and one that runs too long is stopped.
 */
class SalesReportQueriesIT extends ApiTestSupport {

    private static final Filter YEAR = Filter.of(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31));

    @Autowired
    SalesDb db;

    @Autowired
    SalesReportFacts facts;

    /**
     * One column with another type in one part of a UNION ALL, an integer 0 among amounts, is enough for Postgres to work
     * out every column of every row and to join every table (the reports took ten times as long).
     */
    @Test
    void aQueryReadsOnlyWhatItUses() {
        assertThat(plan(() -> new Sql("SELECT count(*) FROM " + SalesBillingReports.PAYMENTS + " y", demoOrg, demoOrg,
                demoOrg, demoOrg))).as("payments").contains("Payment").doesNotContain("PaymentAllocation")
                .doesNotContain("SalesOrder");
        assertThat(plan(() -> new Sql("SELECT count(*) FROM " + SalesBills.view(null) + " b", SalesBills.params()))).as(
                "bills").contains("Document").doesNotContain("SalesOrder").doesNotContain("CreditNoteRefund");
        assertThat(plan(() -> facts.plain(YEAR, "SELECT sum(f.revenue) AS revenue"))).as("net sales").contains(
                "DocumentLine").doesNotContain("InventoryLedger").doesNotContain("SalesOrder").doesNotContain("MenuItem");
        assertThat(plan(() -> facts.base(YEAR, "SELECT sum(f.revenue - f.cost) AS profit"))).as("gross profit").contains(
                "InventoryLedger");
    }

    /**
     * The purchases of one customer are looked up. Read by two parts of a query, all the sales of the company would be
     * written out first, for every person a message goes to (ADR-S109).
     */
    @Test
    void thePurchasesOfOneCustomerAreLookedUp() {
        assertThat(plan(() -> SalesPurchaseHistory.daysOf(List.of("somebody"), LocalDate.of(2026, 1, 1), SalesPurchaseHistory.NEVER)))
                .contains("Document").contains("Invoice").contains("somebody").doesNotContain("CTE");
    }

    /** Inside a transaction that writes, the limit holds for the long statement only. */
    @Test
    void oneLongStatementHasTheLimitAndTheNextHasNot() {
        String usual = limit();
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm)
                .executeWithoutResult(t -> {
                    assertThat(db.rowsInTime("SELECT current_setting('statement_timeout') AS time", List.of()).getFirst().get(
                            "time")).isEqualTo("1min").isNotEqualTo(usual);
                    assertThat(limit()).isEqualTo(usual);
                }));
    }

    /**
     * Two filters on values that are worked out must not make Postgres expect a single row: it would then compare every row
     * it finds with every row of the next table.
     */
    @Test
    void filtersOnWorkedOutValuesAreNotTakenForASingleRow() {
        String plan = plan(() -> {
            Sql s = new Sql("SELECT 1 FROM (SELECT n::text AS a, n::text AS b FROM generate_series(1, 1000000) n) d WHERE true");
            SalesReportKit.apply(s, YEAR.with(SalesReportKit.BRANCH, List.of("1", "2")).with(SalesReportKit.SALESPERSON,
                    List.of("1")), new SalesReportKit.Scope(null).by(SalesReportKit.BRANCH, "COALESCE(d.a, d.b)").by(
                            SalesReportKit.SALESPERSON, "COALESCE(d.b, d.a)"), false);
            return s.search("so", List.of("concat_ws(' ', d.a, d.b)"));
        });
        Matcher rows = Pattern.compile("rows=(\\d+)").matcher(plan);
        assertThat(rows.find()).isTrue();
        assertThat(Long.parseLong(rows.group(1))).as(plan).isGreaterThan(100_000);
    }

    /** With and without cost, the fact holds the same lines. */
    @Test
    void theFactIsTheSameWithoutCost() {
        String sums = "SELECT f.type, count(*) AS n, sum(f.revenue) AS revenue, sum(f.\"baseQty\") AS qty, sum(f.tax) AS tax,"
                + " sum(f.discount) AS discount, min(f.\"itemName\") AS item";
        inOrganization(() -> {
            Filter ever = Filter.of(LocalDate.of(2020, 1, 1), LocalDate.of(2030, 12, 31));
            Sql plain = facts.plain(ever, sums).add(" GROUP BY 1 ORDER BY 1");
            Sql costed = facts.base(ever, sums).add(" GROUP BY 1 ORDER BY 1");
            assertThat(db.rows(plain.toString(), plain.params)).isEqualTo(db.rows(costed.toString(), costed.params));
        });
    }

    @Test
    void aReportThatRunsTooLongIsStopped() {
        String usual = limit();
        inOrganization(() -> {
            db.forReports();
            assertThat(limit()).isEqualTo("1min").isNotEqualTo(usual);
        });
        assertThatExceptionOfType(ApiException.class).isThrownBy(() -> inOrganization(() -> {
            jdbc.sql("SELECT set_config('statement_timeout', '50ms', true)").query().singleRow();
            db.rows("SELECT pg_sleep(5)::text AS slept", List.of());
        })).withMessageContaining("Choose a shorter period").satisfies(e -> assertThat(e.status()).isEqualTo(
                HttpStatus.BAD_REQUEST));
        // the limit ends with the report: the next user of the connection has the usual one
        assertThat(limit()).isEqualTo(usual);
    }

    /** Figures inside a transaction that writes, as a commission statement, have the time of any other statement. */
    @Test
    void aWriteKeepsTheUsualLimit() {
        String usual = limit();
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm)
                .executeWithoutResult(t -> {
                    db.forReports();
                    assertThat(limit()).isEqualTo(usual);
                }));
    }

    private String limit() {
        return jdbc.sql("SHOW statement_timeout").query(String.class).single();
    }

    private void inOrganization(Runnable body) {
        TransactionTemplate tx = new TransactionTemplate(txm);
        tx.setReadOnly(true);
        TenantContext.run(TenantContext.TenantStore.organization(demoOrg), () -> tx.executeWithoutResult(t -> body.run()));
    }

    private String plan(Supplier<Sql> query) {
        StringBuilder out = new StringBuilder();
        inOrganization(() -> {
            Sql s = query.get();
            jdbc.sql("EXPLAIN (VERBOSE) " + s).params(s.params.stream().map(SalesDb::param).toList()).query(String.class).list()
                    .forEach(l -> out.append(l).append('\n'));
        });
        return out.toString();
    }
}
