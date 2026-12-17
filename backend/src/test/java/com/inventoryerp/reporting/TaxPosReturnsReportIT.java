package com.inventoryerp.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * Accounting Wave D, step D7 (readiness review 2026-12-14): the VAT reports count what a POS refund and a no-receipt
 * return gave back. Before, a part refund stayed out of the documents (the invoice kept its whole tax), a fully
 * refunded invoice dropped out of the period it was sold in, and a no-receipt return was not a document at all, so the
 * VAT reports disagreed with the VAT account the postings had already corrected.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaxPosReturnsReportIT extends ApiTestSupport {

    static final String PIN = "4321";

    String sfx;
    String vatAccount;
    String taxCode;
    String vatId;
    String productId;
    String registerId;
    String sessionId;
    String adminId;

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    JsonNode money(String path, Object body) {
        Res r = keyed("POST", path, body);
        assertThat(r.status()).as(path + " " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        // A VAT with its own ledger account: nothing else posts to it, so the figures below are exact.
        String liabilityCategory = jdbc.sql("SELECT a.\"categoryId\" FROM \"Account\" a JOIN \"AccountMapping\" m ON"
                + " m.\"accountId\" = a.id WHERE m.\"organizationId\" = ? AND m.key = 'tax_payable' AND m.\"deletedAt\""
                + " IS NULL").param(demoOrg).query(String.class).single();
        vatAccount = ok(201, "POST", "/accounts", Map.of("code", "22" + sfx, "name", "Output VAT " + sfx, "categoryId",
                liabilityCategory)).get("id").asString();
        taxCode = "TPR" + sfx;
        vatId = ok(201, "POST", "/taxes", Map.of("name", "Returns VAT " + sfx, "code", taxCode, "rate", 18, "type",
                "vat", "vatCategory", "standard", "accountId", vatAccount)).get("id").asString();
        productId = ok(201, "POST", "/products", Map.of("code", "TPR-" + sfx, "name", "Kettle " + sfx, "productType",
                "service", "salesPrice", 50000, "taxId", vatId)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "TPR-" + sfx, "name", "VAT returns till " + sfx))
                .get("id").asString();
        sessionId = money("/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0)).get("id")
                .asString();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "any")));
    }

    @AfterAll
    void restore() {
        ok(200, "PATCH", "/pos/settings", Map.of("retail", Map.of("noReceiptReturns", "store_credit")));
        forceCloseSessions(List.of(registerId));
    }

    /** A cash sale of {@code quantity} kettles at 50,000 plus 18 % VAT; returns the invoice id. */
    String sale(int quantity) {
        return money("/pos/checkout", Map.of("cashSessionId", sessionId, "lines", List.of(Map.of("productId", productId,
                "description", "Kettle", "quantity", quantity, "unitPrice", 50000, "taxId", vatId, "taxInclusive",
                false)), "tenders", List.of(Map.of("method", "cash", "amount", quantity * 59000)))).get("invoiceId")
                .asString();
    }

    void refund(String invoiceId, Integer quantity) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Returned", "overrideById", adminId,
                "overridePin", PIN, "stockDisposition", "no_return", "cashSessionId", sessionId));
        if (quantity != null) {
            String line = ok(200, "GET", "/returns/invoices/" + invoiceId, null).get("lines").get(0).get("id").asString();
            body.put("lines", List.of(Map.of("lineId", line, "quantity", quantity)));
        }
        money("/pos/invoices/" + invoiceId + "/refund", body);
    }

    @Test
    @DisplayName("VAT reports: a part refund, a full refund and a no-receipt return reduce output VAT, and the documents"
            + " agree with the VAT account")
    void posReturnsReduceOutputVat() {
        String partly = sale(3); // output VAT 27,000
        refund(partly, 1); // 9,000 back; the invoice stays paid
        String fully = sale(1); // 9,000
        refund(fully, null); // 9,000 back; the invoice is now refunded
        JsonNode noReceipt = money("/pos/returns/no-receipt", Map.of("cashSessionId", sessionId, "reason",
                "No receipt", "lines", List.of(Map.of("productId", productId, "quantity", 1, "unitPrice", 50000)),
                "refundTo", "cash", "stockDisposition", "no_return", "overrideById", adminId, "overridePin", PIN));
        assertThat(noReceipt.get("amount").decimalValue()).isEqualByComparingTo("59000"); // 9,000 of it VAT
        assertThat(jdbc.sql("SELECT status::text FROM \"Invoice\" WHERE id = ?").param(fully).query(String.class)
                .single()).isEqualTo("refunded");

        // What the postings left on the VAT account: 27,000 − 9,000 + 9,000 − 9,000 − 9,000.
        BigDecimal ledger = jdbc.sql("SELECT coalesce(sum(l.\"baseCredit\" - l.\"baseDebit\"), 0) FROM \"JournalLine\" l"
                + " JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"accountId\" = ? AND e.status::text IN"
                + " ('posted', 'reversed')").param(vatAccount).query(BigDecimal.class).single();
        assertThat(ledger).isEqualByComparingTo("9000");

        Map<String, Object> range = Map.of("from", LocalDate.now(ZoneOffset.UTC).minusDays(1).toString(), "to",
                LocalDate.now(ZoneOffset.UTC).plusDays(1).toString());
        JsonNode reconciliation = row(run("tax.reconciliation", range), vatAccount).get("values");
        assertThat(dec(reconciliation.get("gl"))).isEqualByComparingTo("9000");
        assertThat(dec(reconciliation.get("documents"))).isEqualByComparingTo("9000");
        assertThat(dec(reconciliation.get("difference"))).isEqualByComparingTo("0");

        JsonNode summary = row(run("tax.vat-summary", range), taxCode).get("values");
        assertThat(dec(summary.get("outputVat"))).isEqualByComparingTo("9000");
        assertThat(dec(summary.get("salesBase"))).isEqualByComparingTo("50000");

        // The detail lists each return as its own negative row.
        JsonNode detail = run("tax.output-vat", range);
        long refunds = 0;
        long noReceiptRows = 0;
        for (JsonNode r : detail.get("rows")) {
            JsonNode v = r.get("values");
            if (v != null && taxCode.equals(text(v.get("taxCode")))) {
                refunds += "pos_refund".equals(text(v.get("kind"))) ? 1 : 0;
                noReceiptRows += "pos_no_receipt_return".equals(text(v.get("kind"))) ? 1 : 0;
            }
        }
        assertThat(refunds).isEqualTo(2);
        assertThat(noReceiptRows).isEqualTo(1);
    }

    JsonNode run(String id, Object body) {
        Res r = call("POST", "/reports/run/" + id, body, adminToken);
        assertThat(r.status()).as(id + " " + r.raw().body()).isEqualTo(200);
        return r.body();
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static String text(JsonNode n) {
        return n == null || n.isNull() ? null : n.asString();
    }

    static JsonNode row(JsonNode result, String id) {
        for (JsonNode r : result.get("rows")) {
            if (id.equals(text(r.get("id")))) {
                return r;
            }
        }
        throw new AssertionError("no row " + id + " in " + result.get("rows"));
    }
}
