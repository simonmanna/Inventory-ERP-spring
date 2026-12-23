package com.inventoryerp.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Open amounts at a past day (2026-12-23). The list of a past month end is what the ledger said on that day, whatever
 * happened to its documents afterwards: a payment, a credit note, a refund, a deposit, a write-off, and, once the month
 * is closed, a void, a reversal or a cancellation. After every step the list is compared, document by document and with
 * the control account, at the end of last month and today.
 *
 * <p>Before the fix the past list left out refunds of credit notes and credit applied to invoices, took a deposit off
 * an invoice twice, and forgot what a payment voided or a document cancelled later had been on the day.
 */
class OpenItemsAtPastDayIT extends AccountingFixtures {

    private Books b;
    private LocalDate last;
    private String monthEnd;

    private void books() {
        LocalDate[] months = lastAndThisMonth();
        b = freshBooks();
        monthlyPeriods(b, months);
        last = months[0];
        monthEnd = months[1].minusDays(1).toString();
    }

    @Test
    @DisplayName("customers: payments, credit notes, refunds, deposits, voids, reversals and a cancellation made later")
    void customers() {
        books();
        String customer = partner(false);
        String invoice = document("/invoices", customer, last.plusDays(4), 1000);
        String paid = receive(customer, invoice, 300, last.plusDays(6));
        String credit = document("/credit-notes", customer, last.plusDays(8), 200);
        money("/credit-notes/" + credit + "/allocate", Map.of("documentId", invoice, "amount", 200));
        String paidOut = document("/credit-notes", customer, last.plusDays(9), 100);
        String small = document("/invoices", customer, last.plusDays(10), 70);
        Map<String, Integer> then = Map.of(invoice, 500, paidOut, -100, small, 70);
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), then);

        // this month: a payment, a credit note, the money of the other credit note, a deposit
        receive(customer, invoice, 100, LocalDate.now());
        String late = document("/credit-notes", customer, LocalDate.now(), 50);
        money("/credit-notes/" + late + "/allocate", Map.of("documentId", invoice, "amount", 50));
        String refund = money("/sales/credit-notes/" + paidOut + "/refund", Map.of("paymentMethod", "bank"))
                .get("paymentId").asString();
        String deposit = money("/customer-deposits", Map.of("partnerId", customer, "amount", 150, "paymentMethod",
                "bank")).get("id").asString();
        money("/customer-deposits/" + deposit + "/apply", Map.of("documentId", invoice));
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(invoice, 200, small, 70));

        // the month is closed; what is taken back now belongs to this month
        closePeriod(b, monthEnd);
        money("/payments/" + paid + "/void", Map.of("reason", "Bounced"));
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(invoice, 500, small, 70));
        money("/credit-notes/" + credit + "/reverse", Map.of("reason", "Raised in error"));
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(invoice, 700, small, 70));
        money("/invoices/" + small + "/cancel", Map.of("reason", "Raised in error"));
        money("/payments/" + refund + "/void", Map.of("reason", "Never collected"));
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(invoice, 700, paidOut, -100));
    }

    @Test
    @DisplayName("customers: money received before the invoice, and a void inside the open month")
    void advanceAndVoidInTheOpenMonth() {
        books();
        String customer = partner(false);
        // an advance of last month pays an invoice of this month: at the month end it is money not yet used
        String advance = money("/payments", Map.of("partnerId", customer, "paymentDate", last.plusDays(3).toString(),
                "amount", 80, "paymentMethod", "bank")).get("id").asString();
        String invoice = document("/invoices", customer, LocalDate.now(), 80);
        money("/payments/" + advance + "/allocations", Map.of("allocations", List.of(Map.of("documentId", invoice,
                "amount", 80))));
        assertOpen("ar", monthEnd, Map.of());
        assertThat(total("ar", monthEnd, "subledger")).as("the advance, not yet used").isEqualByComparingTo("-80");
        assertOpen("ar", today(), Map.of());

        // the month is still open, so the void is dated like the payment: the invoice was never paid
        String older = document("/invoices", customer, last.plusDays(4), 60);
        String paid = receive(customer, older, 60, last.plusDays(6));
        assertOpen("ar", monthEnd, Map.of());
        money("/payments/" + paid + "/void", Map.of("reason", "Wrong customer"));
        assertOpen("ar", monthEnd, Map.of(older, 60));
        assertOpen("ar", today(), Map.of(older, 60));

        // an older advance applied today to an older invoice: both belong to last month, the balance stays
        String early = money("/payments", Map.of("partnerId", customer, "paymentDate", last.plusDays(2).toString(),
                "amount", 25, "paymentMethod", "bank")).get("id").asString();
        BigDecimal owed = total("ar", monthEnd, "subledger");
        money("/payments/" + early + "/allocations", Map.of("allocations", List.of(Map.of("documentId", older, "amount",
                25))));
        assertOpen("ar", monthEnd, Map.of(older, 35));
        assertThat(total("ar", monthEnd, "subledger")).isEqualByComparingTo(owed);
    }

    @Test
    @DisplayName("suppliers: payments, write-offs, debit notes and claims made later, and their voids and reversals")
    void suppliers() {
        books();
        String supplier = partner(true);
        String bill = document("/vendor-bills", supplier, last.plusDays(4), 400);
        String paid = pay(supplier, bill, 100, last.plusDays(6));
        String gone = document("/vendor-bills", supplier, last.plusDays(5), 90);
        String early = money("/vendor-bills/" + gone + "/write-off", Map.of("reason", "Waived", "amount", 40))
                .get("writeOff").get("journalEntryId").asString();
        Map<String, Integer> then = Map.of(bill, 300, gone, 90);
        assertOpen("ap", monthEnd, then);
        assertOpen("ap", today(), Map.of(bill, 300, gone, 50));

        pay(supplier, bill, 50, LocalDate.now());
        money("/vendor-bills/" + bill + "/write-off", Map.of("reason", "Waived", "amount", 20));
        String note = okAs(b, 201, "POST", "/procurement/debit-notes", Map.of("direction", "inbound", "partnerId",
                supplier, "documentId", bill, "reason", "price_adjustment", "issueDate", today(), "lines",
                List.of(Map.of("description", "Price went up", "quantity", 1, "unitPrice", 15)))).get("id").asString();
        money("PATCH", "/procurement/debit-notes/" + note + "/post", null);
        String claim = okAs(b, 201, "POST", "/procurement/claims", Map.of("partnerId", supplier, "type", "price",
                "amount", 30, "description", "Over-priced", "vendorBillId", bill)).get("id").asString();
        okAs(b, 200, "POST", "/procurement/claims/" + claim + "/submit", null);
        okAs(b, 200, "POST", "/procurement/claims/" + claim + "/accept", Map.of("response", "agreed"));
        money("/procurement/claims/" + claim + "/settle", Map.of("classification", "price_variance"));
        assertOpen("ap", monthEnd, then);
        assertOpen("ap", today(), Map.of(bill, 215, gone, 50));

        closePeriod(b, monthEnd);
        money("/payments/" + paid + "/void", Map.of("reason", "Bank sent it back"));
        money("/vendor-bills/" + gone + "/write-offs/" + early + "/reverse", Map.of("reason", "Not waived after all"));
        money("PATCH", "/procurement/debit-notes/" + note + "/reverse", Map.of("reason", "Old price confirmed"));
        assertOpen("ap", monthEnd, then);
        assertOpen("ap", today(), Map.of(bill, 300, gone, 90));
        money("/vendor-bills/" + gone + "/cancel", Map.of("reason", "Raised in error"));
        assertOpen("ap", monthEnd, then);
        assertOpen("ap", today(), Map.of(bill, 300));
    }

    @Test
    @DisplayName("till sales on credit: goods brought back, a payment and a write-off made later")
    void tillSales() {
        books();
        String customer = partner(false);
        String returned = tillSale(customer, 100, 60, "posted");
        String finished = tillSale(customer, 40, 0, "refunded");
        String writtenOff = tillSale(customer, 25, 0, "posted");
        // 40 of the first came back on credit today, 10 more were paid out in money; the second came back in full
        refund(customer, returned, 40, 10);
        refund(customer, finished, 40, 0);
        entry(writtenOff, "pos_invoice_writeoff", today(), List.of(JeLine.dr(accountCodeOfCategory(b.org(),
                "operating_expense"), 25), receivable(customer, -25)));
        Map<String, Integer> then = Map.of(returned, 100, finished, 40, writtenOff, 25);
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(returned, 60));

        money("/payments", Map.of("partnerId", customer, "paymentDate", today(), "amount", 20, "paymentMethod", "cash",
                "allocations", List.of(Map.of("invoiceId", returned, "amount", 20))));
        assertOpen("ar", monthEnd, then);
        assertOpen("ar", today(), Map.of(returned, 40));
    }

    // ------------------------------------------------------------------ documents

    private String partner(boolean supplier) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"isCustomer\","
                + " \"updatedAt\") VALUES (?, ?, 'P1', 'Past day', ?, ?, now())")
                .params(id, b.org(), supplier, !supplier).update();
        return id;
    }

    /** A posted invoice, credit note or supplier bill of one line. */
    private String document(String path, String partner, LocalDate day, int amount) {
        String id = okAs(b, 200, "POST", path, Map.of("partnerId", partner, "issueDate", day.toString(), "lines",
                List.of(Map.of("description", "Service", "quantity", 1, "unitPrice", amount)))).get("id").asString();
        okAs(b, 200, "POST", path + "/" + id + "/post", path.startsWith("/vendor") ? Map.of("override3WM", true,
                "overrideApproval", true) : null);
        return id;
    }

    private String receive(String partner, String invoice, int amount, LocalDate day) {
        return payment("/payments", partner, invoice, amount, day);
    }

    private String pay(String partner, String bill, int amount, LocalDate day) {
        return payment("/supplier-payments", partner, bill, amount, day);
    }

    private String payment(String path, String partner, String document, int amount, LocalDate day) {
        return money(path, Map.of("partnerId", partner, "paymentDate", day.toString(), "amount", amount,
                "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", document, "amount", amount))))
                .get("id").asString();
    }

    /** A till sale on credit as it stands today: its row, and the entry of the day it was sold. */
    private String tillSale(String customer, int total, int residual, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Invoice\" (id, \"organizationId\", \"invoiceNumber\", \"partnerId\", \"issueDate\","
                + " subtotal, \"totalAmount\", \"amountResidual\", status, \"receivableAccountId\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, ?::timestamp, ?, ?, ?, ?::\"InvoiceStatus\", ?, now())").params(id, b.org(),
                        "T-" + id.substring(0, 8), customer, last.plusDays(4) + " 10:00:00", total, total, residual,
                        status, mapped(b.org(), "accounts_receivable")).update();
        entry(id, "pos_invoice", last.plusDays(4).toString(), List.of(receivable(customer, total), JeLine.cr("4100",
                total)));
        return id;
    }

    /** Goods brought back today: {@code credited} comes off what the customer owes, {@code paid} is paid out. */
    private void refund(String customer, String invoice, int credited, int paid) {
        String id = UUID.randomUUID().toString();
        List<JeLine> lines = new ArrayList<>(List.of(JeLine.dr("4100", credited + paid), receivable(customer,
                -credited)));
        if (paid > 0) {
            lines.add(JeLine.cr("1100", paid));
        }
        jdbc.sql("INSERT INTO \"PosRefund\" (id, \"organizationId\", \"invoiceId\", amount, reason,"
                + " \"stockDisposition\", items, payments, \"journalEntryId\", \"approvedById\") VALUES (?, ?, ?, ?,"
                + " 'Brought back', 'restock', '[]'::jsonb, ?::jsonb, ?, ?)").params(id, b.org(), invoice, credited
                        + paid, paid == 0 ? "[]" : "[{\"amount\": \"" + paid + "\"}]", entry(id, "pos_refund", today(),
                                lines), b.ownerId()).update();
    }

    private JeLine receivable(String customer, int amount) {
        String account = mappedCode(b.org(), "accounts_receivable");
        return (amount > 0 ? JeLine.dr(account, amount) : JeLine.cr(account, -amount)).partner(customer);
    }

    /** One posted entry of the given source document. */
    private String entry(String sourceId, String sourceType, String day, List<JeLine> lines) {
        List<PostingRequest.Line> out = lines.stream().map(l -> new PostingRequest.Line(account(b.org(), l
                .accountCode()), l.debit().signum() == 0 ? null : l.debit(), l.credit().signum() == 0 ? null
                        : l.credit(), l.partnerId(), "Till", null, null, null)).toList();
        return (String) inTenant(b.org(), b.ownerId(), () -> posting.post(new PostingRequest("GEN", Instant.parse(day
                + "T10:00:00Z"), "Till", null, null, sourceType, sourceId, null, null, null, null, null, out)))
                .get("id");
    }

    private JsonNode money(String path, Object body) {
        return money("POST", path, body);
    }

    private JsonNode money(String method, String path, Object body) {
        Res r = moneyAs(b, method, path, body);
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    // ------------------------------------------------------------------ what the reports say

    /** The open documents of the side at the day are exactly these, and the reconciliation finds no difference. */
    private void assertOpen(String side, String day, Map<String, Integer> expected) {
        assertThat(open(side, day)).as(side + " at " + day).isEqualTo(amounts(expected));
        assertThat(total(side, day, "difference")).as(side + " against the ledger at " + day).isZero();
    }

    private static Map<String, BigDecimal> amounts(Map<String, Integer> expected) {
        Map<String, BigDecimal> out = new TreeMap<>();
        expected.forEach((id, amount) -> out.put(id, new BigDecimal(amount).setScale(2)));
        return out;
    }

    private Map<String, BigDecimal> open(String side, String day) {
        Map<String, BigDecimal> out = new TreeMap<>();
        for (JsonNode row : report(side + ".aging-detail", day).get("rows")) {
            JsonNode values = row.get("values");
            if (values != null && values.hasNonNull("number")) {
                String id = row.hasNonNull("id") ? row.get("id").asString() : values.get("_id").asString();
                out.put(id, new BigDecimal(values.get("residual").asString()).setScale(2));
            }
        }
        return out;
    }

    /** A total of the reconciliation; without a balance on either side it has no rows and no totals. */
    private BigDecimal total(String side, String day, String key) {
        JsonNode report = report(side + ".reconciliation", day);
        if (report.get("rows").isEmpty()) {
            return BigDecimal.ZERO;
        }
        return new BigDecimal(report.get("totals").get(key).asString());
    }

    private JsonNode report(String id, String day) {
        return okAs(b, 200, "POST", "/reports/run/" + id, new HashMap<>(Map.of("asOf", day)));
    }
}
