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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * ADR-S106 on the Android till, over the wire in both directions. Files in {@code contract-tests/sync-protocol/
 * till-currency} hold the two sides together: what the server sends a phone about other currencies and cash rounding
 * (kept current here), and the day a phone then records with exactly that. The server must book each bill at the phone's
 * total and close the shift without a difference in any currency.
 *
 * <ul>
 *   <li>{@code pull.json} and {@code android.json} (Android {@code TillCurrencyGoldenTest}): float, sales, change,
 *       pay-out, refunds and the count of every drawer;</li>
 *   <li>{@code refunds-pull.json} and {@code refunds.json} (Android {@code RefundDayTest}): many bills taken back a part
 *       at a time, with what the phone told its cashier to give back for each.</li>
 * </ul>
 *
 * <p>What the server sends is written when it is missing or with {@code UPDATE_GOLDEN=1}.
 */
class PosTillCurrencyPhoneIT extends PosTillCurrencyRoundingFixtures {

    static final Path DIR = Path.of("../contract-tests/sync-protocol/till-currency");
    static final Pattern CLIENT_ID = Pattern.compile("\"\\$(\\w+)\"");
    static final Pattern TIME = Pattern.compile("\\{\\{t(\\d+)}}");
    static final Pattern SINCE = Pattern.compile("(\"inForceSince\"\\s*:\\s*)\"[^\"]+\"");
    /** What a phone sends at a time. */
    static final int BATCH = 100;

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

    String product(Books b, String code, int price, String taxId) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("code", code, "name", "Bottle " + price, "productType",
                "service", "salesPrice", price, "costPrice", 0));
        if (taxId != null) {
            body.put("taxId", taxId);
        }
        return okAs(b, 201, "POST", "/products", body).get("id").asString();
    }

    /**
     * A strong currency at 3,900 / 3,950 (as dollars) and a weak one at 0.60 / 0.62 (as South Sudanese pounds) next to a
     * company currency that rounds its cash to 100; a register with a drawer for each and no shift yet, 200 of the strong
     * one in the safe, a wallet, and a bank account held in the strong one.
     */
    Shop shop() {
        Shop s = shop(nearest100("3900", "3950"));
        for (int price : new int[] {35000, 120875, 39285, 78000}) {
            s.names().put("p" + price, product(s.t().b(), "B" + price, price, null));
        }
        return s;
    }

    Shop shop(Till first) {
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
        Manager manager = manager(b, PIN);
        n.put("cashier", b.ownerId());
        n.put("manager", manager.id());
        n.put("managerPin", manager.pin());
        n.put("baseDrawer", inTenant(b.org(), b.ownerId(), () -> jdbc.sql("SELECT \"defaultAccountId\" FROM"
                + " \"CashRegister\" WHERE id = ?").param(n.get("registerId")).query(String.class).single()));
        Till t = new Till(b, first.base(), first.usd(), first.ugx(), n.get("strongDrawer"), n.get("weakDrawer"),
                n.get("baseDrawer"), n.get("registerId"), null, first.productId(), first.customerId());
        n.put("strongBuy", rateId(t, t.usd(), "buy"));
        n.put("strongSell", rateId(t, t.usd(), "sell"));
        n.put("weakBuy", rateId(t, t.ugx(), "buy"));
        n.put("weakSell", rateId(t, t.ugx(), "sell"));
        JsonNode device = okAs(b, 201, "POST", "/sync/devices/register", Map.of("name", "Phone", "platform", "android"));
        n.put("deviceId", device.get("id").asString());
        return new Shop(t, device.get("deviceToken").asString(), n);
    }

    /**
     * The same as a café whose own money has no cents: a second wallet, a tax on top and one in the price, things that
     * are free, a dish with add-ons, and a service charge at the table. The phone's {@code RefundDayTest} sells these.
     */
    Shop cafe() {
        Till t = till(freshBooks("UGX"), Instant.now());
        for (String mode : List.of("up", "down", "nearest")) { // the office has changed its mind twice
            rounded(t, 100, mode, "cash", "3900", "3950");
        }
        Shop s = shop(t);
        Books b = s.t().b();
        Map<String, String> n = s.names();
        n.put("airtel", account(b, "1956", "Airtel wallet", "mobile_money", null));
        n.put("tileAirtel", tile(b, "AM", "Airtel", "mobile_money", n.get("airtel")));
        for (boolean inPrice : new boolean[] {false, true}) {
            n.put(inPrice ? "vatInPrice" : "vatOnTop", okAs(b, 201, "POST", "/taxes", Map.of("name", inPrice
                    ? "VAT in the price" : "VAT on top", "rate", 18, "type", "vat", "vatCategory", "standard",
                    "isInclusive", inPrice)).get("id").asString());
        }
        Map<String, Integer> prices = new LinkedHashMap<>();
        prices.put("tea", 3700);
        prices.put("cake", 9650);
        prices.put("fish", 40333);
        prices.put("bag", 10);
        prices.put("water", 0);
        prices.put("beer", 12345);
        prices.put("wine", 11999);
        prices.forEach((name, price) -> n.put(name, product(b, name.toUpperCase(), price, switch (name) {
            case "beer" -> n.get("vatOnTop");
            case "wine" -> n.get("vatInPrice");
            default -> null;
        })));
        n.put("dish", okAs(b, 201, "POST", "/pos/menu/items", Map.of("name", "Dish", "basePrice", 8500,
                "isInventoryTracked", false)).get("id").asString());
        String group = okAs(b, 201, "POST", "/pos/menu/accompaniments/groups", Map.of("name", "Sides", "isRequired",
                false, "minSelect", 0, "maxSelect", 5)).get("id").asString();
        Map.of("chips", 1250, "salad", 0).forEach((name, price) -> n.put(name, okAs(b, 201, "POST",
                "/pos/menu/accompaniments/groups/" + group + "/options", Map.of("name", name, "priceImpact", price))
                .get("id").asString()));
        okAs(b, 201, "POST", "/pos/menu/items/" + n.get("dish") + "/accompaniments", Map.of("accompanimentGroupId", group));
        okAs(b, 200, "PATCH", "/pos/settings", Map.of("posMode", "restaurant", "capabilities", Map.of("tips", true),
                "serviceCharge", Map.of("enabled", true, "percent", 10, "taxable", true, "taxId", n.get("vatOnTop"))));
        return s;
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

    /** What the pull says about other currencies, cash rounding, the accounts and tiles, and a service charge. */
    String aboutMoney(Shop s) throws Exception {
        JsonNode pull = pull(s, "settings,cashRegisters,paymentMethods,ledgerAccounts,taxes");
        JsonNode data = pull.get("data");
        ObjectNode out = json.createObjectNode();
        out.set("currency", only(pull.get("currency"), "code", "decimalPlaces"));
        ObjectNode rows = out.putObject("data");
        ArrayNode settings = rows.putArray("settings");
        for (String key : List.of("pos.cashRounding", "pos.tillCurrencies")) {
            settings.add(only(row(data.get("settings"), "key", key), "key", "value"));
        }
        boolean charges = s.names().containsKey("vatOnTop");
        if (charges) {
            settings.add(only(row(data.get("settings"), "key", "pos.serviceCharge"), "key", "value"));
            ArrayNode taxes = rows.putArray("taxes");
            for (String name : List.of("vatOnTop", "vatInPrice")) {
                taxes.add(only(row(data.get("taxes"), "id", s.names().get(name)), "id", "name", "rate", "isActive",
                        "isInclusive"));
            }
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
        for (String name : List.of("baseDrawer", "strongDrawer", "weakDrawer", "strongSafe", "wallet", "airtel",
                "strongBank", "equity", "shortOver")) {
            if (s.names().containsKey(name)) {
                accounts.add(row(data.get("ledgerAccounts"), "id", s.names().get(name)));
            }
        }
        ArrayNode tiles = rows.putArray("paymentMethods");
        for (String name : List.of("tileWallet", "tileAirtel", "tileStrongBank")) {
            if (!s.names().containsKey(name)) {
                continue;
            }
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

    void sentAs(String file, String sent) throws Exception {
        Path golden = DIR.resolve(file);
        if (!Files.exists(golden) || update()) {
            Files.createDirectories(DIR);
            Files.writeString(golden, sent);
        }
        assertThat(json.readTree(sent)).isEqualTo(json.readTree(Files.readString(golden)));
    }

    @Test
    @DisplayName("a phone is sent the rates, the drawers, the rounding and which account is held in which currency")
    void whatAPhoneIsSent() throws Exception {
        sentAs("pull.json", aboutMoney(shop()));
    }

    @Test
    @DisplayName("a phone in a café is sent the service charge and the taxes with it")
    void whatAPhoneInACafeIsSent() throws Exception {
        sentAs("refunds-pull.json", aboutMoney(cafe()));
    }

    /** A recorded day with the ids of this shop, ending now. */
    JsonNode recorded(Shop s, String file) throws Exception {
        String text = Files.readString(DIR.resolve(file));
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
        return json.readTree(text);
    }

    /** What a day came to here: its shift, and the bill of each sale by the phone's own id of it. */
    record Day(Till t, List<JsonNode> ops, Map<String, String> bills) {}

    /** Sends a day in the batches a phone makes. Everything is booked, and every bill at the phone's total. */
    Day booked(Shop s, JsonNode recording) {
        List<JsonNode> ops = new ArrayList<>();
        recording.get("ops").forEach(ops::add);
        String session = null;
        Map<String, String> bills = new LinkedHashMap<>();
        SoftAssertions all = new SoftAssertions();
        for (int from = 0; from < ops.size(); from += BATCH) {
            List<JsonNode> batch = ops.subList(from, Math.min(from + BATCH, ops.size()));
            Res r = call("POST", "/sync/push", Map.of("deviceId", s.names().get("deviceId"), "ops", batch),
                    Map.of("X-Device-Token", s.deviceToken(), "X-Sync-Protocol", "2.0", "Idempotency-Key",
                            UUID.randomUUID().toString()));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
            for (int i = 0; i < batch.size(); i++) {
                String type = batch.get(i).get("type").asString();
                JsonNode payload = batch.get(i).get("payload");
                JsonNode result = r.body().get("results").get(i);
                all.assertThat(result.get("status").asString()).as(type + ": " + result + " for " + payload)
                        .isEqualTo("applied");
                if (!all.wasSuccess()) {
                    continue; // what comes after a refused operation says nothing
                }
                if ("cash_session.open".equals(type)) {
                    session = result.get("mapping").get(payload.get("clientId").asString()).asString();
                }
                if ("sale.checkout".equals(type)) {
                    String bill = result.get("mapping").get("invoiceId").asString();
                    bills.put(payload.get("clientId").asString(), bill);
                    all.check(() -> bookedAsSold(s, bill, payload));
                }
            }
        }
        all.assertAll();
        Till t = s.t();
        return new Day(new Till(t.b(), t.base(), t.usd(), t.ugx(), t.usdDrawer(), t.ugxDrawer(), t.baseDrawer(),
                t.registerId(), session, t.productId(), t.customerId()), ops, bills);
    }

    /** What a phone that found no difference says it expected ({@code OfflineReplay.TILL_EXPECTED}). */
    ObjectNode asCounted(JsonNode close) throws Exception {
        ObjectNode out = json.createObjectNode();
        out.set("cash", json.readTree(text(of(close.get("closingCounted")))));
        ObjectNode currencies = out.putObject("currencies");
        close.get("closingCurrencies").forEach(c -> currencies.set(c.get("currency").asString(), c.get("counted")));
        ObjectNode accounts = out.putObject("accounts");
        for (Map.Entry<String, JsonNode> a : close.get("closingAccounts").properties()) {
            accounts.set(a.getKey(), json.readTree(text(of(a.getValue()))));
        }
        return out;
    }

    /** The shift of the day is closed, and what the phone counted is what the books hold, in every currency. */
    void closedAsCounted(Shop s, Day day, String... wallets) throws Exception {
        Till t = day.t();
        JsonNode close = day.ops().getLast();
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
        assertThat(close.get("payload").get("tillExpected")).as("what a reason or an approval at the phone is about")
                .isEqualTo(asCounted(close.get("payload")));
        // a wallet: what came in, less what went back on it, and the cash the drawer gave to it
        List<String> ids = Stream.of(wallets).map(s.names()::get).toList();
        assertThat(otherAccounts(t)).containsOnlyKeys(ids);
        for (String wallet : ids) {
            assertThat(held(t, wallet)[1]).as("wallet").isEqualByComparingTo(of(close.get("payload")
                    .get("closingAccounts").get(wallet)));
        }
        everythingTies(t);
    }

    @Test
    @DisplayName("the day a phone recorded is booked as the cashier saw it: every bill, and no difference in any drawer")
    void theDayOfAPhone() throws Exception {
        Shop s = shop();
        Day day = booked(s, recorded(s, "android.json"));
        assertThat(day.bills()).hasSizeGreaterThanOrEqualTo(8);
        closedAsCounted(s, day, "wallet");
    }

    @Test
    @DisplayName("what a phone told its cashier to give back is what the books take off each payment, for every refund")
    void theRefundsOfAPhone() throws Exception {
        Shop s = cafe();
        JsonNode recording = recorded(s, "refunds.json");
        Day day = booked(s, recording);
        Map<String, Integer> done = new HashMap<>();
        BigDecimal inBank = BigDecimal.ZERO;
        SoftAssertions all = new SoftAssertions();
        for (JsonNode op : day.ops()) {
            JsonNode payload = op.get("payload");
            if ("sale.checkout".equals(op.get("type").asString())) {
                for (JsonNode paid : payload.get("tenders")) {
                    if ("bank".equals(paid.get("method").asString())) {
                        inBank = inBank.add(of(paid.get("tenderAmount")));
                    }
                }
            }
            if (!"sale.refund".equals(op.get("type").asString())) {
                continue;
            }
            JsonNode told = recording.get("told").get(op.get("opId").asString());
            String bill = day.bills().get(payload.get("invoiceId").asString());
            int nth = done.merge(bill, 1, Integer::sum);
            Map<Integer, String> said = new TreeMap<>();
            for (JsonNode back : told.get("back")) {
                BigDecimal share = of(back.get("amount")).subtract(back.has("tip") ? of(back.get("tip")) : BigDecimal.ZERO);
                if (share.signum() != 0) { // else only the tip that came in on it
                    said.put(back.get("payment").asInt(), text(share) + (back.has("tenderAmount") ? " = "
                            + text(of(back.get("tenderAmount"))) : ""));
                }
                inBank = inBank.subtract(back.has("tenderAmount") ? of(back.get("tenderAmount")) : BigDecimal.ZERO);
            }
            all.assertThat(refundOf(day.t(), bill, nth)).as("refund " + nth + " of " + payload)
                    .isEqualTo(text(of(told.get("amount"))) + " " + said + ", " + text(of(told.get("cash"))) + " in cash");
        }
        all.assertAll();
        assertThat(done.values().stream().mapToInt(n -> n).sum()).isGreaterThanOrEqualTo(70);
        assertThat(held(day.t(), s.names().get("strongBank"))[0]).as("the account in another currency, to the cent")
                .isEqualByComparingTo(inBank);
        closedAsCounted(s, day, "wallet", "airtel");
    }

    static String text(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** The {@code nth} refund of a bill: its amount, what of it is on each payment of the bill, and the cash paid out. */
    String refundOf(Till t, String invoiceId, int nth) {
        return inTenant(t.b().org(), t.b().ownerId(), () -> {
            List<String> payments = jdbc.sql("SELECT p.id FROM \"PaymentAllocation\" a JOIN \"Payment\" p ON p.id ="
                    + " a.\"paymentId\" WHERE a.\"invoiceId\" = ? AND p.direction::text = 'inbound' ORDER BY"
                    + " p.\"createdAt\", length(p.\"paymentNumber\"), p.\"paymentNumber\"").param(invoiceId)
                    .query(String.class).list();
            Map<String, Object> refund = jdbc.sql("SELECT amount, payments::text AS payments FROM \"PosRefund\" WHERE"
                    + " \"invoiceId\" = ? ORDER BY \"createdAt\", id LIMIT 1 OFFSET ?").params(invoiceId, nth - 1).query()
                    .singleRow();
            Map<Integer, String> shares = new TreeMap<>();
            BigDecimal cash = BigDecimal.ZERO;
            for (JsonNode link : json.readTree((String) refund.get("payments"))) {
                String back = link.get("paymentId").asString();
                Map<String, Object> p = payment(t, back);
                boolean transfer = p.get("tenderAmount") != null && !"cash".equals(p.get("method"));
                shares.put(payments.indexOf(link.get("originalPaymentId").asString()), text(of(link.get("amount")))
                        + (transfer ? " = " + text(dec(p.get("tenderAmount"))) : ""));
                for (Line l : journal(t, back)) {
                    if (l.account().equals(t.baseDrawer())) {
                        cash = cash.add(l.baseCredit()).subtract(l.baseDebit());
                    }
                }
            }
            return text(dec(refund.get("amount"))) + " " + shares + ", " + text(cash) + " in cash";
        });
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
