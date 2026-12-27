package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106 section 21: a supplier of a purchase is paid with cash of another currency out of a register's drawer, and
 * may give change in the company's own cash. Every company here has an open shift with 100 {@code usd} in its drawer,
 * which came in at 4,500 each, and 100,000 of its own cash; the tills give {@code usd} out at 4,600.
 */
class PosTillSupplierPaymentIT extends PosTillCurrencyFixtures {

    private static final String ORDERS = "/procurement/purchase-orders";

    private record Purchase(String id, String number, String supplier) {}

    /** The till with money in both drawers. */
    private Till funded() {
        Till t = till();
        baseSale(t);
        Res in = moneyAs(t.b(), "POST", "/cash-sessions/movement", Map.of("sessionId", t.sessionId(), "movementType",
                "pay_in", "currency", t.usd(), "amount", 100, "reason", "Float", "counterpartAccountId",
                account(t.b().org(), "3100")));
        assertThat(in.status()).as(in.raw().body()).isEqualTo(200);
        holds(t, "100", "450000");
        return t;
    }

    /** Goods worth {@code total} that arrived and are not paid yet; {@code more} goes with the order. */
    private Purchase received(Till t, Object total, Map<String, Object> more) {
        String s = sfx();
        String warehouse = okAs(t.b(), 201, "POST", "/inventory/locations", Map.of("code", "SP-" + s, "name", "Store "
                + s, "type", "warehouse")).get("id").asString();
        String supplier = okAs(t.b(), 201, "POST", "/partners", Map.of("code", "SP-S-" + s, "name", "Supplier " + s,
                "isSupplier", true)).get("id").asString();
        String product = okAs(t.b(), 201, "POST", "/products", Map.of("code", "SP-P-" + s, "name", "Goods " + s,
                "productType", "stockable", "trackInventory", true, "salesPrice", 0, "costPrice", 0)).get("id")
                .asString();
        Map<String, Object> body = new LinkedHashMap<>(Map.of("partnerId", supplier, "warehouseId", warehouse,
                "paymentType", "credit", "lines", List.of(Map.of("productId", product, "description", "Goods",
                        "quantity", 1, "unitPrice", total))));
        body.putAll(more);
        JsonNode order = okAs(t.b(), 201, "POST", ORDERS, body);
        String id = order.get("id").asString();
        Res in = moneyAs(t.b(), "POST", ORDERS + "/" + id + "/receive", Map.of("warehouseId", warehouse, "lines",
                List.of(Map.of("productId", product, "description", "Goods", "quantity", 1))));
        assertThat(in.status()).as(in.raw().body()).isEqualTo(200);
        return new Purchase(id, order.get("orderNumber").asString(), supplier);
    }

    private Purchase received(Till t, Object total) {
        return received(t, total, Map.of());
    }

    /** What a cash payment out of the till's register says; {@code fields} are name, value, name, value … */
    private Map<String, Object> cash(Till t, Object... fields) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("method", "cash", "cashRegisterId", t.registerId()));
        for (int i = 0; i < fields.length; i += 2) {
            body.put((String) fields[i], fields[i + 1]);
        }
        return body;
    }

    private Res pay(Till t, Purchase p, Map<String, Object> body) {
        return moneyAs(t.b(), "POST", ORDERS + "/" + p.id() + "/pay", body);
    }

    private JsonNode paid(Till t, Purchase p, Map<String, Object> body) {
        Res r = pay(t, p, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    private String refused(Till t, Purchase p, Map<String, Object> body) {
        Res r = pay(t, p, body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        JsonNode message = r.body().get("message");
        return message.isArray() ? message.get(0).asString() : message.asString();
    }

    private JsonNode order(Till t, Purchase p) {
        return okAs(t.b(), 200, "GET", ORDERS + "/" + p.id(), null);
    }

    /** The lines of the entry of a payment. */
    private List<Line> entry(Till t, JsonNode payment) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT l.\"accountId\", l.debit, l.credit,"
                        + " l.\"baseDebit\", l.\"baseCredit\", l.\"currencyId\" FROM \"JournalLine\" l JOIN"
                        + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"postingKey\" = ? ORDER BY"
                        + " l.\"lineNumber\"").param("purchase_payment:" + payment.get("id").asString())
                .query((rs, n) -> new Line(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getString(6))).list());
    }

    /** {@code account +debit} or {@code account -credit} in the company's currency, with the amount in another. */
    private List<String> posted(Till t, JsonNode payment) {
        String org = t.b().org();
        Map<String, String> names = Map.of(mapped(org, "accounts_payable"), "supplier", t.usdDrawer(), "usd drawer",
                t.baseDrawer(), "own drawer", mapped(org, "fx_gain"), "gain", mapped(org, "fx_loss"), "loss");
        List<Line> lines = entry(t, payment);
        balanced(lines);
        List<String> out = new ArrayList<>();
        for (Line l : lines) {
            boolean debit = l.baseDebit().signum() > 0;
            String own = plain(debit ? l.baseDebit() : l.baseCredit());
            String given = plain(debit ? l.debit() : l.credit());
            out.add(names.getOrDefault(l.account(), l.account()) + (debit ? " +" : " -") + own
                    + (own.equals(given) ? "" : " (" + given + ")"));
        }
        return out;
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private void holds(Till t, String amount, String value) {
        BigDecimal[] h = held(t, t.usdDrawer());
        assertThat(h[0]).as("in the drawer").isEqualByComparingTo(amount);
        assertThat(h[1]).as("carried at").isEqualByComparingTo(value);
    }

    /** What the drawers of other currencies recorded: type, amount, value. */
    private List<String> usdMoves(Till t) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"movementType\" || ' ' ||"
                        + " trim_scale(amount)::text || ' ' || trim_scale(\"baseAmount\")::text FROM"
                        + " \"CashCurrencyMovement\" WHERE \"cashSessionId\" = ? ORDER BY \"createdAt\", id")
                .param(t.sessionId()).query(String.class).list());
    }

    /** A colleague with these permissions only. */
    private Books colleague(Till t, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                        + " VALUES (?, ?, ?, false, ?, now())")
                .params(role, t.b().org(), "Colleague-" + role, permissions).update();
        String email = "colleague-" + UUID.randomUUID() + "@suppliers.test";
        String id = createUser(t.b().org(), email, "Some@12345", role);
        return new Books(t.b().org(), t.b().code(), login(t.b().code(), email, "Some@12345"), id);
    }

    /** Every check on the shift, on the drawers and on the ledger is content. */
    private void allChecksAgree(Till t) {
        reconciles(t);
        JsonNode drawers = okAs(t.b(), 200, "GET", "/pos/reports/currency-reconciliation", null);
        assertThat(drawers.get("ok").asBoolean()).as(drawers.get("issues").toString()).isTrue();
        List<String> failing = new ArrayList<>();
        okAs(t.b(), 200, "GET", "/reports/accounting/integrity/live", null).get("checks").forEach(c -> {
            if (!c.get("ok").asBoolean()) {
                failing.add(c.toString());
            }
        });
        assertThat(failing).as("checks of the ledger").isEmpty();
    }

    @Test
    @DisplayName("a supplier takes 100 at the tills' rate and gives change in the company's cash: one entry, one line")
    void paysAtTheRateOfTheTills() {
        Till t = funded();
        Purchase p = received(t, 400000);
        JsonNode payment = paid(t, p, cash(t, "amount", 400000, "tenderCurrency", t.usd().toLowerCase(),
                "tenderAmount", 100, "changeAmount", 60000));

        assertThat(posted(t, payment)).containsExactlyInAnyOrder("supplier +400000", "own drawer +60000",
                "usd drawer -450000 (100)", "gain -10000");
        assertThat(entry(t, payment)).filteredOn(l -> l.account().equals(t.usdDrawer())).singleElement()
                .satisfies(l -> assertThat(l.currency()).isEqualTo(t.usd()));
        holds(t, "0", "0");
        assertThat(usdMoves(t)).containsExactly("pay_in 100 450000", "pay_out 100 450000");
        assertThat(baseMoves(t)).containsExactly("sale 100000", "pay_in 60000");

        JsonNode order = order(t, p);
        assertThat(order.get("paymentStatus").asString()).isEqualTo("paid");
        JsonNode listed = order.get("payments").get(0);
        assertThat(new BigDecimal(listed.get("amount").asString())).isEqualByComparingTo("400000");
        assertThat(listed.get("tenderCurrencyId").asString()).isEqualTo(t.usd());
        assertThat(new BigDecimal(listed.get("tenderAmount").asString())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(listed.get("tenderRate").asString())).isEqualByComparingTo("4600");
        assertThat(new BigDecimal(listed.get("changeAmount").asString())).isEqualByComparingTo("60000");
        assertThat(listed.get("accountId").asString()).isEqualTo(t.usdDrawer());
        Map<String, Object> kept = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT p.\"fxAmount\","
                        + " r.rate, r.source, r.\"fromCode\", r.\"toCode\" FROM \"PurchasePayment\" p JOIN"
                        + " \"JournalEntry\" e ON e.\"postingKey\" = 'purchase_payment:' || p.id JOIN"
                        + " \"JournalEntryFxRate\" r ON r.\"journalEntryId\" = e.id WHERE p.id = ?")
                .param(payment.get("id").asString()).query().singleRow());
        assertThat(dec(kept.get("fxAmount"))).as("460,000 for what came in at 450,000").isEqualByComparingTo("10000");
        assertThat(dec(kept.get("rate"))).isEqualByComparingTo("4600");
        assertThat(kept.get("source")).isEqualTo("table");
        assertThat(kept.get("fromCode") + ">" + kept.get("toCode")).isEqualTo(t.usd() + ">" + t.base());

        // the cash book shows what left and what came back as one transaction
        JsonNode book = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/movements", null);
        assertThat(book.get("transactions")).hasSize(3);
        JsonNode line = book.get("transactions").get(2);
        assertThat(line.get("kind").asString()).isEqualTo("pay_out");
        assertThat(line.get("reason").asString()).isEqualTo("Payment PO " + p.number());
        List<String> amounts = new ArrayList<>();
        line.get("amounts").forEach(a -> amounts.add(a.get("currency").asString() + " in " + a.get("in").asString()
                + " out " + a.get("out").asString() + " = " + a.get("balance").asString()));
        assertThat(amounts).containsExactly(t.usd() + " in 0 out 100 = 0", t.base() + " in 60000 out 0 = 160000");
        Map<String, String> drawers = new LinkedHashMap<>();
        book.get("drawers").forEach(d -> drawers.put(d.get("currency").asString(), "in " + d.get("cashIn").asString()
                + " out " + d.get("cashOut").asString() + " expected " + d.get("expected").asString()));
        assertThat(drawers).containsEntry(t.usd(), "in 100 out 100 expected 0")
                .containsEntry(t.base(), "in 60000 out 0 expected 160000");
        allChecksAgree(t);

        Res closed = moneyAs(t.b(), "POST", "/cash-sessions/close", Map.of("sessionId", t.sessionId(), "closingCounted",
                160000, "closingCurrencies", List.of(Map.of("currency", t.usd(), "counted", 0), Map.of("currency",
                        t.ugx(), "counted", 0))));
        assertThat(closed.status()).as("counted to the note, without a reason: " + closed.raw().body()).isEqualTo(200);
        assertThat(closed.body().get("status").asString()).isEqualTo("closed");
        allChecksAgree(t);
    }

    @Test
    @DisplayName("the two sides may agree on another rate near the tills'; the rest is paid in the company's cash")
    void paysAtAnAgreedRate() {
        Till t = funded();
        Purchase p = received(t, 300000);
        // 50 taken as 215,000 (4,300 each), below what they came in at
        JsonNode first = paid(t, p, cash(t, "amount", 215000, "tenderCurrency", t.usd(), "tenderAmount", 50));
        assertThat(posted(t, first)).containsExactlyInAnyOrder("supplier +215000", "usd drawer -225000 (50)",
                "loss +10000");
        holds(t, "50", "225000");
        assertThat(order(t, p).get("paymentStatus").asString()).isEqualTo("partial");
        assertThat(new BigDecimal(order(t, p).get("payments").get(0).get("tenderRate").asString()))
                .isEqualByComparingTo("4300");

        // a zero too many or too few is not a rate
        String far = refused(t, p, cash(t, "amount", 21500, "tenderCurrency", t.usd(), "tenderAmount", 50));
        assertThat(far).contains("430 ", "more than 10% away from the till rate (4600)");
        assertThat(refused(t, p, cash(t, "amount", 85000, "tenderCurrency", t.usd(), "tenderAmount", 5)))
                .contains("make 1 " + t.usd() + " 17000 " + t.base());

        JsonNode rest = paid(t, p, cash(t, "amount", 85000));
        assertThat(posted(t, rest)).containsExactlyInAnyOrder("supplier +85000", "own drawer -85000");
        JsonNode order = order(t, p);
        assertThat(order.get("paymentStatus").asString()).isEqualTo("paid");
        assertThat(order.get("payments")).hasSize(2);
        assertThat(baseMoves(t)).containsExactly("sale 100000", "pay_out 85000");
        allChecksAgree(t);
    }

    @Test
    @DisplayName("a rate the company's policy for outgoing payments does not allow is refused; the tills' rate is not")
    void theCompanyMayFixTheRate() {
        Till t = funded();
        okAs(t.b(), 200, "PUT", "/fx-rate-policies/payment_out", Map.of("allowStatedRate", false));
        Purchase p = received(t, 400000);
        Res agreed = pay(t, p, cash(t, "amount", 225000, "tenderCurrency", t.usd(), "tenderAmount", 50));
        assertThat(agreed.status()).as(agreed.raw().body()).isIn(400, 403);
        holds(t, "100", "450000");
        // the till rate, to the smallest coin
        JsonNode payment = paid(t, p, cash(t, "amount", "229999.996", "tenderCurrency", t.usd(), "tenderAmount", 50));
        assertThat(new BigDecimal(payment.get("tenderRate").asString())).isEqualByComparingTo("4600");
        holds(t, "50", "225000");
    }

    @Test
    @DisplayName("what cannot be paid that way is refused in words, and nothing is written")
    void refusals() {
        Till t = funded();
        Purchase p = received(t, 600000);
        String notEnough = refused(t, p, cash(t, "amount", 552000, "tenderCurrency", t.usd(), "tenderAmount", 120));
        assertThat(notEnough).isEqualTo("The " + t.usd() + " drawer does not contain enough cash for this payment");
        assertThat(refused(t, p, Map.of("method", "mobile_money", "amount", 230000, "tenderCurrency", t.usd(),
                "tenderAmount", 50))).isEqualTo("Only cash from a register can be paid in another currency");
        String other = testCurrency();
        assertThat(refused(t, p, cash(t, "amount", 230000, "tenderCurrency", other, "tenderAmount", 50)))
                .contains("This register has no " + other + " drawer");
        assertThat(refused(t, p, cash(t, "tenderCurrency", t.usd(), "tenderAmount", 50)))
                .isEqualTo("State what the " + t.usd() + " settle on this order in " + t.base() + " (amount)");
        assertThat(refused(t, p, cash(t, "amount", 230000, "tenderCurrency", t.usd())))
                .isEqualTo("State how much " + t.usd() + " was handed over (tenderAmount)");
        assertThat(refused(t, p, cash(t, "amount", 230000, "tenderCurrency", t.usd(), "tenderAmount", 50,
                "exchangeRate", 4600))).contains("leave out exchangeRate");
        assertThat(refused(t, p, cash(t, "amount", 50000, "changeAmount", 1000)))
                .isEqualTo("tenderAmount and changeAmount go with a tenderCurrency other than " + t.base());
        assertThat(refused(t, p, cash(t, "amount", 50000, "tenderCurrency", t.base(), "tenderAmount", 50000)))
                .isEqualTo("tenderAmount and changeAmount go with a tenderCurrency other than " + t.base());
        assertThat(refused(t, p, cash(t, "amount", 600001, "tenderCurrency", t.usd(), "tenderAmount", 100)))
                .contains("exceeds remaining balance");
        assertThat(refused(t, p, cash(t, "amount", 46000, "tenderCurrency", t.usd(), "tenderAmount", "10.005")))
                .isEqualTo(t.usd() + " amounts take at most 2 decimals");
        assertThat(refused(t, p, cash(t, "amount", 46000, "tenderCurrency", t.usd(), "tenderAmount", 0)))
                .isEqualTo("tenderAmount must be a positive number");
        assertThat(refused(t, p, cash(t, "amount", 46000, "tenderCurrency", t.usd(), "tenderAmount", 10,
                "changeAmount", -1))).isEqualTo("changeAmount must not be less than 0");
        Res wrongRegister = pay(t, p, cash(t, "amount", 230000, "tenderCurrency", t.usd(), "tenderAmount", 50,
                "cashRegisterId", UUID.randomUUID().toString()));
        assertThat(wrongRegister.status()).as(wrongRegister.raw().body()).isIn(400, 404);

        assertThat(order(t, p).get("payments")).isEmpty();
        holds(t, "100", "450000");
        assertThat(usdMoves(t)).containsExactly("pay_in 100 450000");
        assertThat(baseMoves(t)).containsExactly("sale 100000");
    }

    @Test
    @DisplayName("an order in that currency is settled by the amount handed over, at what the cash cost")
    void paysAnOrderInThatCurrency() {
        Till t = funded();
        Purchase p = received(t, 60, Map.of("currencyCode", t.usd(), "exchangeRate", 4700));
        assertThat(refused(t, p, cash(t, "amount", 40, "tenderCurrency", t.usd(), "tenderAmount", 50)))
                .contains("amount and tenderAmount are the same");
        assertThat(refused(t, p, cash(t, "amount", 50, "tenderCurrency", t.usd(), "tenderAmount", 50, "changeAmount",
                1000))).contains("without change");
        assertThat(refused(t, p, cash(t, "amount", 10, "tenderCurrency", t.ugx(), "tenderAmount", 10)))
                .isEqualTo("An order in " + t.usd() + " is paid in " + t.usd() + " or in " + t.base());

        JsonNode payment = paid(t, p, cash(t, "amount", 60, "tenderCurrency", t.usd(), "tenderAmount", 60));
        assertThat(posted(t, payment)).containsExactlyInAnyOrder("supplier +282000 (60)", "usd drawer -270000 (60)",
                "gain -12000");
        holds(t, "40", "180000");
        assertThat(order(t, p).get("paymentStatus").asString()).isEqualTo("paid");
        Map<String, Object> kept = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"currencyCode\","
                        + " \"exchangeRate\", \"carryingRate\", \"fxAmount\", \"tenderAmount\", \"changeAmount\" FROM"
                        + " \"PurchasePayment\" WHERE id = ?").param(payment.get("id").asString()).query().singleRow());
        assertThat(kept.get("currencyCode")).isEqualTo(t.usd());
        assertThat(dec(kept.get("exchangeRate"))).isEqualByComparingTo("4500");
        assertThat(dec(kept.get("carryingRate"))).isEqualByComparingTo("4700");
        assertThat(dec(kept.get("fxAmount"))).isEqualByComparingTo("12000");
        assertThat(dec(kept.get("tenderAmount"))).isEqualByComparingTo("60");
        assertThat(dec(kept.get("changeAmount"))).isEqualByComparingTo("0");
        allChecksAgree(t);
    }

    @Test
    @DisplayName("a repeated request pays once; two payments at the same moment never take more than the drawer holds")
    void repeatedAndAtTheSameMoment() {
        Till t = funded();
        Purchase p = received(t, 200000);
        Map<String, Object> body = cash(t, "amount", 184000, "tenderCurrency", t.usd(), "tenderAmount", 40);
        Map<String, String> key = Map.of("Authorization", "Bearer " + t.b().token(), "Idempotency-Key",
                UUID.randomUUID().toString());
        Res once = call("POST", ORDERS + "/" + p.id() + "/pay", body, key);
        assertThat(once.status()).as(once.raw().body()).isEqualTo(200);
        Res again = call("POST", ORDERS + "/" + p.id() + "/pay", body, key);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(200);
        assertThat(again.body().get("id").asString()).isEqualTo(once.body().get("id").asString());
        assertThat(order(t, p).get("payments")).hasSize(1);
        holds(t, "60", "270000");

        List<Purchase> two = List.of(received(t, 184000), received(t, 184000));
        List<Res> both = atOnce(2, i -> pay(t, two.get(i), cash(t, "amount", 184000, "tenderCurrency", t.usd(),
                "tenderAmount", 40)));
        assertThat(both.stream().map(Res::status).sorted().toList()).as(both.get(0).raw().body() + both.get(1).raw()
                .body()).containsExactly(200, 400);
        holds(t, "20", "90000");
        allChecksAgree(t);
    }

    @Test
    @DisplayName("the pay screen is told the currencies of the open shift, and what they hold if the caller may know")
    void currenciesToPayIn() {
        Till t = funded();
        String path = ORDERS + "/payment-currencies?cashRegisterId=" + t.registerId();
        JsonNode told = okAs(t.b(), 200, "GET", path, null);
        assertThat(told.get("cashSessionId").asString()).isEqualTo(t.sessionId());
        assertThat(told.get("baseCurrency").get("currencyCode").asString()).isEqualTo(t.base());
        assertThat(told.get("baseCurrency").get("decimals").asInt()).isEqualTo(2);
        assertThat(new BigDecimal(told.get("baseCurrency").get("holds").asString())).isEqualByComparingTo("100000");
        Map<String, JsonNode> offered = new LinkedHashMap<>();
        told.get("currencies").forEach(c -> offered.put(c.get("currencyCode").asString(), c));
        assertThat(offered.keySet()).containsExactlyInAnyOrder(t.usd(), t.ugx());
        assertThat(new BigDecimal(offered.get(t.usd()).get("rate").asString())).isEqualByComparingTo("4600");
        assertThat(offered.get(t.usd()).get("decimals").asInt()).isEqualTo(2);
        assertThat(new BigDecimal(offered.get(t.usd()).get("holds").asString())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(offered.get(t.ugx()).get("holds").asString())).isEqualByComparingTo("0");

        Books payer = colleague(t, "purchase_order:read", "purchase_order:pay");
        JsonNode less = okAs(payer, 200, "GET", path, null);
        assertThat(less.get("currencies")).hasSize(2);
        assertThat(less.get("currencies").get(0).get("holds").isNull()).as("may not see shifts").isTrue();
        assertThat(less.get("baseCurrency").get("holds").isNull()).isTrue();
        assertThat(as(colleague(t, "purchase_order:read"), "GET", path, null).status()).isEqualTo(403);

        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        Books cashier = colleague(t, "purchase_order:read", "purchase_order:pay", "cash_session:read");
        JsonNode blind = okAs(cashier, 200, "GET", path, null);
        blind.get("currencies").forEach(c -> assertThat(c.get("holds").isNull()).as("counted blind").isTrue());
        assertThat(blind.get("baseCurrency").get("holds").isNull()).isTrue();

        String idle = okAs(t.b(), 201, "POST", "/cash-registers", Map.of("code", "ID-" + sfx(), "name", "Idle"))
                .get("id").asString();
        JsonNode none = okAs(t.b(), 200, "GET", ORDERS + "/payment-currencies?cashRegisterId=" + idle, null);
        assertThat(none.get("cashSessionId").isNull()).isTrue();
        assertThat(none.get("currencies")).isEmpty();
    }
}
