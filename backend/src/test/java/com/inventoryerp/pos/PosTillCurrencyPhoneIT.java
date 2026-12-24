package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures.JeLine;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ADR-S106 on the Android till, over the wire in both directions. Two files in {@code contract-tests/sync-protocol/
 * till-currency} hold the two sides together: {@code pull.json}, what the server sends a phone about other currencies
 * and cash rounding (kept current here), and {@code android.json}, the day a phone then records with exactly that
 * (Android {@code TillCurrencyGoldenTest}: float, sales, change, pay-out, refunds and the count of every drawer). The
 * second test replays that day: the server must book each bill at the phone's total and close the shift without a
 * difference in any currency.
 *
 * <p>A file that is missing is written; {@code UPDATE_GOLDEN=1} writes it again.
 */
class PosTillCurrencyPhoneIT extends PosTillCurrencyRoundingFixtures {

    static final Path DIR = Path.of("../contract-tests/sync-protocol/till-currency");
    static final Pattern CLIENT_ID = Pattern.compile("\"\\$(\\w+)\"");
    static final Pattern TIME = Pattern.compile("\\{\\{t(\\d+)}}");
    static final Pattern SINCE = Pattern.compile("(\"inForceSince\"\\s*:\\s*)\"[^\"]+\"");

    final JsonMapper json = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    /** A company with one phone. {@code names}: every id of it the two files name, by its placeholder. */
    record Shop(Till t, String deviceToken, Map<String, String> names) {}

    String account(Books b, String code, String name, String type, String ccy) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("code", code, "name", name, "accountType", type));
        if (ccy != null) {
            body.put("currencyId", ccy);
        }
        return okAs(b, 201, "POST", "/accounts/cash-flow", body).get("id").asString();
    }

    String tile(Books b, String code, String label, String kind, String accountId) {
        return okAs(b, 201, "POST", "/accounts/pos-payment-methods", Map.of("code", code, "label", label, "kind", kind,
                "accountId", accountId, "trackInShift", true)).get("id").asString();
    }

    String product(Books b, String code, int price) {
        return okAs(b, 201, "POST", "/products", Map.of("code", code, "name", "Bottle " + price, "productType", "service",
                "salesPrice", price, "costPrice", 0)).get("id").asString();
    }

    /**
     * A strong currency at 3,900 / 3,950 (as dollars) and a weak one at 0.60 / 0.62 (as South Sudanese pounds) next to a
     * company currency that rounds its cash to 100; a register with a drawer for each and no shift yet, 200 of the strong
     * one in the safe, a wallet, and a bank account held in the strong one.
     */
    Shop shop() {
        Till first = nearest100("3900", "3950");
        Books b = first.b();
        tillRate(b, first.ugx(), "0.6", "0.62");
        closes(first); // the shift of the fixture: the phone opens its own, on a register of its own
        okAs(b, 200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("tips", true)));
        Map<String, String> n = new LinkedHashMap<>();
        n.put("strong", first.usd());
        n.put("weak", first.ugx());
        n.put("registerId", okAs(b, 201, "POST", "/cash-registers", Map.of("code", "PHONE", "name", "Phone till"))
                .get("id").asString());
        n.put("strongDrawer", account(b, "1951", "Strong drawer", "cash", first.usd()));
        n.put("weakDrawer", account(b, "1952", "Weak drawer", "cash", first.ugx()));
        n.put("strongSafe", account(b, "1953", "Strong safe", "cash", first.usd()));
        n.put("wallet", account(b, "1954", "Wallet", "mobile_money", null));
        n.put("strongBank", account(b, "1955", "Strong bank", "bank", first.usd()));
        n.put("equity", account(b.org(), "3100"));
        n.put("shortOver", mapped(b.org(), "cash_short_over"));
        okAs(b, 200, "PUT", "/pos/till-currencies/" + first.usd() + "/drawers/" + n.get("registerId"),
                Map.of("accountId", n.get("strongDrawer")));
        okAs(b, 200, "PUT", "/pos/till-currencies/" + first.ugx() + "/drawers/" + n.get("registerId"),
                Map.of("accountId", n.get("weakDrawer")));
        n.put("tileWallet", tile(b, "MM", "Mobile money", "mobile_money", n.get("wallet")));
        n.put("tileStrongBank", tile(b, "STB", "Strong transfer", "bank", n.get("strongBank")));
        postJe(b, "GEN", LocalDate.now(ZoneOffset.UTC).toString(), first.usd(), 3900, null, null,
                List.of(JeLine.dr("1953", 200), JeLine.cr("3100", 200)));
        for (int price : new int[] {35000, 120875, 39285, 78000}) {
            n.put("p" + price, product(b, "B" + price, price));
        }
        Manager manager = manager(b, PIN);
        n.put("cashier", b.ownerId());
        n.put("manager", manager.id());
        n.put("managerPin", manager.pin());
        n.put("baseDrawer", inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"defaultAccountId\" FROM"
                + " \"CashRegister\" WHERE id = ?").param(n.get("registerId")).query(String.class).single()));
        Till t = new Till(b, first.base(), first.usd(), first.ugx(), n.get("strongDrawer"), n.get("weakDrawer"),
                n.get("baseDrawer"), n.get("registerId"), null, n.get("p35000"), first.customerId());
        n.put("strongBuy", rateId(t, t.usd(), "buy"));
        n.put("strongSell", rateId(t, t.usd(), "sell"));
        n.put("weakBuy", rateId(t, t.ugx(), "buy"));
        n.put("weakSell", rateId(t, t.ugx(), "sell"));
        JsonNode device = okAs(b, 201, "POST", "/sync/devices/register", Map.of("name", "Phone", "platform", "android"));
        n.put("deviceId", device.get("id").asString());
        return new Shop(t, device.get("deviceToken").asString(), n);
    }

    JsonNode pull(Shop s, String scopes) {
        Res r = call("GET", "/sync/pull?scopes=" + scopes, null, Map.of("X-Device-Token", s.deviceToken()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    static JsonNode row(JsonNode rows, String key, String value) {
        for (JsonNode r : rows) {
            if (value.equals(r.path(key).asString(""))) {
                return r;
            }
        }
        throw new AssertionError("no row with " + key + " " + value + " in " + rows);
    }

    ObjectNode only(JsonNode row, String... fields) {
        ObjectNode out = json.createObjectNode();
        for (String f : fields) {
            if (row.has(f)) {
                out.set(f, row.get(f));
            }
        }
        return out;
    }

    /** What the pull says about other currencies, cash rounding and the accounts and tiles of this shop. */
    String aboutCurrencies(Shop s) throws Exception {
        JsonNode pull = pull(s, "settings,cashRegisters,paymentMethods,ledgerAccounts");
        JsonNode data = pull.get("data");
        ObjectNode out = json.createObjectNode();
        out.set("currency", only(pull.get("currency"), "code", "decimalPlaces"));
        ObjectNode rows = out.putObject("data");
        ArrayNode settings = rows.putArray("settings");
        for (String key : List.of("pos.cashRounding", "pos.tillCurrencies")) {
            settings.add(only(row(data.get("settings"), "key", key), "key", "value"));
        }
        ObjectNode currencies = (ObjectNode) settings.get(1).get("value");
        // the strong currency first: the server sorts by the code, which is another one in every run
        ArrayNode sorted = json.createArrayNode();
        ArrayNode drawers = json.createArrayNode(); // of the phone only; the fixture's first register has two as well
        for (String code : List.of(s.t().usd(), s.t().ugx())) {
            sorted.add(row(currencies.get("currencies"), "currencyCode", code));
            currencies.get("drawers").forEach(d -> {
                if (code.equals(d.get("currencyCode").asString())
                        && s.names().get("registerId").equals(d.get("cashRegisterId").asString())) {
                    drawers.add(d);
                }
            });
        }
        currencies.set("currencies", sorted);
        currencies.set("drawers", drawers);
        rows.putArray("cashRegisters").add(only(row(data.get("cashRegisters"), "id", s.names().get("registerId")), "id",
                "code", "name", "defaultAccountId"));
        ArrayNode accounts = rows.putArray("ledgerAccounts");
        for (String name : List.of("baseDrawer", "strongDrawer", "weakDrawer", "strongSafe", "wallet", "strongBank", "equity",
                "shortOver")) {
            accounts.add(row(data.get("ledgerAccounts"), "id", s.names().get(name)));
        }
        ArrayNode tiles = rows.putArray("paymentMethods");
        for (String name : List.of("tileWallet", "tileStrongBank")) {
            tiles.add(only(row(data.get("paymentMethods"), "id", s.names().get(name)), "id", "code", "label", "kind",
                    "accountId", "accountName", "trackInShift", "requiresReference", "accountCurrency"));
        }
        String text = json.writeValueAsString(out);
        for (Map.Entry<String, String> n : s.names().entrySet()) {
            if ("managerPin".equals(n.getKey())) {
                continue; // never sent, and its four digits can be part of any id
            }
            text = text.replace(n.getValue(), "{{" + n.getKey() + "}}");
        }
        return SINCE.matcher(text).replaceAll("$1\"{{since}}\"") + "\n";
    }

    static boolean update() {
        return "1".equals(System.getenv("UPDATE_GOLDEN"));
    }

    @Test
    @DisplayName("a phone is sent the rates, the drawers, the rounding and which account is held in which currency")
    void whatAPhoneIsSent() throws Exception {
        String sent = aboutCurrencies(shop());
        Path golden = DIR.resolve("pull.json");
        if (!Files.exists(golden) || update()) {
            Files.createDirectories(DIR);
            Files.writeString(golden, sent);
        }
        assertThat(json.readTree(sent)).isEqualTo(json.readTree(Files.readString(golden)));
    }

    @Test
    @DisplayName("the day a phone recorded is booked as the cashier saw it: every bill, and no difference in any drawer")
    void theDayOfAPhone() throws Exception {
        Shop s = shop();
        String text = Files.readString(DIR.resolve("android.json"));
        for (Map.Entry<String, String> n : s.names().entrySet()) {
            text = text.replace("{{" + n.getKey() + "}}", n.getValue());
        }
        Map<String, String> ids = new LinkedHashMap<>();
        text = replaceAll(CLIENT_ID, text, m -> "\"" + ids.computeIfAbsent(m.group(1), k -> UUID.randomUUID().toString())
                + "\"");
        int count = json.readTree(text).get("ops").size();
        Instant end = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        text = replaceAll(TIME, text, m -> end.minusSeconds(count - Integer.parseInt(m.group(1))).toString());
        assertThat(text).as("every placeholder is known here").doesNotContain("{{");

        @SuppressWarnings("unchecked")
        Map<String, Object> batch = json.readValue(text, Map.class);
        Res r = call("POST", "/sync/push", batch, Map.of("X-Device-Token", s.deviceToken(), "X-Sync-Protocol", "2.0",
                "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        JsonNode ops = json.readTree(text).get("ops");
        JsonNode results = r.body().get("results");
        String session = null;
        int sales = 0;
        for (int i = 0; i < ops.size(); i++) {
            JsonNode op = ops.get(i);
            JsonNode result = results.get(i);
            assertThat(result.get("status").asString()).as(op.get("type").asString() + ": " + result).isEqualTo("applied");
            JsonNode payload = op.get("payload");
            if ("cash_session.open".equals(op.get("type").asString())) {
                session = result.get("mapping").get(payload.get("clientId").asString()).asString();
            }
            if ("sale.checkout".equals(op.get("type").asString())) {
                sales++;
                bookedAsSold(s, result.get("mapping").get("invoiceId").asString(), payload);
            }
        }
        assertThat(sales).isGreaterThanOrEqualTo(6);

        // the shift: what the phone counted is what the books hold, in every currency
        Till t = new Till(s.t().b(), s.t().base(), s.t().usd(), s.t().ugx(), s.t().usdDrawer(), s.t().ugxDrawer(),
                s.t().baseDrawer(), s.t().registerId(), session, s.t().productId(), s.t().customerId());
        JsonNode close = ops.get(ops.size() - 1);
        assertThat(close.get("type").asString()).isEqualTo("cash_session.close");
        Map<String, Object> shift = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT status::text AS status,"
                + " \"closingDifference\" FROM \"CashSession\" WHERE id = ?").param(t.sessionId()).query().singleRow());
        assertThat(shift.get("status")).isEqualTo("closed");
        assertThat(dec(shift.get("closingDifference"))).isEqualByComparingTo("0");
        assertThat(drawerHolds(t)).isEqualByComparingTo(of(close.get("payload").get("closingCounted")));
        for (JsonNode c : close.get("payload").get("closingCurrencies")) {
            String code = c.get("currency").asString();
            Map<String, Object> d = inTenant(t.b().org(), t.b().ownerId(), () -> jdbc.sql("SELECT \"closingCounted\","
                    + " \"closingDifference\" FROM \"CashSessionCurrency\" WHERE \"cashSessionId\" = ? AND"
                    + " \"currencyCode\" = ?").params(t.sessionId(), code).query().singleRow());
            assertThat(dec(d.get("closingDifference"))).as(code + " difference").isEqualByComparingTo("0");
            assertThat(held(t, code.equals(t.usd()) ? t.usdDrawer() : t.ugxDrawer())[0]).as(code + " on the books")
                    .isEqualByComparingTo(of(c.get("counted")));
        }
        assertThat(close.get("payload").get("closingCurrencies")).hasSize(2);
        assertThat(otherAccounts(t)).containsOnlyKeys(s.names().get("wallet"));
        assertThat(dec(otherAccounts(t).get(s.names().get("wallet")))).isEqualByComparingTo(
                of(close.get("payload").get("closingAccounts").get(s.names().get("wallet"))));
        everythingTies(t);
    }

    /** The bill at the phone's total, settled, at the phone's rates, and nothing for anybody to look at. */
    void bookedAsSold(Shop s, String invoiceId, JsonNode payload) {
        Books b = s.t().b();
        Map<String, Object> inv = inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"totalAmount\","
                + " \"amountResidual\", notes FROM \"Invoice\" WHERE id = ?").param(invoiceId).query().singleRow());
        assertThat(dec(inv.get("totalAmount"))).as("the total on the phone's receipt")
                .isEqualByComparingTo(of(payload.get("expectedTotal")));
        assertThat(dec(inv.get("amountResidual"))).isEqualByComparingTo("0");
        assertThat(String.valueOf(inv.get("notes"))).doesNotContain("price difference");
        Map<String, BigDecimal> taken = new LinkedHashMap<>();
        payload.get("tenders").forEach(p -> {
            if (p.has("tenderCurrency")) {
                taken.merge(p.get("tenderCurrency").asString(), of(p.get("tenderAmount")), BigDecimal::add);
            }
        });
        Map<String, BigDecimal> booked = new LinkedHashMap<>();
        inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT p.\"tenderCurrencyId\", p.\"tenderAmount\","
                + " p.\"tenderRateReview\" FROM \"Payment\" p JOIN \"PaymentAllocation\" a ON a.\"paymentId\" = p.id"
                + " WHERE a.\"invoiceId\" = ? AND p.direction::text = 'inbound' AND p.\"tenderCurrencyId\" IS NOT NULL"
                + " ORDER BY p.id").param(invoiceId).query((rs, i) -> {
                    assertThat(rs.getBoolean(3)).as("the rate was right").isFalse();
                    return booked.merge(rs.getString(1), rs.getBigDecimal(2), BigDecimal::add);
                }).list());
        assertThat(booked.keySet()).isEqualTo(taken.keySet());
        taken.forEach((ccy, amount) -> assertThat(booked.get(ccy)).isEqualByComparingTo(amount));
    }

    static String replaceAll(Pattern p, String text, java.util.function.Function<Matcher, String> f) {
        Matcher m = p.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(f.apply(m)));
        }
        m.appendTail(out);
        return out.toString();
    }
}
