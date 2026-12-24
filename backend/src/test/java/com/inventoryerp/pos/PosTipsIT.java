package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * POS restaurant W8b (ADR-S100): a tip is not revenue. It is taken with the bill's payment (same idempotent request),
 * booked Dr tender / Cr Tips Payable (2190), kept out of the invoice and the sales totals, shown on its own in the
 * shift report, and paid out to staff from the shift's drawer cash (pay_out Dr Tips Payable / Cr drawer), never more
 * than the shift's outstanding tips.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PosTipsIT extends ApiTestSupport {

    String sfx;
    String registerId;
    String sessionId;
    String productId;
    String vatId;
    final List<String> orders = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        vatId = ok(201, "POST", "/taxes", Map.of("name", "TIP VAT " + sfx, "rate", 18, "type", "vat",
                "vatCategory", "standard")).get("id").asString();
        productId = ok(201, "POST", "/products", Map.of("code", "TIP-" + sfx, "name", "Burger " + sfx,
                "productType", "service", "salesPrice", 50000, "taxId", vatId)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "TIP-" + sfx, "name", "Tip till " + sfx))
                .get("id").asString();
        sessionId = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0))
                .get("id").asString();
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant"));
    }

    @AfterAll
    void cleanup() {
        ok(200, "PATCH", "/pos/settings", Map.of("posMode", "cafe", "capabilities", Map.of()));
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    // ------------------------------------------------------------------ helpers

    Res keyed(String method, String path, Object body, String key) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", key));
    }

    JsonNode money(int status, String method, String path, Object body) {
        Res r = keyed(method, path, body, UUID.randomUUID().toString());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    /** The card terminal's settlement account (a bank account; card tenders may use one). */
    String cardAccount() {
        return jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key ="
                + " 'default_bank' AND \"deletedAt\" IS NULL").param(demoOrg).query(String.class).single();
    }

    Map<String, Object> checkoutBody(String method, Map<String, Object> tip, Object amountTendered) {
        Map<String, Object> tender = new LinkedHashMap<>(Map.of("method", method, "amount", 118000));
        if (!"cash".equals(method)) {
            tender.put("accountId", cardAccount());
        }
        Map<String, Object> body = new LinkedHashMap<>(Map.of("cashSessionId", sessionId, "orderType", "takeaway",
                "lines", List.of(Map.of("productId", productId, "description", "Burger", "quantity", 2,
                        "unitPrice", 50000, "taxId", vatId, "taxInclusive", false)),
                "expectedTotal", 118000, "tenders", List.of(tender)));
        if (tip != null) {
            body.put("tip", tip);
        }
        if (amountTendered != null) {
            body.put("amountTendered", amountTendered);
        }
        return body;
    }

    JsonNode checkout(Map<String, Object> body, String key) {
        Res r = keyed("POST", "/pos/checkout", body, key);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        orders.add(r.body().get("orderId").asString());
        return r.body();
    }

    BigDecimal expected() {
        return new BigDecimal(ok(200, "GET", "/cash-sessions/" + sessionId + "/expected", null).get("expectedCash")
                .asString());
    }

    /** Net credit (credit − debit) on account {@code code} from entries of {@code sourceType} / {@code sourceId}. */
    BigDecimal credited(String sourceType, String sourceId, String code) {
        return jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON"
                + " e.id = l.\"journalEntryId\" JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE e.\"sourceType\" = ?"
                + " AND e.\"sourceId\" = ? AND a.code = ?").params(sourceType, sourceId, code).query(BigDecimal.class)
                .single();
    }

    BigDecimal imbalance(String sourceType, String sourceId) {
        return jdbc.sql("SELECT coalesce(sum(l.debit) - sum(l.credit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e"
                + " ON e.id = l.\"journalEntryId\" WHERE e.\"sourceType\" = ? AND e.\"sourceId\" = ?")
                .params(sourceType, sourceId).query(BigDecimal.class).single();
    }

    List<Map<String, Object>> tipRows(String invoiceId) {
        return jdbc.sql("SELECT * FROM \"PosTip\" WHERE \"invoiceId\" = ?").param(invoiceId).query().listOfRows();
    }

    static BigDecimal dec(JsonNode n) {
        return new BigDecimal(n.asString());
    }

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @Order(1)
    @DisplayName("cash tip: Dr drawer / Cr Tips Payable 2190, not in the invoice, change net of the tip, drawer grows")
    void cashTip() {
        BigDecimal before = expected();
        JsonNode sale = checkout(checkoutBody("cash", Map.of("amount", 5000, "method", "cash"), 130000),
                UUID.randomUUID().toString());
        String inv = sale.get("invoiceId").asString();
        assertThat(sale.get("change").decimalValue()).isEqualByComparingTo("7000");
        assertThat(sale.get("tip").get("amount").decimalValue()).isEqualByComparingTo("5000");
        BigDecimal total = jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?").param(inv)
                .query(BigDecimal.class).single();
        assertThat(total).isEqualByComparingTo("118000");
        List<Map<String, Object>> tips = tipRows(inv);
        assertThat(tips).hasSize(1);
        String movementId = (String) tips.getFirst().get("cashMovementId");
        assertThat(movementId).isNotNull();
        assertThat(credited("cash_movement", movementId, "2190")).isEqualByComparingTo("5000");
        assertThat(imbalance("cash_movement", movementId)).isEqualByComparingTo("0");
        assertThat(credited("invoice", inv, "2190")).isEqualByComparingTo("0");
        assertThat(expected().subtract(before)).isEqualByComparingTo("123000");
        // the customer's receipt names the tip: 5,000 of what was handed over is no change
        assertThat(sale.get("receiptText").asString()).containsPattern("Paid: +\\S+ 118,000\\n *Cash tendered: +\\S+"
                + " 130,000\\n *Tip: +\\S+ 5,000\\n *Change: +\\S+ 7,000");
        assertThat(ok(200, "GET", "/pos/receipts/" + inv, null).get("tip").get("amount").asInt()).isEqualTo(5000);
    }

    @Test
    @Order(2)
    @DisplayName("card tip: Dr the card's settlement account / Cr Tips Payable 2190; the drawer is unchanged")
    void cardTip() {
        BigDecimal before = expected();
        JsonNode sale = checkout(checkoutBody("card", Map.of("amount", 3000, "method", "card", "accountId",
                cardAccount()), null),
                UUID.randomUUID().toString());
        String inv = sale.get("invoiceId").asString();
        List<Map<String, Object>> tips = tipRows(inv);
        assertThat(tips).hasSize(1);
        String tipId = (String) tips.getFirst().get("id");
        assertThat(credited("pos_tip", tipId, "2190")).isEqualByComparingTo("3000");
        assertThat(imbalance("pos_tip", tipId)).isEqualByComparingTo("0");
        assertThat(tips.getFirst().get("accountId")).isEqualTo(cardAccount());
        BigDecimal debited = jdbc.sql("SELECT coalesce(sum(l.debit - l.credit), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"sourceType\" = 'pos_tip' AND e.\"sourceId\" = ?"
                + " AND l.\"accountId\" = ?").params(tipId, cardAccount()).query(BigDecimal.class).single();
        assertThat(debited).isEqualByComparingTo("3000");
        assertThat(expected()).isEqualByComparingTo(before);
        assertThat(sale.get("receiptText").asString()).doesNotContain("Change:")
                .containsPattern("Paid: +\\S+ 118,000\\n *Tip \\(card\\): +\\S+ 3,000");
    }

    @Test
    @Order(3)
    @DisplayName("shift report shows tips on their own; sales totals exclude them")
    void reportShowsTips() {
        JsonNode x = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + sessionId, null);
        JsonNode t = x.get("totals");
        assertThat(dec(t.get("tipsCollected"))).isEqualByComparingTo("8000");
        assertThat(dec(t.get("tipsPaidOut"))).isEqualByComparingTo("0");
        assertThat(dec(t.get("tipsOutstanding"))).isEqualByComparingTo("8000");
        assertThat(dec(t.get("tipsByMethod").get("cash"))).isEqualByComparingTo("5000");
        assertThat(dec(t.get("tipsByMethod").get("card"))).isEqualByComparingTo("3000");
        assertThat(dec(t.get("salesTotal"))).isEqualByComparingTo("236000");
        JsonNode summary = ok(200, "GET", "/pos/tips?cashSessionId=" + sessionId, null);
        assertThat(dec(summary.get("collected"))).isEqualByComparingTo("8000");
    }

    @Test
    @Order(4)
    @DisplayName("same Idempotency-Key replayed: one sale, one tip, one drawer movement")
    void replayPostsOnce() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = checkoutBody("cash", Map.of("amount", 2000, "method", "cash"), null);
        JsonNode first = checkout(body, key);
        BigDecimal afterFirst = expected();
        Res again = keyed("POST", "/pos/checkout", body, key);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(200);
        assertThat(again.body().get("invoiceId").asString()).isEqualTo(first.get("invoiceId").asString());
        assertThat(tipRows(first.get("invoiceId").asString())).hasSize(1);
        assertThat(expected()).isEqualByComparingTo(afterFirst);
    }

    @Test
    @Order(5)
    @DisplayName("invalid tips are refused before any money moves")
    void refusals() {
        Res bad = keyed("POST", "/pos/checkout", checkoutBody("cash", Map.of("amount", 1000, "method", "cheque"),
                null), UUID.randomUUID().toString());
        assertThat(bad.status()).isEqualTo(400);
        Res credit = keyed("POST", "/pos/checkout", new LinkedHashMap<>(Map.of("cashSessionId", sessionId,
                "orderType", "takeaway", "settleMode", "credit", "lines", List.of(Map.of("productId", productId,
                        "description", "Burger", "quantity", 1, "unitPrice", 50000, "taxId", vatId)),
                "tip", Map.of("amount", 1000, "method", "cash"))), UUID.randomUUID().toString());
        assertThat(credit.status()).isEqualTo(400);
        assertThat(credit.body().get("message").asString()).isEqualTo("A tip is taken with a payment, not on credit");
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("tips", false)));
        try {
            Res off = keyed("POST", "/pos/checkout", checkoutBody("cash", Map.of("amount", 1000, "method", "cash"),
                    null), UUID.randomUUID().toString());
            assertThat(off.status()).isEqualTo(400);
            assertThat(off.body().get("message").asString()).isEqualTo("Tips are not enabled at this point of sale");
        } finally {
            ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of()));
        }
    }

    @Test
    @Order(6)
    @DisplayName("pay out tips: Dr Tips Payable / Cr drawer, expected cash drops, never more than the shift's tips")
    void payout() {
        BigDecimal before = expected();
        JsonNode out = money(200, "POST", "/pos/tips/payout", Map.of("cashSessionId", sessionId, "amount", 6000,
                "reason", "Tips to floor staff"));
        String movementId = out.get("cashMovementId").asString();
        assertThat(credited("cash_movement", movementId, "2190")).isEqualByComparingTo("-6000");
        assertThat(imbalance("cash_movement", movementId)).isEqualByComparingTo("0");
        assertThat(before.subtract(expected())).isEqualByComparingTo("6000");
        assertThat(dec(out.get("outstanding"))).isEqualByComparingTo("4000");
        Res tooMuch = keyed("POST", "/pos/tips/payout", Map.of("cashSessionId", sessionId, "amount", 4000.01),
                UUID.randomUUID().toString());
        assertThat(tooMuch.status()).isEqualTo(400);
        assertThat(tooMuch.body().get("message").asString())
                .isEqualTo("Tips paid out cannot exceed the tips payable for this shift (4000)");
        JsonNode x = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + sessionId, null);
        assertThat(dec(x.get("totals").get("tipsPaidOut"))).isEqualByComparingTo("6000");
        assertThat(dec(x.get("totals").get("tipsOutstanding"))).isEqualByComparingTo("4000");
    }

    @Test
    @Order(7)
    @DisplayName("W8 drill: a manager (cash_session:cash_out) pays out the tips of a cashier's own shift at close")
    void managerPaysOutCashierShift() {
        String cashier = tokenHolding("cash_session:open", "cash_session:read", "pos:read", "pos:checkout");
        String till = ok(201, "POST", "/cash-registers", Map.of("code", "TIPC-" + sfx, "name", "Cashier till " + sfx))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", till, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + cashier, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        String shift = opened.body().get("id").asString();
        try {
            Map<String, Object> body = checkoutBody("cash", Map.of("amount", 2000, "method", "cash"), 120000);
            body.put("cashSessionId", shift);
            Res sale = call("POST", "/pos/checkout", body, Map.of("Authorization", "Bearer " + cashier,
                    "Idempotency-Key", UUID.randomUUID().toString()));
            assertThat(sale.status()).as(sale.raw().body()).isEqualTo(200);
            orders.add(sale.body().get("orderId").asString());
            // the admin holds cash_session:cash_out but is not the shift's cashier (shared drawer off)
            JsonNode out = money(200, "POST", "/pos/tips/payout", Map.of("cashSessionId", shift, "amount", 2000));
            assertThat(dec(out.get("outstanding"))).isEqualByComparingTo("0");
            assertThat(credited("cash_movement", out.get("cashMovementId").asString(), "2190"))
                    .isEqualByComparingTo("-2000");
        } finally {
            forceCloseSessions(List.of(till));
        }
    }

    @Test
    @Order(7)
    @DisplayName("pay-out needs cash_session:cash_out (403); another organisation sees no shift (404)")
    void permissionAndTenancy() {
        String cashier = tokenHolding("cash_session:open", "cash_session:read", "pos:read");
        Res denied = call("POST", "/pos/tips/payout", Map.of("cashSessionId", sessionId, "amount", 1),
                Map.of("Authorization", "Bearer " + cashier, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.body().get("message").asString())
                .isEqualTo("Missing required permission(s): cash_session:cash_out");
        Res other = call("POST", "/pos/tips/payout", Map.of("cashSessionId", sessionId, "amount", 1),
                Map.of("Authorization", "Bearer " + otherToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(other.status()).isEqualTo(404);
        assertThat(call("GET", "/pos/tips?cashSessionId=" + sessionId, null, otherToken).status()).isEqualTo(404);
        long visible = jdbc.sql("SELECT count(*) FROM \"PosTip\" WHERE \"organizationId\" = ?").param(otherOrg)
                .query(Long.class).single();
        assertThat(visible).isZero();
    }

    @Test
    @Order(7)
    @DisplayName("Wave C: reverse a tip — card mirrors its entry, cash leaves the drawer; once only; not after pay-out")
    void reverseTip() {
        String till = ok(201, "POST", "/cash-registers", Map.of("code", "TIPR-" + sfx, "name", "Reverse till " + sfx))
                .get("id").asString();
        String shift = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", till, "openingFloat", 0))
                .get("id").asString();
        try {
            Map<String, Object> card = checkoutBody("card", Map.of("amount", 3000, "method", "card", "accountId",
                    cardAccount()), null);
            card.put("cashSessionId", shift);
            String cardInv = checkout(card, UUID.randomUUID().toString()).get("invoiceId").asString();
            Map<String, Object> cash = checkoutBody("cash", Map.of("amount", 2000, "method", "cash"), 120000);
            cash.put("cashSessionId", shift);
            String cashInv = checkout(cash, UUID.randomUUID().toString()).get("invoiceId").asString();
            Map<String, Object> cardTip = tipRows(cardInv).getFirst();
            Map<String, Object> cashTip = tipRows(cashInv).getFirst();

            JsonNode r1 = money(200, "POST", "/pos/tips/" + cardTip.get("id") + "/reverse", Map.of("reason", "Charge-back"));
            assertThat(dec(r1.get("collected"))).isEqualByComparingTo("2000");
            String status = jdbc.sql("SELECT status::text FROM \"JournalEntry\" WHERE id = ?")
                    .param(cardTip.get("journalEntryId")).query(String.class).single();
            assertThat(status).isEqualTo("reversed");
            Res twice = keyed("POST", "/pos/tips/" + cardTip.get("id") + "/reverse", Map.of(),
                    UUID.randomUUID().toString());
            assertThat(twice.status()).isEqualTo(400);
            assertThat(twice.body().get("message").asString()).isEqualTo("This tip is already reversed");

            BigDecimal drawer = new BigDecimal(ok(200, "GET", "/cash-sessions/" + shift + "/expected", null)
                    .get("expectedCash").asString());
            JsonNode r2 = money(200, "POST", "/pos/tips/" + cashTip.get("id") + "/reverse", Map.of());
            assertThat(dec(r2.get("outstanding"))).isEqualByComparingTo("0");
            BigDecimal after = new BigDecimal(ok(200, "GET", "/cash-sessions/" + shift + "/expected", null)
                    .get("expectedCash").asString());
            assertThat(drawer.subtract(after)).isEqualByComparingTo("2000");
            BigDecimal payable = jdbc.sql("SELECT coalesce(sum(l.credit - l.debit), 0) FROM \"JournalLine\" l JOIN"
                    + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" JOIN \"Account\" a ON a.id = l.\"accountId\""
                    + " WHERE a.code = '2190' AND (e.id IN (?, ?) OR e.\"reversalOfId\" = ? OR e.\"sourceId\" IN"
                    + " (SELECT \"cashMovementId\" FROM \"PosTip\" WHERE \"cashSessionId\" = ?))")
                    .params(cardTip.get("journalEntryId"), "-", cardTip.get("journalEntryId"), shift)
                    .query(BigDecimal.class).single();
            assertThat(payable).isEqualByComparingTo("0");
            Res noKey = call("POST", "/pos/tips/" + cashTip.get("id") + "/reverse", Map.of(), adminToken);
            assertThat(noKey.status()).isEqualTo(400);
            Res other = call("POST", "/pos/tips/" + cashTip.get("id") + "/reverse", Map.of(),
                    Map.of("Authorization", "Bearer " + otherToken, "Idempotency-Key", UUID.randomUUID().toString()));
            assertThat(other.status()).isEqualTo(404);
        } finally {
            forceCloseSessions(List.of(till));
        }
    }

    @Test
    @Order(7)
    @DisplayName("Wave D (S3): a bill refunded in full or voided gives its tip back (card: entry reversed; cash: out of"
            + " the drawer); a partial refund leaves the tip; a tip already paid to staff stays and is listed")
    void fullRefundReversesTheTip() {
        String till = ok(201, "POST", "/cash-registers", Map.of("code", "TIPF-" + sfx, "name", "Refund till " + sfx))
                .get("id").asString();
        String shift = money(200, "POST", "/cash-sessions/open", Map.of("cashRegisterId", till, "openingFloat", 0))
                .get("id").asString();
        String adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        ok(201, "POST", "/pos/override/pin", Map.of("pin", "4321"));
        try {
            // card bill with a card tip, refunded in full: the tip's entry is reversed with it
            Map<String, Object> card = checkoutBody("card", Map.of("amount", 3000, "method", "card", "accountId",
                    cardAccount()), null);
            card.put("cashSessionId", shift);
            String cardInv = checkout(card, UUID.randomUUID().toString()).get("invoiceId").asString();
            Map<String, Object> cardTip = tipRows(cardInv).getFirst();
            JsonNode full = money(200, "POST", "/pos/invoices/" + cardInv + "/refund", refund(adminId, shift, null));
            assertThat(full.get("status").asString()).isEqualTo("refunded");
            assertThat(full.get("tips").get("reversed")).hasSize(1);
            assertThat(dec(full.get("tips").get("reversed").get(0).get("amount"))).isEqualByComparingTo("3000");
            assertThat(full.get("tips").get("notReversed")).isEmpty();
            assertThat(jdbc.sql("SELECT status::text FROM \"JournalEntry\" WHERE id = ?")
                    .param(cardTip.get("journalEntryId")).query(String.class).single()).isEqualTo("reversed");
            assertThat(tipRows(cardInv)).extracting(r -> r.get("kind")).containsExactlyInAnyOrder("tip", "reversal");
            assertThat(dec(ok(200, "GET", "/pos/tips?cashSessionId=" + shift, null).get("outstanding")))
                    .as("nothing is owed to staff for a refunded bill").isEqualByComparingTo("0");

            // a void is a refund of the whole bill: its tip goes back the same way
            Map<String, Object> toVoid = checkoutBody("card", Map.of("amount", 1000, "method", "card", "accountId",
                    cardAccount()), null);
            toVoid.put("cashSessionId", shift);
            String voidInv = checkout(toVoid, UUID.randomUUID().toString()).get("invoiceId").asString();
            JsonNode voided = money(200, "POST", "/pos/sales/" + voidInv + "/void", Map.of("reason", "Wrong table",
                    "overrideById", adminId, "overridePin", "4321", "stockDisposition", "no_return", "cashSessionId",
                    shift));
            assertThat(voided.get("status").asString()).isEqualTo("refunded");
            assertThat(voided.get("tips").get("reversed")).hasSize(1);
            assertThat(tipRows(voidInv)).extracting(r -> r.get("kind")).containsExactlyInAnyOrder("tip", "reversal");

            // cash bill with a cash tip: one of two burgers refunded leaves the tip; the rest gives it back in cash
            Map<String, Object> cash = checkoutBody("cash", Map.of("amount", 2000, "method", "cash"), 120000);
            cash.put("cashSessionId", shift);
            String cashInv = checkout(cash, UUID.randomUUID().toString()).get("invoiceId").asString();
            String line = jdbc.sql("SELECT id FROM \"InvoiceItem\" WHERE \"invoiceId\" = ?").param(cashInv)
                    .query(String.class).single();
            JsonNode part = money(200, "POST", "/pos/invoices/" + cashInv + "/refund", refund(adminId, shift,
                    List.of(Map.of("lineId", line, "quantity", 1))));
            assertThat(part.get("status").asString()).isEqualTo("partially_refunded");
            assertThat(part.has("tips")).as("a partial refund leaves the tip").isFalse();
            assertThat(tipRows(cashInv)).hasSize(1);
            BigDecimal drawer = new BigDecimal(ok(200, "GET", "/cash-sessions/" + shift + "/expected", null)
                    .get("expectedCash").asString());
            JsonNode rest = money(200, "POST", "/pos/invoices/" + cashInv + "/refund", refund(adminId, shift,
                    List.of(Map.of("lineId", line, "quantity", 1))));
            assertThat(rest.get("status").asString()).isEqualTo("refunded");
            assertThat(rest.get("tips").get("reversed")).hasSize(1);
            BigDecimal after = new BigDecimal(ok(200, "GET", "/cash-sessions/" + shift + "/expected", null)
                    .get("expectedCash").asString());
            assertThat(drawer.subtract(after)).as("59,000 for the burger and the 2,000 tip left the drawer")
                    .isEqualByComparingTo("61000");

            // the tip was already paid out to staff: the refund goes through, the tip stays and is listed
            Map<String, Object> paid = checkoutBody("cash", Map.of("amount", 1500, "method", "cash"), 119500);
            paid.put("cashSessionId", shift);
            String paidInv = checkout(paid, UUID.randomUUID().toString()).get("invoiceId").asString();
            money(200, "POST", "/pos/tips/payout", Map.of("cashSessionId", shift, "amount", 1500));
            JsonNode kept = money(200, "POST", "/pos/invoices/" + paidInv + "/refund", refund(adminId, shift, null));
            assertThat(kept.get("status").asString()).isEqualTo("refunded");
            assertThat(kept.get("tips").get("reversed")).isEmpty();
            assertThat(kept.get("tips").get("notReversed")).hasSize(1);
            assertThat(kept.get("tips").get("notReversed").get(0).get("reason").asString())
                    .startsWith("Tips already paid out cannot be reversed");
            assertThat(tipRows(paidInv)).hasSize(1);
        } finally {
            forceCloseSessions(List.of(till));
        }
    }

    private static Map<String, Object> refund(String adminId, String shift, List<Map<String, Object>> lines) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Customer complaint", "overrideById", adminId,
                "overridePin", "4321", "stockDisposition", "no_return", "cashSessionId", shift));
        if (lines != null) {
            body.put("lines", lines);
        }
        return body;
    }

    @Test
    @Order(8)
    @DisplayName("Z-report frozen at close shows tips collected and paid out on their own")
    void zReport() {
        releaseHeldOrders(); // earlier suites' unbilled orders block every shift close (org-wide floor rule)
        JsonNode x = ok(200, "GET", "/pos/reports/x-report?cashSessionId=" + sessionId, null);
        BigDecimal expected = dec(x.get("totals").get("expectedCash"));
        Res closed = keyed("POST", "/cash-sessions/close", withUncountedTenders(Map.of("sessionId", sessionId,
                "closingCounted", expected)), UUID.randomUUID().toString());
        assertThat(closed.status()).as(closed.raw().body()).isEqualTo(200);
        JsonNode z = ok(200, "GET", "/pos/reports/z-report?cashSessionId=" + sessionId, null);
        assertThat(dec(z.get("totals").get("tipsCollected"))).isEqualByComparingTo("10000");
        assertThat(dec(z.get("totals").get("tipsPaidOut"))).isEqualByComparingTo("6000");
        assertThat(d(z.get("totals").get("salesTotal").asString())).isEqualByComparingTo("354000");
    }
}
