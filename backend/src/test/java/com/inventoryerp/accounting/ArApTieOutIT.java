package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityMonitor;
import com.inventoryerp.accounting.application.LedgerIntegrityMonitor.Outcome;
import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Finance readiness audit A5 (P2-5): the customer and supplier sub-ledgers against their control accounts. One measure
 * — base currency at each document's posting rate, less unapplied payments, per partner — behind the AR / AP
 * reconciliation reports, the nightly tie-out snapshot ({@code GET /reports/accounting/tieout}), integrity check I8
 * ({@code ar_ap_tieout}) and the advisory close-checklist item.
 *
 * <p>The first two tests reproduce the two kinds of difference the audit found in the demo books; both failed before the
 * fix.
 *
 * <p>Accounting Wave D1 (2026-12-14): the unpaid part of a supplier's credit expense is a supplier debt. Its accrual
 * credits the payable control account with the supplier as partner (ADR-S051), but the sub-ledger measure counted bills
 * and receipts only, so the tie-out failed for every supplier with an unpaid expense. The two {@code D1} tests failed
 * before the fix.
 */
class ArApTieOutIT extends AccountingFixtures {

    @Autowired
    LedgerIntegrityMonitor monitor;

    // ------------------------------------------------------------------ the DEMO differences

    @Test
    @DisplayName("a foreign invoice storing rate 1 (FX-1: not stated) is measured at the rate it posted at")
    void foreignInvoiceAtItsPostingRate() {
        String ccy = demoRate(testCurrency(), 3740);
        String customer = demoPartner("A5 FX customer", false);
        String inv = demoMoney("POST", "/invoices", Map.of("partnerId", customer, "issueDate", today(), "currencyId",
                ccy, "lines", List.of(Map.of("productId", service(), "quantity", 1, "unitPrice", 600)))).get("id")
                .asString();
        ok(200, "POST", "/invoices/" + inv + "/post", null);
        Map<String, Object> doc = jdbc.sql("SELECT \"exchangeRate\", \"amountResidual\" FROM \"Document\" WHERE id = ?")
                .param(inv).query().singleRow();
        assertThat((BigDecimal) doc.get("exchangeRate")).as("no stated rate stored (FX-1)").isEqualByComparingTo("1");
        BigDecimal base = ((BigDecimal) doc.get("amountResidual")).multiply(new BigDecimal("3740"));
        assertThat(glOnControl(demoOrg, "receivable", customer)).as("posted at the rate table's 3,740")
                .isEqualByComparingTo(base);

        JsonNode row = partnerRow(run("ar.reconciliation"), customer);
        assertThat(row).as("the customer is in the AR reconciliation").isNotNull();
        assertThat(dec(row.get("values").get("subledger"))).as("open item at 3,740, not at the stored 1")
                .isEqualByComparingTo(base);
        assertThat(dec(row.get("values").get("difference"))).isEqualByComparingTo("0");
        assertThat(i8Partners(demoReport())).doesNotContain(customer);
    }

    @Test
    @DisplayName("a customer's credit-note refund is no unapplied supplier payment")
    void customerRefundIsNotAnUnappliedSupplierPayment() {
        String customer = demoPartner("A5 refund customer", false);
        String cn = ok(200, "POST", "/credit-notes", Map.of("partnerId", customer, "issueDate", today(), "lines",
                List.of(Map.of("productId", service(), "quantity", 1, "unitPrice", 50)))).get("id").asString();
        ok(200, "POST", "/credit-notes/" + cn + "/post", null);
        Res refund = call("POST", "/sales/credit-notes/" + cn + "/refund", Map.of("paymentMethod", "bank"), demoKey());
        assertThat(refund.status()).as(refund.raw().body()).isIn(200, 201);

        assertThat(partnerRow(run("ap.reconciliation"), customer)).as("the refund went to the receivable").isNull();
        JsonNode ar = partnerRow(run("ar.reconciliation"), customer);
        if (ar != null) {
            assertThat(dec(ar.get("values").get("difference"))).isEqualByComparingTo("0");
        }
        assertThat(i8Partners(demoReport())).doesNotContain(customer);
    }

    // ------------------------------------------------------------------ one measure everywhere

    @Test
    @DisplayName("I8, the tie-out snapshot, the close checklist and the monitor report each partner that differs")
    void differencesReportedPerPartner() {
        Books b = freshBooks();
        String day = today();
        String receivable = receivableCode(b);
        String revenue = accountCodeOfSection(b.org(), "revenue");
        String period = periodFor(b.org(), day);
        String one = partner(b);
        String two = partner(b);

        JsonNode clean = check(report(b), LedgerIntegrityService.AR_AP_TIEOUT);
        assertThat(clean.get("ok").asBoolean()).as(clean.toString()).isTrue();
        assertThat(clean.get("skipped").asBoolean()).isFalse();
        assertThat(monitor(b).opened()).isEmpty();

        // A receivable posted with no document behind it: the sub-ledger has nothing for the partner.
        String orphan = postJe(b, day, List.of(dr(receivable, 250).partner(one), cr(revenue, 250)));
        JsonNode i8 = check(report(b), LedgerIntegrityService.AR_AP_TIEOUT);
        assertThat(i8.get("ok").asBoolean()).isFalse();
        assertThat(i8.get("failures").asLong()).isEqualTo(1);
        JsonNode r = i8.get("rows").get(0);
        assertThat(r.get("side").asString()).isEqualTo("AR");
        assertThat(r.get("partnerId").asString()).isEqualTo(one);
        assertThat(dec(r.get("subledger"))).isEqualByComparingTo("0");
        assertThat(dec(r.get("gl"))).isEqualByComparingTo("250");
        assertThat(dec(r.get("difference"))).as("sub-ledger − GL, as the report shows it").isEqualByComparingTo("-250");

        JsonNode tie = tieOut(b);
        assertThat(tie.get("arBalanced").asBoolean()).isFalse();
        assertThat(dec(tie.get("arVariance"))).as("GL − sub-ledger, as the snapshot always stored it")
                .isEqualByComparingTo("250");
        assertThat(dec(tie.get("arDetails").get("glBalance"))).isEqualByComparingTo("250");
        assertThat(dec(tie.get("arDetails").get("subLedgerBalance"))).isEqualByComparingTo("0");
        assertThat(tie.get("arDetails").get("partners").get(0).get("partnerId").asString()).isEqualTo(one);
        assertThat(tie.get("apBalanced").asBoolean()).isTrue();

        JsonNode item = checklistItem(b, period);
        assertThat(item.get("ok").asBoolean()).isFalse();
        assertThat(item.get("blocking").asBoolean()).as("advisory").isFalse();
        assertThat(item.get("count").asLong()).isEqualTo(1);

        Outcome opened = monitor(b);
        assertThat(opened.opened()).containsExactly(LedgerIntegrityService.AR_AP_TIEOUT);

        // Moved between two customers: the totals still agree, so only a per-partner tie-out sees it.
        inTenant(b.org(), b.ownerId(), () -> posting.reverse(orphan, null, null));
        postJe(b, day, List.of(dr(receivable, 80).partner(one), cr(receivable, 80).partner(two)));
        JsonNode moved = check(report(b), LedgerIntegrityService.AR_AP_TIEOUT);
        assertThat(moved.get("failures").asLong()).isEqualTo(2);
        assertThat(i8Partners(report(b))).containsExactlyInAnyOrder(one, two);
        JsonNode movedTie = tieOut(b);
        assertThat(dec(movedTie.get("arVariance"))).isEqualByComparingTo("0");
        assertThat(movedTie.get("arBalanced").asBoolean()).as("totals agree, two partners differ").isFalse();
        assertThat(movedTie.get("arDetails").get("partnersDiffering").asInt()).isEqualTo(2);
        assertThat(checklistItem(b, period).get("count").asLong()).isEqualTo(2);

        // Put right: the finding resolves.
        postJe(b, day, List.of(dr(receivable, 80).partner(two), cr(receivable, 80).partner(one)));
        assertThat(check(report(b), LedgerIntegrityService.AR_AP_TIEOUT).get("ok").asBoolean()).isTrue();
        assertThat(tieOut(b).get("arBalanced").asBoolean()).isTrue();
        assertThat(checklistItem(b, period).get("ok").asBoolean()).isTrue();
        assertThat(monitor(b).resolved()).containsExactly(LedgerIntegrityService.AR_AP_TIEOUT);
    }

    // ------------------------------------------------------------------ B5: foreign AP relieved at its posting rate

    @Test
    @DisplayName("B5: a foreign bill storing rate 1 is written off at the rate it posted at, so AP ties after the rate"
            + " moves")
    void foreignBillWriteOffAtItsPostingRate() {
        String ccy = demoRate(testCurrency(), 3740);
        String supplier = demoPartner("B5 FX supplier", true);
        String bill = foreignBill(supplier, ccy, 500);
        demoRate(ccy, 3900, today());

        demoMoney("POST", "/vendor-bills/" + bill + "/write-off", Map.of("reason", "B5 waived", "amount", 100));
        assertApAtPostingRate(supplier, bill, "400");
    }

    @Test
    @DisplayName("B5: a supplier claim settled against a foreign bill storing rate 1 relieves AP at the bill's rate")
    void foreignBillClaimAtItsPostingRate() {
        String ccy = demoRate(testCurrency(), 3740);
        String supplier = demoPartner("B5 FX claim supplier", true);
        String bill = foreignBill(supplier, ccy, 500);
        demoRate(ccy, 3900, today());

        String claim = ok(201, "POST", "/procurement/claims", Map.of("partnerId", supplier, "type", "price", "amount",
                50, "description", "B5 over-priced", "vendorBillId", bill)).get("id").asString();
        ok(200, "POST", "/procurement/claims/" + claim + "/submit", null);
        ok(200, "POST", "/procurement/claims/" + claim + "/accept", Map.of("response", "agreed"));
        demoMoney("POST", "/procurement/claims/" + claim + "/settle", Map.of("classification", "price_variance"));
        assertApAtPostingRate(supplier, bill, "450");
    }

    private String foreignBill(String supplier, String ccy, int amount) {
        String bill = ok(200, "POST", "/vendor-bills", Map.of("partnerId", supplier, "issueDate", today(), "currencyId",
                ccy, "lines", List.of(Map.of("productId", service(), "quantity", 1, "unitPrice", amount)))).get("id")
                .asString();
        ok(200, "POST", "/vendor-bills/" + bill + "/post", Map.of("override3WM", true, "overrideApproval", true));
        assertThat(jdbc.sql("SELECT \"exchangeRate\" FROM \"Document\" WHERE id = ?").param(bill)
                .query(BigDecimal.class).single()).as("no stated rate stored (FX-1)").isEqualByComparingTo("1");
        return bill;
    }

    /** The bill's open balance is {@code residual} and the payable carries it at 3,740, not at today's 3,900. */
    private void assertApAtPostingRate(String supplier, String bill, String residual) {
        assertThat(jdbc.sql("SELECT \"amountResidual\" FROM \"Document\" WHERE id = ?").param(bill)
                .query(BigDecimal.class).single()).isEqualByComparingTo(residual);
        BigDecimal base = new BigDecimal(residual).multiply(new BigDecimal("3740"));
        assertThat(glOnControl(demoOrg, "payable", supplier)).as("AP relieved at 3,740, not at today's 3,900")
                .isEqualByComparingTo(base.negate());
        JsonNode row = partnerRow(run("ap.reconciliation"), supplier);
        assertThat(row).as("the supplier is in the AP reconciliation").isNotNull();
        assertThat(dec(row.get("values").get("difference"))).isEqualByComparingTo("0");
        assertThat(i8Partners(demoReport())).doesNotContain(supplier);
    }

    // ------------------------------------------------------------------ D1: supplier expenses are supplier debts

    @Test
    @DisplayName("D1: a supplier's unpaid credit expense is a supplier debt in the tie-out, the reconciliation, the"
            + " aging, the supplier balance and the statement; a part-payment and a void follow")
    void supplierExpenseIsASupplierDebt() {
        ExpenseBooks x = expenseBooks();
        Books b = x.b();
        JsonNode clean = check(report(b), LedgerIntegrityService.AR_AP_TIEOUT);
        assertThat(clean.get("ok").asBoolean()).as(clean.toString()).isTrue();

        JsonNode exp = creditExpense(x, Map.of("amount", 1000));
        String id = exp.get("id").asString();
        String code = exp.get("expenseCode").asString();
        assertSupplierDebt(x, "1000", code);
        assertThat(partnerRow(runAs(b, "ap.reconciliation", LocalDate.now().minusDays(2)), x.supplier()))
                .as("accrued today: no debt two days ago, in the ledger or the sub-ledger").isNull();

        Res part = moneyAs(b, "POST", "/expenses/" + id + "/pay", Map.of("paymentMethod", "BANK_TRANSFER", "accountId",
                x.bankId(), "amount", 300));
        assertThat(part.status()).as(part.raw().body()).isEqualTo(200);
        assertSupplierDebt(x, "700", code);

        Res voided = moneyAs(b, "POST", "/expenses/" + id + "/void", Map.of("voidReason", "D1 duplicate"));
        assertThat(voided.status()).as(voided.raw().body()).isIn(200, 201);
        assertSupplierDebt(x, "0", code);
    }

    @Test
    @DisplayName("D1: a foreign-currency expense is a supplier debt at its own rate, also after the rate moves and a"
            + " part-payment at the new rate")
    void foreignSupplierExpenseAtItsOwnRate() {
        ExpenseBooks x = expenseBooks();
        Books b = x.b();
        String ccy = testCurrency();
        Res rate = rate(b, ccy, baseCurrency(b.org()), LocalDate.now().minusDays(10).toString(), "3740");
        assertThat(rate.status()).as(rate.raw().body()).isLessThan(300);

        JsonNode exp = creditExpense(x, Map.of("amount", 374_000, "currencyCode", ccy, "exchangeRate", 3740,
                "foreignAmount", 100));
        String id = exp.get("id").asString();
        String code = exp.get("expenseCode").asString();
        assertSupplierDebt(x, "374000", code);

        // 40 of the 100 paid from the functional bank at 3,900: the payable is relieved at the expense's 3,740
        Res part = moneyAs(b, "POST", "/expenses/" + id + "/pay", Map.of("paymentMethod", "BANK_TRANSFER", "accountId",
                x.bankId(), "foreignAmount", 40, "exchangeRate", 3900));
        assertThat(part.status()).as(part.raw().body()).isEqualTo(200);
        assertSupplierDebt(x, "224400", code);
    }

    /** Fresh books with a funded bank account, an expense category and a supplier. */
    private record ExpenseBooks(Books b, String bankId, String category, String supplier) {}

    private ExpenseBooks expenseBooks() {
        Books b = freshBooks();
        String bank = accountCodeOfCategory(b.org(), "bank");
        postJe(b, today(), List.of(dr(bank, 10_000_000), cr(accountCodeOfCategory(b.org(), "equity"), 10_000_000)));
        String sfx = UUID.randomUUID().toString().substring(0, 6);
        String category = okAs(b, 201, "POST", "/expense-categories", Map.of("name", "D1 " + sfx, "ledgerAccountId",
                account(b.org(), accountCodeOfSection(b.org(), "operating_expense")))).get("id").asString();
        String supplier = okAs(b, 201, "POST", "/partners", Map.of("code", "D1-" + sfx, "name", "D1 expense supplier",
                "isSupplier", true)).get("id").asString();
        return new ExpenseBooks(b, account(b.org(), bank), category, supplier);
    }

    /** An approved CREDIT expense for the supplier, dated today; {@code money} adds the amount and any currency. */
    private JsonNode creditExpense(ExpenseBooks x, Map<String, Object> money) {
        Map<String, Object> body = new java.util.LinkedHashMap<>(money);
        body.put("title", "D1 expense " + UUID.randomUUID().toString().substring(0, 4));
        body.put("expenseDate", today());
        body.put("paymentType", "CREDIT");
        body.put("categoryId", x.category());
        body.put("supplierId", x.supplier());
        Res r = moneyAs(x.b(), "POST", "/expenses", body);
        assertThat(r.status()).as(r.raw().body()).isIn(200, 201);
        return r.body();
    }

    /**
     * The supplier is owed {@code expected} (base currency) on the payable control account, and every reader of the
     * supplier sub-ledger says the same: integrity check I8, the AP reconciliation, the tie-out snapshot, the AP aging
     * (live and from its snapshot), the supplier balance and list figures, and the supplier statement.
     */
    private void assertSupplierDebt(ExpenseBooks x, String expected, String expenseCode) {
        Books b = x.b();
        String supplier = x.supplier();
        boolean owed = new BigDecimal(expected).signum() != 0;
        assertThat(glOnControl(b.org(), "payable", supplier)).as("the payable control account")
                .isEqualByComparingTo(new BigDecimal(expected).negate());

        JsonNode i8 = check(report(b), LedgerIntegrityService.AR_AP_TIEOUT);
        assertThat(i8.get("ok").asBoolean()).as("integrity check I8: " + i8).isTrue();

        JsonNode row = partnerRow(runAs(b, "ap.reconciliation", null), supplier);
        if (owed) {
            assertThat(row).as("the supplier is in the AP reconciliation").isNotNull();
            assertThat(dec(row.get("values").get("subledger"))).isEqualByComparingTo(expected);
            assertThat(dec(row.get("values").get("gl"))).isEqualByComparingTo(expected);
            assertThat(dec(row.get("values").get("difference"))).isEqualByComparingTo("0");
        } else {
            assertThat(row).as("nothing owed, nothing in the ledger: no row").isNull();
        }

        // the aging computed live (no snapshot to fall back on), then from the snapshot the tie-out rebuild writes
        inTenant(b.org(), b.ownerId(), () -> jdbc.sql("DELETE FROM \"ReportApAgingSnapshot\" WHERE \"organizationId\""
                + " = ?").param(b.org()).update());
        assertThat(agingTotal(b, supplier, "live")).as("AP aging, live").isEqualByComparingTo(expected);
        JsonNode tie = tieOut(b);
        assertThat(tie.get("apBalanced").asBoolean()).as("tie-out snapshot: " + tie).isTrue();
        assertThat(dec(tie.get("apDetails").get("subLedgerBalance"))).isEqualByComparingTo(expected);
        assertThat(dec(tie.get("apDetails").get("glBalance"))).isEqualByComparingTo(expected);
        // (a rebuild with nothing owed writes no row, so the aging stays live)
        assertThat(agingTotal(b, supplier, owed ? "snapshot" : "live")).as("AP aging, snapshot")
                .isEqualByComparingTo(expected);

        JsonNode balance = okAs(b, 200, "GET", "/procurement/suppliers/balances?ids=" + supplier, null).get(0);
        assertThat(dec(balance.get("payable"))).as("supplier balance").isEqualByComparingTo(expected);
        assertThat(dec(okAs(b, 200, "GET", "/procurement/suppliers/stats", null).get("payable")))
                .as("suppliers list: the payable book").isEqualByComparingTo(expected);

        JsonNode st = okAs(b, 200, "GET", "/reports/ap/suppliers/" + supplier + "/statement", null);
        assertThat(dec(st.get("closingBalance"))).as("statement closing balance").isEqualByComparingTo(expected);
        assertThat(dec(st.get("aging").get("totalOpen"))).as("statement open items").isEqualByComparingTo(expected);
        if (owed) {
            assertThat(st.get("aging").get("documents").size()).isEqualTo(1);
            JsonNode doc = st.get("aging").get("documents").get(0);
            assertThat(doc.get("documentNumber").asString()).isEqualTo(expenseCode);
            assertThat(dec(doc.get("residual"))).isEqualByComparingTo(expected);
            assertThat(st.get("lines").get(0).get("reference").asString())
                    .as("the accrual line carries the expense code").isEqualTo(expenseCode);
        } else {
            assertThat(st.get("aging").get("documents").size()).isZero();
        }
    }

    /** The supplier's total in the AP aging of {@code b}'s books (0 when absent), which must come from {@code source}. */
    private BigDecimal agingTotal(Books b, String supplier, String source) {
        JsonNode aging = okAs(b, 200, "GET", "/reports/ap/aging", null);
        assertThat(aging.get("source").asString()).isEqualTo(source);
        for (JsonNode p : aging.get("partners")) {
            if (supplier.equals(p.get("partnerId").asString())) {
                return dec(p.get("total"));
            }
        }
        return BigDecimal.ZERO;
    }

    /** Run a report in {@code b}'s books as of a date, or as of the organisation's today when {@code asOf} is null. */
    private JsonNode runAs(Books b, String reportId, LocalDate asOf) {
        return okAs(b, 200, "POST", "/reports/run/" + reportId, asOf == null ? Map.of() : Map.of("asOf",
                asOf.toString()));
    }

    // ------------------------------------------------------------------ helpers

    private String demoRate(String ccy, int rate) {
        return demoRate(ccy, rate, LocalDate.now().minusDays(1).toString());
    }

    private String demoRate(String ccy, int rate, String asOf) {
        ok(201, "POST", "/currencies/rates", Map.of("fromCode", ccy, "toCode", baseCurrency(demoOrg), "asOf", asOf,
                "rate", rate));
        return ccy;
    }

    private String service() {
        return demoProduct("A5 service " + UUID.randomUUID().toString().substring(0, 4), false, 100, 0);
    }

    private JsonNode run(String reportId) {
        Res r = call("POST", "/reports/run/" + reportId, Map.of("asOf", today()), adminToken);
        assertThat(r.status()).as(reportId + " " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    private static JsonNode partnerRow(JsonNode report, String partnerId) {
        for (JsonNode row : report.get("rows")) {
            if (partnerId.equals(row.get("id").asString())) {
                return row;
            }
        }
        return null;
    }

    private BigDecimal glOnControl(String org, String category, String partnerId) {
        return jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                        + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" JOIN \"Account\" a ON a.id = l.\"accountId\""
                        + " JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE l.\"organizationId\" = ? AND"
                        + " e.status::text IN ('posted', 'reversed') AND c.key = ? AND l.\"partnerId\" = ?")
                .params(org, category, partnerId).query(BigDecimal.class).single();
    }

    private JsonNode demoReport() {
        return ok(200, "GET", "/reports/accounting/integrity/live", null);
    }

    private JsonNode report(Books b) {
        return okAs(b, 200, "GET", "/reports/accounting/integrity/live", null);
    }

    private static JsonNode check(JsonNode report, String key) {
        for (JsonNode c : report.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key + " in " + report);
    }

    private static List<String> i8Partners(JsonNode report) {
        List<String> out = new ArrayList<>();
        check(report, LedgerIntegrityService.AR_AP_TIEOUT).get("rows").forEach(r -> {
            if (r.hasNonNull("partnerId")) {
                out.add(r.get("partnerId").asString());
            }
        });
        return out;
    }

    private JsonNode tieOut(Books b) {
        okAs(b, 201, "POST", "/reports/accounting/rebuild-snapshots", null);
        return okAs(b, 200, "GET", "/reports/accounting/tieout", null);
    }

    private JsonNode checklistItem(Books b, String period) {
        JsonNode checklist = okAs(b, 200, "GET", "/fiscal-periods/" + period + "/close-checklist", null);
        for (JsonNode c : checklist.get("checks")) {
            if ("ar_ap_tieout".equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no ar_ap_tieout item in " + checklist);
    }

    private Outcome monitor(Books b) {
        return TenantContext.run(TenantStore.organization(b.org()), monitor::check);
    }

    private String receivableCode(Books b) {
        return jdbc.sql("SELECT a.code FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                + " a.\"organizationId\" = ? AND c.key = 'receivable' AND a.\"isPostable\" AND a.\"isActive\""
                + " AND a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(b.org()).query(String.class).single();
    }

    private String partner(Books b) {
        return okAs(b, 201, "POST", "/partners", Map.of("code", "A5-" + UUID.randomUUID().toString().substring(0, 6),
                "name", "Tie-out partner", "isCustomer", true)).get("id").asString();
    }

    private static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }
}
