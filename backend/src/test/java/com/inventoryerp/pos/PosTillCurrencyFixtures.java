package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.TillCurrencySwitch;
import com.inventoryerp.accounting.support.AccountingFixtures;
import com.inventoryerp.pos.application.PosInvoiceService;
import com.inventoryerp.pos.application.PosService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S106: what the till-currency tests share. {@link #till()} makes a company whose till takes two other currencies:
 * {@code usd} (buy 4,500, sell 4,600, whole notes) and {@code ugx} (buy 1.2, sell 1.25), with an open shift on a
 * register that has a drawer for each.
 */
public abstract class PosTillCurrencyFixtures extends AccountingFixtures {

    static final String PIN = "4321";

    @Autowired
    TillCurrencySwitch gate;

    @Autowired
    PosService pos;

    @Autowired
    PosInvoiceService billing;

    record Till(Books b, String base, String usd, String ugx, String usdDrawer, String ugxDrawer, String baseDrawer,
            String registerId, String sessionId, String productId, String customerId) {}

    record Line(String account, BigDecimal debit, BigDecimal credit, BigDecimal baseDebit, BigDecimal baseCredit,
            String currency) {}

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    String cashAccount(Books b, String type, String ccy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "19" + sfx());
        body.put("name", "Till " + type + " " + sfx());
        body.put("accountType", type);
        if (ccy != null) {
            body.put("currencyId", ccy);
        }
        Res r = moneyAs(b, "POST", "/accounts/cash-flow", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body().get("id").asString();
    }

    record Manager(String id, String pin) {}

    /** A second person of the company who may approve (the cashier of a shift cannot approve its own cash-outs). */
    Manager manager(Books b, String pin) {
        String role = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT r.id FROM \"Role\" r JOIN \"_UserRoles\" ur"
                + " ON ur.\"A\" = r.id WHERE ur.\"B\" = ? LIMIT 1").param(b.ownerId()).query(String.class).single());
        String email = "mgr-" + sfx() + "@" + b.code() + ".test";
        String id = createUser(b.org(), email, "Mgr@12345", role);
        assertThat(call("POST", "/pos/override/pin", Map.of("pin", pin), login(b.code(), email, "Mgr@12345")).status())
                .isEqualTo(201);
        return new Manager(id, pin);
    }

    /** Enters a rate, confirmed: the tests move rates further than a day does (TillRateIT has the warning). */
    void tillRate(Books b, String ccy, String buy, String sell) {
        okAs(b, 201, "POST", "/pos/till-rates", Map.of("currencyCode", ccy, "buyRate", new BigDecimal(buy), "sellRate",
                new BigDecimal(sell), "reason", "Rate of the day", "confirmLargeChange", true));
    }

    /** A company whose till takes two other currencies, with an open shift on a register that has a drawer for each. */
    Till till() {
        return till(Instant.now());
    }

    /** The same with a shift that was opened then. */
    Till till(Instant openedAt) {
        return till(freshBooks(), openedAt);
    }

    Till till(Books b, Instant openedAt) {
        booksFrom(b, LocalDate.now().minusDays(1));
        String usd = testCurrency();
        String ugx = testCurrency();
        okAs(b, 200, "PUT", "/pos/till-rates/policy", Map.of("requireApproval", false));
        okAs(b, 200, "PUT", "/pos/till-currencies/" + usd, Map.of());
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ugx, Map.of());
        tillRate(b, usd, "4500", "4600");
        tillRate(b, ugx, "1.2", "1.25");
        List<Map<String, Object>> notes = new ArrayList<>();
        for (int face : new int[] {1, 5, 10, 20, 50, 100}) {
            notes.add(Map.of("faceValue", face));
        }
        okAs(b, 200, "PUT", "/pos/denominations/" + usd, Map.of("denominations", notes));
        String s = sfx();
        String registerId = okAs(b, 201, "POST", "/cash-registers", Map.of("code", "MC-" + s, "name", "MC till " + s))
                .get("id").asString();
        String usdDrawer = cashAccount(b, "cash", usd);
        String ugxDrawer = cashAccount(b, "cash", ugx);
        okAs(b, 200, "PUT", "/pos/till-currencies/" + usd + "/drawers/" + registerId, Map.of("accountId", usdDrawer));
        okAs(b, 200, "PUT", "/pos/till-currencies/" + ugx + "/drawers/" + registerId, Map.of("accountId", ugxDrawer));
        String productId = okAs(b, 201, "POST", "/products", Map.of("code", "MC-SVC-" + s, "name", "Meal " + s,
                "productType", "service", "salesPrice", 100000, "costPrice", 0)).get("id").asString();
        String customerId = okAs(b, 201, "POST", "/partners", Map.of("code", "MC-C-" + s, "name", "Guest " + s,
                "isCustomer", true)).get("id").asString();
        Res opened = moneyAs(b, "POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0,
                "occurredAt", openedAt.toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        String sessionId = opened.body().get("id").asString();
        String baseDrawer = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT coalesce(s.\"drawerAccountId\","
                + " r.\"defaultAccountId\") FROM \"CashSession\" s JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                + " WHERE s.id = ?").param(sessionId).query(String.class).single());
        okAs(b, 201, "POST", "/pos/override/pin", Map.of("pin", PIN));
        return new Till(b, baseCurrency(b.org()), usd, ugx, usdDrawer, ugxDrawer, baseDrawer, registerId, sessionId,
                productId, customerId);
    }

    /** The rate row the till shows for {@code ccy}: {@code buy} or {@code sell}. */
    String rateId(Till t, String ccy, String side) {
        for (JsonNode c : okAs(t.b(), 200, "GET", "/pos/till-currencies?cashRegisterId=" + t.registerId(), null)
                .get("currencies")) {
            if (ccy.equals(c.get("currencyCode").asString())) {
                return c.get(side).get("rateId").asString();
            }
        }
        throw new AssertionError(ccy + " is not offered to the till");
    }

    Map<String, Object> tender(String method, Object amount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("method", method);
        m.put("amount", amount);
        return m;
    }

    Map<String, Object> tender(Till t, String ccy, Object amount, Object tenderAmount) {
        Map<String, Object> m = tender("cash", amount);
        m.put("tenderAmount", tenderAmount);
        if (ccy != null) {
            m.put("tenderCurrency", ccy);
            m.put("rateId", rateId(t, ccy, "buy"));
        }
        return m;
    }

    /** A payment on a table, a saved order or a bill. */
    @SafeVarargs
    final Map<String, Object> paid(Till t, Map<String, Object>... tenders) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cashSessionId", t.sessionId());
        body.put("tenders", List.of(tenders));
        return body;
    }

    Map<String, Object> leg(Till t, String ccy, Object amount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("currency", ccy);
        m.put("amount", amount);
        if (!ccy.equals(t.base())) {
            m.put("rateId", rateId(t, ccy, "sell"));
        }
        return m;
    }

    Map<String, Object> sale(Till t, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("partnerId", t.customerId());
        body.put("cashSessionId", t.sessionId());
        body.put("lines", List.of(Map.of("productId", t.productId(), "description", "Meal", "quantity", 1, "unitPrice",
                100000)));
        body.put("tenders", tenders);
        if (change != null) {
            body.put("change", change);
        }
        return body;
    }

    JsonNode checkout(Till t, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", sale(t, tenders, change));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    String refused(Till t, int status, List<Map<String, Object>> tenders, List<Map<String, Object>> change) {
        Res r = moneyAs(t.b(), "POST", "/pos/checkout", sale(t, tenders, change));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        return r.raw().body();
    }

    /** A plain sale for cash in the company's currency: puts 100,000 in the drawer. */
    void baseSale(Till t) {
        checkout(t, List.of(tender("cash", 100000)), null);
    }

    List<Line> journal(Till t, String paymentId) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT l.\"accountId\", l.debit, l.credit,"
                        + " l.\"baseDebit\", l.\"baseCredit\", l.\"currencyId\" FROM \"JournalLine\" l JOIN \"Payment\" p"
                        + " ON p.\"journalEntryId\" = l.\"journalEntryId\" WHERE p.id = ? ORDER BY l.\"lineNumber\"")
                .param(paymentId).query((rs, n) -> new Line(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                        rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getString(6))).list());
    }

    /** The one line of {@code lines} on {@code account} with a debit ({@code debit} true) or a credit. */
    static Line on(List<Line> lines, String account, boolean debit) {
        List<Line> hit = lines.stream().filter(l -> l.account().equals(account)
                && (debit ? l.baseDebit().signum() > 0 : l.baseCredit().signum() > 0)).toList();
        assertThat(hit).as("lines on " + account + " in " + lines).hasSize(1);
        return hit.getFirst();
    }

    static void balanced(List<Line> lines) {
        BigDecimal dr = lines.stream().map(Line::baseDebit).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal cr = lines.stream().map(Line::baseCredit).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dr).as("debits = credits in " + lines).isEqualByComparingTo(cr);
    }

    Map<String, Object> payment(Till t, String paymentId) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT amount, \"accountId\","
                + " \"paymentMethod\"::text AS method, \"tenderCurrencyId\", \"tenderAmount\", \"tenderRate\","
                + " \"tenderRateId\", \"tenderRefundedAmount\", \"tenderRateReview\", \"fxAmount\" FROM \"Payment\""
                + " WHERE id = ?").param(paymentId).query().singleRow());
    }

    /** The payment of {@code result} taken in {@code ccy} ({@code null}: the one in the company's currency). */
    String paymentIn(Till t, JsonNode result, String ccy) {
        for (JsonNode id : result.get("paymentIds")) {
            Object held = payment(t, id.asString()).get("tenderCurrencyId");
            if (ccy == null ? held == null : ccy.equals(held)) {
                return id.asString();
            }
        }
        throw new AssertionError("no payment in " + ccy);
    }

    List<String> baseMoves(Till t) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"movementType\"::text || ' ' ||"
                        + " trim_scale(amount)::text FROM \"CashMovement\" WHERE \"cashSessionId\" = ? ORDER BY"
                        + " \"createdAt\", id").param(t.sessionId()).query(String.class).list());
    }

    List<String> currencyMoves(Till t, String paymentId) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"movementType\" || ' ' ||"
                        + " \"currencyCode\" || ' ' || trim_scale(amount)::text || ' ' || trim_scale(\"baseAmount\")::text"
                        + " FROM \"CashCurrencyMovement\" WHERE \"paymentId\" = ? ORDER BY \"movementType\" DESC")
                .param(paymentId).query(String.class).list());
    }

    /** What the ledger holds on a drawer of another currency: amount in the currency and its carrying value. */
    BigDecimal[] held(Till t, String account) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT coalesce(sum(l.debit - l.credit), 0),"
                        + " coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                        + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"accountId\" = ? AND"
                        + " e.status::text IN ('posted', 'reversed')").param(account)
                .query((rs, n) -> new BigDecimal[] {rs.getBigDecimal(1), rs.getBigDecimal(2)}).single());
    }

    void reconciles(Till t) {
        JsonNode rec = okAs(t.b(), 200, "GET", "/cash-sessions/" + t.sessionId() + "/reconciliation", null);
        assertThat(rec.get("issues")).as("the shift reconciles: " + rec.get("issues")).isEmpty();
    }

    /** The goods of a sale are booked after it: on a busy machine a shift may be closed and reviewed before that. */
    void goodsAreBooked(Till t) {
        // the company of a till has no warehouse yet, and without one no sale is deducted from the stock
        okAs(t.b(), 201, "POST", "/inventory/locations", Map.of("code", "MC-WH-" + sfx(), "name", "Shelf", "type",
                "warehouse"));
        Instant until = Instant.now().plusSeconds(60);
        List<String> open;
        while (!(open = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT id FROM \"StockPostingJob\" WHERE"
                + " \"organizationId\" = ? AND status <> 'done'").param(t.b().org()).query(String.class).list())).isEmpty()
                && Instant.now().isBefore(until)) {
            for (String job : open) {
                inTenant(t.b().org(), t.b().ownerId(), () -> {
                    billing.processStockPostingJob(job); // left alone while another runner has it
                    return null;
                });
            }
        }
        assertThat(open).as("stock jobs still open").isEmpty();
    }

    JsonNode refund(Till t, String invoiceId, String policy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reason", "Guest left");
        body.put("overrideById", t.b().ownerId());
        body.put("overridePin", PIN);
        body.put("stockDisposition", "no_return");
        body.put("cashSessionId", t.sessionId());
        if (policy != null) {
            body.put("refundPolicy", policy);
        }
        Res r = moneyAs(t.b(), "POST", "/pos/invoices/" + invoiceId + "/refund", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    void allowAllRefundPolicies(Till t) {
        okAs(t.b(), 200, "PATCH", "/pos/settings", Map.of("multiCurrency", Map.of("refundPolicies",
                List.of("base_original", "tender_original", "tender_current"))));
    }

    static BigDecimal dec(Object v) {
        return (BigDecimal) v;
    }
}
