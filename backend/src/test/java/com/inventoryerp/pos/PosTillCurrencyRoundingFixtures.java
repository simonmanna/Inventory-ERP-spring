package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 and cash rounding together: a till that takes other currencies in a company that rounds its own cash, and
 * the checks every such test ends with (drawer, shift and ledger agree, and the shift closes without a difference).
 */
abstract class PosTillCurrencyRoundingFixtures extends PosTillCurrencyFixtures {

    /** Shillings are rounded to {@code increment}; the till takes USD at {@code buy} and gives them at {@code sell}. */
    Till rounded(int increment, String mode, String appliesTo, String buy, String sell) {
        return rounded(till(), increment, mode, appliesTo, buy, sell);
    }

    Till rounded(Till t, int increment, String mode, String appliesTo, String buy, String sell) {
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("retail", Map.of("cashRounding", Map.of("increment",
                increment, "mode", mode, "appliesTo", appliesTo))));
        tillRate(t.b(), t.usd(), buy, sell);
        return t;
    }

    Till nearest100(String buy, String sell) {
        return rounded(100, "nearest", "cash", buy, sell);
    }

    Map<String, Object> bill(Till t, int price, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        String productId = okAs(t.b(), 201, "POST", "/products", Map.of("code", "RND-" + sfx(), "name",
                "Bottle " + price, "productType", "service", "salesPrice", price, "costPrice", 0)).get("id").asString();
        Map<String, Object> body = sale(t, tenders, change);
        body.put("lines", List.of(Map.of("productId", productId, "description", "Bottle", "quantity", 1, "unitPrice",
                price)));
        return body;
    }

    JsonNode sold(Till t, int price, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", bill(t, price, tenders, change));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    String wallet(Till t) {
        return cashAccount(t.b(), "mobile_money", null);
    }

    Map<String, Object> mobile(String account, Object amount) {
        Map<String, Object> m = tender("mobile_money", amount);
        m.put("accountId", account);
        m.put("reference", "T-" + UUID.randomUUID());
        return m;
    }

    BigDecimal total(Till t, JsonNode sale) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE"
                + " id = ? AND \"amountResidual\" = 0").param(sale.get("invoiceId").asString())
                .query(BigDecimal.class).single());
    }

    /** What the bill itself was rounded by; null without a rounding line. */
    BigDecimal billRounding(Till t, JsonNode sale) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT total FROM \"InvoiceItem\" WHERE"
                + " \"invoiceId\" = ? AND \"lineKind\" = 'rounding'").param(sale.get("invoiceId").asString())
                .query(BigDecimal.class).optional().orElse(null));
    }

    String roundingAccount(Till t) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"Account\" WHERE"
                + " \"organizationId\" = ? AND code = 'ROUNDING'").param(t.b().org()).query(String.class).single());
    }

    /** What the drawer of the company's currency should hold, which is what its journal lines add up to. */
    BigDecimal drawerHolds(Till t) {
        BigDecimal ledger = held(t, t.baseDrawer())[1];
        BigDecimal moves = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce(sum(CASE WHEN"
                + " \"movementType\"::text IN ('sale', 'pay_in') THEN amount ELSE -amount END), 0) FROM"
                + " \"CashMovement\" WHERE \"cashSessionId\" = ?").param(t.sessionId())
                .query(BigDecimal.class).single());
        assertThat(moves).as("drawer = ledger").isEqualByComparingTo(ledger);
        return ledger;
    }

    /** The shift reconciles, the drawers of other currencies tie, and the POS agrees with the ledger per tender. */
    void everythingTies(Till t) {
        reconciles(t);
        JsonNode currencies = okAs(t.b(), 200, "GET", "/pos/reports/currency-reconciliation", null);
        assertThat(currencies.get("ok").asBoolean()).as(currencies.toString()).isTrue();
        JsonNode ledger = okAs(t.b(), 200, "GET", "/reports/accounting/pos-gl-reconciliation", null);
        assertThat(ledger.get("tenders").get("balanced").asBoolean()).as(ledger.toString()).isTrue();
        assertThat(ledger.get("balanced").asBoolean()).as(ledger.toString()).isTrue();
    }

    /** Closes the shift with exactly what it should hold: no difference in any currency. */
    void closes(Till t) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", t.sessionId());
        body.put("closingCounted", drawerHolds(t));
        List<Map<String, Object>> counts = new ArrayList<>();
        for (String[] d : new String[][] {{t.usd(), t.usdDrawer()}, {t.ugx(), t.ugxDrawer()}}) {
            counts.add(Map.of("currency", d[0], "counted", held(t, d[1])[0]));
        }
        body.put("closingCurrencies", counts);
        body.put("closingAccounts", otherAccounts(t));
        Res r = moneyAs(t.b(), "POST", "/cash-sessions/close", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        assertThat(inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"closingDifference\" FROM"
                + " \"CashSession\" WHERE id = ? AND status::text = 'closed'").param(t.sessionId())
                .query(BigDecimal.class).single())).isEqualByComparingTo("0");
    }

    /** What the shift took into its wallets: their statement. An account in another currency is not counted here. */
    Map<String, Object> otherAccounts(Till t) {
        Map<String, Object> out = new LinkedHashMap<>();
        inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"accountId\", sum(CASE WHEN direction::text ="
                + " 'inbound' THEN amount ELSE -amount END) FROM \"Payment\" WHERE \"cashSessionId\" = ? AND"
                + " \"paymentMethod\"::text <> 'cash' AND \"tenderCurrencyId\" IS NULL GROUP BY 1").param(t.sessionId())
                .query((rs, n) -> out.put(rs.getString(1), rs.getBigDecimal(2))).list());
        return out;
    }

    static BigDecimal of(JsonNode n) {
        return new BigDecimal(n.asString());
    }
}
