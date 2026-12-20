package com.inventoryerp.accounting;

import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.cr;
import static com.inventoryerp.accounting.support.AccountingFixtures.JeLine.dr;
import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Accounting readiness Wave D, step D2: the sub-ledger tie-outs I21–I28 of the ledger integrity checks. Each check
 * ties on a company's own books, is skipped while its feature is unused, and reports a drift made on purpose with the
 * account and the difference. Every drift is put back, so the registers of each company tie again when the class ends
 * ({@code LedgerInvariantsCheck} ties them once more then).
 */
class AcctD2IT extends AccountingFixtures {

    private static final String CASH = "1100";

    @Test
    @DisplayName("I21 customer deposits: advance and refundable deposits in a foreign currency tie to their accounts"
            + " through receipt, part refund and classification; a deposit used without a posting is reported")
    void customerDeposits() {
        Books b = freshBooks();
        String base = baseCurrency(b.org());
        String ccy = testCurrency();
        rate(b, ccy, base, today(), "3700");
        String bank = okAs(b, 201, "POST", "/accounts/cash-flow", Map.of("code", "12" + sfx(), "name", "D2 bank " + ccy,
                "accountType", "bank", "currencyId", ccy)).get("id").asString();
        String customer = okAs(b, 201, "POST", "/partners", Map.of("code", "D2-" + sfx(), "name", "D2 deposit customer",
                "isCustomer", true)).get("id").asString();

        String advance = receive(b, customer, bank, ccy, "advance", 100);
        String refundable = receive(b, customer, bank, ccy, "refundable", 60);
        JsonNode tied = check(report(b), LedgerIntegrityService.CUSTOMER_DEPOSITS);
        assertThat(tied.get("skipped").asBoolean()).isFalse();
        assertThat(tied.get("ok").asBoolean()).as(tied.toString()).isTrue();

        Res refund = moneyAs(b, "POST", "/customer-deposits/" + refundable + "/refund", Map.of("amount", 20,
                "paymentMethod", "bank", "accountId", bank, "reason", "D2 part refund"));
        assertThat(refund.status()).as(refund.raw().body()).isEqualTo(200);
        Res classified = moneyAs(b, "POST", "/customer-deposits/" + advance + "/classify", Map.of("kind", "refundable",
                "reason", "D2: the contract makes it refundable"));
        assertThat(classified.status()).as(classified.raw().body()).isIn(200, 201);
        JsonNode moved = check(report(b), LedgerIntegrityService.CUSTOMER_DEPOSITS);
        assertThat(moved.get("ok").asBoolean()).as(moved.toString()).isTrue();

        // 5 of the refundable deposit marked refunded with no posting behind it: 5 × 3700 less in the register.
        jdbc.sql("UPDATE \"CustomerDeposit\" SET \"refundedAmount\" = \"refundedAmount\" + 5 WHERE id = ?")
                .param(refundable).update();
        JsonNode drift = check(report(b), LedgerIntegrityService.CUSTOMER_DEPOSITS);
        assertThat(drift.get("ok").asBoolean()).isFalse();
        assertThat(drift.get("rows")).hasSize(1);
        assertThat(drift.get("rows").get(0).get("accountId").asString())
                .isEqualTo(mapped(b.org(), "customer_refundable_deposit"));
        assertThat(dec(drift.get("rows").get(0), "difference")).isEqualByComparingTo("-18500");
        jdbc.sql("UPDATE \"CustomerDeposit\" SET \"refundedAmount\" = \"refundedAmount\" - 5 WHERE id = ?")
                .param(refundable).update();
        assertTied(b, LedgerIntegrityService.CUSTOMER_DEPOSITS);
    }

    @Test
    @DisplayName("I23 employee reimbursements: an employee-paid expense and its part reimbursement tie to the payable;"
            + " a payment recorded without a posting is reported")
    void employeeReimbursements() {
        Books b = freshBooks();
        String bank = accountCodeOfCategory(b.org(), "bank");
        postJe(b, today(), List.of(dr(bank, 1_000_000), cr("3100", 1_000_000)));
        String category = okAs(b, 201, "POST", "/expense-categories", Map.of("name", "D2 " + sfx(), "ledgerAccountId",
                account(b.org(), accountCodeOfSection(b.org(), "operating_expense")))).get("id").asString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "D2 taxi " + sfx());
        body.put("amount", 1000);
        body.put("expenseDate", today());
        body.put("paymentType", "CREDIT");
        body.put("categoryId", category);
        body.put("paidBy", "EMPLOYEE");
        Res created = moneyAs(b, "POST", "/expenses", body);
        assertThat(created.status()).as(created.raw().body()).isIn(200, 201);
        String id = created.body().get("id").asString();
        JsonNode tied = check(report(b), LedgerIntegrityService.EMPLOYEE_REIMBURSEMENTS);
        assertThat(tied.get("skipped").asBoolean()).as(tied.toString()).isFalse();
        assertThat(tied.get("ok").asBoolean()).as(tied.toString()).isTrue();

        Res part = moneyAs(b, "POST", "/expenses/" + id + "/pay", Map.of("paymentMethod", "BANK_TRANSFER", "accountId",
                account(b.org(), bank), "amount", 300));
        assertThat(part.status()).as(part.raw().body()).isEqualTo(200);
        JsonNode paid = check(report(b), LedgerIntegrityService.EMPLOYEE_REIMBURSEMENTS);
        assertThat(paid.get("ok").asBoolean()).as(paid.toString()).isTrue();

        jdbc.sql("UPDATE \"Expense\" SET \"amountPaid\" = \"amountPaid\" + 50 WHERE id = ?").param(id).update();
        JsonNode drift = check(report(b), LedgerIntegrityService.EMPLOYEE_REIMBURSEMENTS);
        assertThat(drift.get("ok").asBoolean()).isFalse();
        assertThat(dec(drift.get("rows").get(0), "subledger")).isEqualByComparingTo("650");
        assertThat(dec(drift.get("rows").get(0), "gl")).isEqualByComparingTo("700");
        assertThat(dec(drift.get("rows").get(0), "difference")).isEqualByComparingTo("-50");
        jdbc.sql("UPDATE \"Expense\" SET \"amountPaid\" = \"amountPaid\" - 50 WHERE id = ?").param(id).update();
        assertTied(b, LedgerIntegrityService.EMPLOYEE_REIMBURSEMENTS);
    }

    @Test
    @DisplayName("I22 / I24 / I25 / I26: goods received not invoiced, expense advances, net pay payable and landed"
            + " cost tie to their registers; each drift is reported; unused features are skipped")
    void registersAgainstTheLedger() {
        Books b = freshBooks();
        JsonNode clean = report(b);
        assertThat(failing(clean)).as(clean.toString()).isEmpty();
        assertThat(clean.get("checks")).hasSize(LedgerIntegrityService.CHECKS.size());
        for (String unused : List.of(LedgerIntegrityService.EXPENSE_ADVANCES, LedgerIntegrityService.PAYROLL_NET_PAY,
                LedgerIntegrityService.LANDED_COST, LedgerIntegrityService.PETTY_CASH,
                LedgerIntegrityService.INTERCOMPANY)) {
            assertThat(check(clean, unused).get("skipped").asBoolean()).as(unused).isTrue();
        }

        // I22: a posted receipt without a purchase order, 10 received at 50, 4 billed: 300 still accrued.
        String grni = mappedCode(b.org(), "grni_accrued");
        String receipt = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"GoodsReceiptNote\" (id, \"organizationId\", \"receiptNumber\", status, \"updatedAt\") VALUES"
                + " (?, ?, ?, 'posted', now())").params(receipt, b.org(), "GRN-D2-" + sfx()).update();
        String receiptLine = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"GoodsReceiptLine\" (id, \"organizationId\", \"goodsReceiptId\", description, quantity,"
                + " \"billedQuantity\", \"unitCost\") VALUES (?, ?, ?, 'D2 goods', 10, 4, 50)")
                .params(receiptLine, b.org(), receipt).update();
        postJe(b, today(), List.of(dr(CASH, 500), cr(grni, 500)));
        postJe(b, today(), List.of(dr(grni, 200), cr(CASH, 200)));
        assertTied(b, LedgerIntegrityService.GRNI);
        jdbc.sql("UPDATE \"GoodsReceiptLine\" SET \"billedQuantity\" = 6 WHERE id = ?").param(receiptLine).update();
        assertDrift(b, LedgerIntegrityService.GRNI, grni, "-100");
        jdbc.sql("UPDATE \"GoodsReceiptLine\" SET \"billedQuantity\" = 4 WHERE id = ?").param(receiptLine).update();
        assertTied(b, LedgerIntegrityService.GRNI);

        // I24: 200 paid out, 50 settled against an expense: 150 still with the employee.
        String advanceAccount = "1350";
        map(b, "expense_advance", advanceAccount);
        String advance = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"ExpenseAdvance\" (id, \"organizationId\", \"advanceNumber\", \"employeeId\", purpose, amount,"
                + " status, \"disbursedAmount\", \"settledAmount\", \"refundedAmount\") VALUES (?, ?, ?, ?, 'D2 trip', 200,"
                + " 'disbursed', 200, 50, 0)").params(advance, b.org(), "ADV-D2-" + sfx(), b.ownerId()).update();
        postJe(b, today(), List.of(dr(advanceAccount, 200), cr(CASH, 200)));
        postJe(b, today(), List.of(dr(CASH, 50), cr(advanceAccount, 50)));
        assertTied(b, LedgerIntegrityService.EXPENSE_ADVANCES);
        jdbc.sql("UPDATE \"ExpenseAdvance\" SET \"settledAmount\" = 80 WHERE id = ?").param(advance).update();
        assertDrift(b, LedgerIntegrityService.EXPENSE_ADVANCES, advanceAccount, "-30");
        jdbc.sql("UPDATE \"ExpenseAdvance\" SET \"settledAmount\" = 50 WHERE id = ?").param(advance).update();
        assertTied(b, LedgerIntegrityService.EXPENSE_ADVANCES);

        // I25: an approved run of 900 net is owed until it is paid; marked paid with no payment posted, it drifts.
        String netPay = mappedCode(b.org(), "net_pay_payable");
        String runEntry = postJe(b, today(), List.of(dr(CASH, 900), cr(netPay, 900)));
        String period = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrPayrollPeriod\" (id, \"organizationId\", \"periodCode\", \"startDate\", \"endDate\","
                + " \"updatedAt\") VALUES (?, ?, ?, now() - interval '30 days', now(), now())")
                .params(period, b.org(), "D2-" + sfx()).update();
        String run = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"HrPayrollRun\" (id, \"organizationId\", \"runNumber\", \"periodId\", status, \"totalNet\","
                + " \"journalEntryId\", \"updatedAt\") VALUES (?, ?, ?, ?, 'APPROVED', 900, ?, now())")
                .params(run, b.org(), "RUN-D2-" + sfx(), period, runEntry).update();
        assertTied(b, LedgerIntegrityService.PAYROLL_NET_PAY);
        jdbc.sql("UPDATE \"HrPayrollRun\" SET status = 'PAID' WHERE id = ?").param(run).update();
        assertDrift(b, LedgerIntegrityService.PAYROLL_NET_PAY, netPay, "-900");
        jdbc.sql("UPDATE \"HrPayrollRun\" SET status = 'APPROVED' WHERE id = ?").param(run).update();
        assertTied(b, LedgerIntegrityService.PAYROLL_NET_PAY);

        // I26: an open accrual of 400 and a voucher charge of 120 + 18 tax waiting for its supplier bill.
        String accrualAccount = "2240";
        String clearingAccount = "2230";
        map(b, "landed_cost_accrual", accrualAccount);
        map(b, "landed_cost_clearing", clearingAccount);
        String accrual = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LandedCostAccrual\" (id, \"organizationId\", number, \"goodsReceiptId\", \"basisValue\","
                + " amount, \"remainingAmount\", status) VALUES (?, ?, ?, ?, 4000, 400, 400, 'posted')")
                .params(accrual, b.org(), "LCA-D2-" + sfx(), receipt).update();
        String voucher = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LandedCost\" (id, \"organizationId\", code, status, \"voucherType\", \"updatedAt\") VALUES"
                + " (?, ?, ?, 'posted', 'voucher', now())").params(voucher, b.org(), "LC-D2-" + sfx()).update();
        String charge = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LandedCostCharge\" (id, \"organizationId\", \"landedCostId\", kind, amount, \"taxAmount\","
                + " treatment) VALUES (?, ?, ?, 'freight', 120, 18, 'capitalize')").params(charge, b.org(), voucher)
                .update();
        postJe(b, today(), List.of(dr(CASH, 400), cr(accrualAccount, 400)));
        postJe(b, today(), List.of(dr(CASH, 138), cr(clearingAccount, 138)));
        assertTied(b, LedgerIntegrityService.LANDED_COST);
        assertClearingRow(b, true);
        jdbc.sql("UPDATE \"LandedCostAccrual\" SET \"remainingAmount\" = 250, status = 'partially_cleared' WHERE id = ?")
                .param(accrual).update();
        assertDrift(b, LedgerIntegrityService.LANDED_COST, accrualAccount, "-150");
        jdbc.sql("UPDATE \"LandedCostAccrual\" SET \"remainingAmount\" = 400, status = 'posted' WHERE id = ?")
                .param(accrual).update();
        assertTied(b, LedgerIntegrityService.LANDED_COST);

        // A supplier bill entered by hand books 300 to clearing before any voucher links it (customs assessment
        // first): clearing is in debit and still explained.
        String supplier = okAs(b, 201, "POST", "/partners", Map.of("code", "D2-" + sfx(), "name", "D2 customs",
                "isSupplier", true)).get("id").asString();
        Map<String, Object> billLine = new LinkedHashMap<>();
        billLine.put("accountId", account(b.org(), clearingAccount));
        billLine.put("description", "Import duty");
        billLine.put("quantity", 1);
        billLine.put("unitPrice", 300);
        Res created = moneyAs(b, "POST", "/vendor-bills", Map.of("partnerId", supplier, "issueDate", today(),
                "reference", "ASM-" + sfx(), "lines", List.of(billLine)));
        assertThat(created.status()).as(created.raw().body()).isIn(200, 201);
        String bill = created.body().get("id").asString();
        Res postedBill = moneyAs(b, "POST", "/vendor-bills/" + bill + "/post", Map.of());
        assertThat(postedBill.status()).as(postedBill.raw().body()).isIn(200, 201);
        assertTied(b, LedgerIntegrityService.LANDED_COST);
        assertClearingRow(b, true);
        // The voucher links it: the charge credits clearing with the same 300.
        String linked = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LandedCostCharge\" (id, \"organizationId\", \"landedCostId\", kind, amount, \"taxAmount\","
                + " treatment, \"billMode\", \"vendorBillId\") VALUES (?, ?, ?, 'duty', 300, 0, 'capitalize', 'link', ?)")
                .params(linked, b.org(), voucher, bill).update();
        postJe(b, today(), List.of(dr(CASH, 300), cr(clearingAccount, 300)));
        assertTied(b, LedgerIntegrityService.LANDED_COST);
        assertClearingRow(b, true);
        // The voucher is reversed and its linked bill stays posted: clearing is back in debit, still explained.
        jdbc.sql("UPDATE \"LandedCostCharge\" SET \"landedCostId\" = ? WHERE id = ?").params(reversedVoucher(b), linked)
                .update();
        postJe(b, today(), List.of(dr(clearingAccount, 300), cr(CASH, 300)));
        assertTied(b, LedgerIntegrityService.LANDED_COST);
        assertClearingRow(b, true);
        // A bill line that no longer says what the ledger carries is reported.
        jdbc.sql("UPDATE \"DocumentLine\" SET subtotal = 260 WHERE \"documentId\" = ?").param(bill).update();
        assertDrift(b, LedgerIntegrityService.LANDED_COST, clearingAccount, "40");
        assertClearingRow(b, false);
        jdbc.sql("UPDATE \"DocumentLine\" SET subtotal = 300 WHERE \"documentId\" = ?").param(bill).update();
        assertTied(b, LedgerIntegrityService.LANDED_COST);
        assertClearingRow(b, true);
        assertThat(failing(report(b))).isEmpty();
    }

    /**
     * Wave D14 (finding N5): the clearing row of the landed-cost reconciliation report measures clearing as I26 does,
     * so it agrees with the ledger exactly when the check does (before D14 a bill entered first, or left by a reversed
     * voucher, showed as a difference there).
     */
    private void assertClearingRow(Books b, boolean ties) {
        JsonNode row = null;
        for (JsonNode r : okAs(b, 200, "GET", "/procurement/landed-cost-reports/reconciliation", null).get("rows")) {
            if ("2155".equals(r.get("key").asString())) {
                row = r;
            }
        }
        assertThat(row).as("the clearing row").isNotNull();
        assertThat(row.get("ok").asBoolean()).as(row.toString()).isEqualTo(ties);
    }

    /** A reversed landed cost voucher of the company (a row only: the test books its entries itself). */
    private String reversedVoucher(Books b) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"LandedCost\" (id, \"organizationId\", code, status, \"voucherType\", \"updatedAt\") VALUES"
                + " (?, ?, ?, 'reversed', 'voucher', now())").params(id, b.org(), "LC-D2-" + sfx()).update();
        return id;
    }

    @Test
    @DisplayName("I27 / I28: a petty cash fund below zero, an accepted count whose difference was never booked, and an"
            + " intercompany invoice whose mirror failed are reported")
    void pettyCashAndIntercompany() {
        Books b = freshBooks();
        String petty = mappedCode(b.org(), "petty_cash");
        String fund = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PettyCashFund\" (id, \"organizationId\", name, \"accountId\", \"floatAmount\") VALUES"
                + " (?, ?, ?, ?, 100)").params(fund, b.org(), "D2 fund " + sfx(), account(b.org(), petty)).update();
        postJe(b, today(), List.of(dr(petty, 100), cr(CASH, 100)));
        assertTied(b, LedgerIntegrityService.PETTY_CASH);

        postJe(b, today(), List.of(dr(CASH, 150), cr(petty, 150)));
        JsonNode negative = check(report(b), LedgerIntegrityService.PETTY_CASH);
        assertThat(negative.get("ok").asBoolean()).isFalse();
        assertThat(negative.get("rows").get(0).get("problem").asString()).isEqualTo("negative balance");
        assertThat(dec(negative.get("rows").get(0), "balance")).isEqualByComparingTo("-50");
        postJe(b, today(), List.of(dr(petty, 50), cr(CASH, 50)));
        assertTied(b, LedgerIntegrityService.PETTY_CASH);

        String count = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PettyCashCount\" (id, \"organizationId\", \"fundId\", \"expectedBalance\", \"countedAmount\","
                + " difference, status) VALUES (?, ?, ?, 100, 90, -10, 'posted')").params(count, b.org(), fund).update();
        JsonNode unbooked = check(report(b), LedgerIntegrityService.PETTY_CASH);
        assertThat(unbooked.get("ok").asBoolean()).isFalse();
        assertThat(unbooked.get("rows").get(0).get("problem").asString()).isEqualTo("count difference not booked");
        assertThat(unbooked.get("rows").get(0).get("countId").asString()).isEqualTo(count);
        // a count waiting for its approver has posted nothing yet, and is not a finding
        jdbc.sql("UPDATE \"PettyCashCount\" SET status = 'pending' WHERE id = ?").param(count).update();
        assertTied(b, LedgerIntegrityService.PETTY_CASH);

        // I28: a posted invoice to a group company whose bill was never created on the other side.
        String customer = okAs(b, 201, "POST", "/partners", Map.of("code", "D2-" + sfx(), "name", "D2 group company",
                "isCustomer", true)).get("id").asString();
        String product = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"updatedAt\") VALUES (?, ?, ?, 'D2 service', 'service', 100, 0,"
                + " false, now())").params(product, b.org(), "D2-" + sfx()).update();
        String invoice = okAs(b, 200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", today(), "lines",
                List.of(Map.of("productId", product, "quantity", 1, "unitPrice", 500)))).get("id").asString();
        okAs(b, 200, "POST", "/invoices/" + invoice + "/post", null);
        String mirror = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"IntercompanyTransaction\" (id, \"organizationId\", \"sourceDocumentId\","
                + " \"sourceDocumentType\", \"targetOrganizationId\", amount, status, error, \"updatedAt\") VALUES (?, ?, ?,"
                + " 'sales_invoice', ?, 500, 'failed', 'D2: the receiving company has no payable account', now())")
                .params(mirror, b.org(), invoice, b.org()).update();
        JsonNode fresh = check(report(b), LedgerIntegrityService.INTERCOMPANY);
        assertThat(fresh.get("skipped").asBoolean()).isFalse();
        assertThat(fresh.get("ok").asBoolean()).as("a mirror is settled in the request that starts it").isTrue();
        jdbc.sql("UPDATE \"IntercompanyTransaction\" SET \"updatedAt\" = now() - interval '1 hour' WHERE id = ?")
                .param(mirror).update();
        JsonNode failed = check(report(b), LedgerIntegrityService.INTERCOMPANY);
        assertThat(failed.get("ok").asBoolean()).isFalse();
        assertThat(failed.get("rows").get(0).get("transactionId").asString()).isEqualTo(mirror);
        assertThat(failed.get("rows").get(0).get("documentId").asString()).isEqualTo(invoice);
        jdbc.sql("UPDATE \"IntercompanyTransaction\" SET status = 'mirrored', error = NULL WHERE id = ?").param(mirror)
                .update();
        assertTied(b, LedgerIntegrityService.INTERCOMPANY);
    }

    // ------------------------------------------------------------------ helpers

    private static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    private String receive(Books b, String customer, String bank, String ccy, String kind, int amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("partnerId", customer);
        body.put("amount", amount);
        body.put("paymentMethod", "bank");
        body.put("accountId", bank);
        body.put("currencyCode", ccy);
        body.put("receivedDate", today());
        body.put("kind", kind);
        Res r = moneyAs(b, "POST", "/customer-deposits", body);
        assertThat(r.status()).as(r.raw().body()).isIn(200, 201);
        return r.body().get("id").asString();
    }

    /** Point {@code key} at the account with {@code code}. */
    private void map(Books b, String key, String code) {
        jdbc.sql("INSERT INTO \"AccountMapping\" (id, \"organizationId\", key, \"accountId\", \"updatedAt\") VALUES"
                + " (?, ?, ?, ?, now()) ON CONFLICT (\"organizationId\", key) DO UPDATE SET \"accountId\" ="
                + " EXCLUDED.\"accountId\", \"deletedAt\" = NULL").params(UUID.randomUUID().toString(), b.org(), key,
                account(b.org(), code)).update();
    }

    private void assertTied(Books b, String key) {
        JsonNode c = check(report(b), key);
        assertThat(c.get("skipped").asBoolean()).as(c.toString()).isFalse();
        assertThat(c.get("ok").asBoolean()).as(c.toString()).isTrue();
    }

    /** The check fails with one row on {@code accountCode} whose sub-ledger − ledger difference is {@code difference}. */
    private void assertDrift(Books b, String key, String accountCode, String difference) {
        JsonNode c = check(report(b), key);
        assertThat(c.get("ok").asBoolean()).as(c.toString()).isFalse();
        assertThat(c.get("rows")).as(c.toString()).hasSize(1);
        assertThat(c.get("rows").get(0).get("accountCode").asString()).isEqualTo(accountCode);
        assertThat(dec(c.get("rows").get(0), "difference")).isEqualByComparingTo(difference);
    }

    private static BigDecimal dec(JsonNode row, String field) {
        return new BigDecimal(row.get(field).asString());
    }

    private JsonNode report(Books b) {
        return okAs(b, 200, "GET", "/reports/accounting/integrity/live", null);
    }

    private static List<String> failing(JsonNode report) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode c : report.get("checks")) {
            if (!c.get("ok").asBoolean()) {
                out.add(c.get("key").asString());
            }
        }
        return out;
    }

    private static JsonNode check(JsonNode report, String key) {
        for (JsonNode c : report.get("checks")) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key + " in " + report);
    }
}
