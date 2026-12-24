package com.inventoryerp.accounting.opening;

import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.ReportSnapshotService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Companies that do exactly the same business in the last and in this month, some with old balances and some without
 * (ADR-S108). What their reports say must differ only by the old balances. Ids, numbers and moments, which differ in
 * every company, are written as names.
 */
abstract class SameBusinessFixtures extends OpeningMigrationFixtures {

    private static final Pattern ID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern MOMENT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
    private static final Pattern NUMBER = Pattern.compile("\\b[A-Z]{2,6}[-/]\\d{4}[-/]\\d{3,}(-\\d+)?\\b");

    @Autowired
    OpeningEntries opening;
    @Autowired
    private ReportSnapshotService snapshots;

    /** One company: its books, the names of what it has, and the partners. */
    static final class Shop {
        final Books books;
        final Map<String, String> names = new LinkedHashMap<>();
        final Map<String, String> partners = new LinkedHashMap<>();
        String service;
        String goods;
        String tax;

        Shop(Books books) {
            this.books = books;
            names.put(books.org(), "<company>");
            names.put(books.ownerId(), "<owner>");
            names.put(books.code(), "<code>");
        }

        String partner(String name) {
            return partners.get(name);
        }

        String named(String id, String name) {
            names.put(id, "<" + name + ">");
            return id;
        }
    }

    static LocalDate thisMonth() {
        return LocalDate.now(ZoneId.of(KAMPALA)).withDayOfMonth(1);
    }

    static LocalDate lastMonth() {
        return thisMonth().minusMonths(1);
    }

    /** A new company with monthly periods, a service, a product, VAT of 18 % and partners, before its first entry. */
    Shop shop() {
        Books b = company(KAMPALA);
        monthlyPeriods(b, lastMonth(), thisMonth());
        Shop s = new Shop(b);
        for (String name : List.of("Buyer A", "Buyer B", "Old debtor")) {
            s.partners.put(name, s.named(okAs(b, 201, "POST", "/partners", Map.of("code", name.toUpperCase()
                    .replace(' ', '-'), "name", name, "isCustomer", true)).get("id").asString(), name));
        }
        for (String name : List.of("Supplier S", "Old creditor")) {
            s.partners.put(name, s.named(okAs(b, 201, "POST", "/partners", Map.of("code", name.toUpperCase()
                    .replace(' ', '-'), "name", name, "isSupplier", true)).get("id").asString(), name));
        }
        s.tax = s.named(vat(b), "VAT 18%");
        s.service = s.named(okAs(b, 201, "POST", "/products", Map.of("code", "SRV", "name", "Service", "productType",
                "service", "salesPrice", 1000, "costPrice", 400, "trackInventory", false)).get("id").asString(),
                "service");
        s.goods = s.named(okAs(b, 201, "POST", "/products", Map.of("code", "GDS", "name", "Goods", "productType",
                "consumable", "salesPrice", 1000, "costPrice", 600, "trackInventory", false)).get("id").asString(),
                "goods");
        return s;
    }

    /** What every shop does last month. */
    void lastMonthsBusiness(Shop s) {
        LocalDate m = lastMonth();
        String first = sale(s, "/invoices", "Buyer A", m.plusDays(4), m.plusDays(18), s.service, 1, 1_000_000,
                "invoice 1");
        pay(s, "/payments", "Buyer A", first, m.plusDays(9), 380_000);
        String bill = sale(s, "/vendor-bills", "Supplier S", m.plusDays(5), m.plusDays(20), s.goods, 1, 500_000,
                "bill 1");
        pay(s, "/supplier-payments", "Supplier S", bill, m.plusDays(10), 200_000);
        postManualJe(s.books, m.plusDays(12).toString(), List.of(JeLine.dr("5200", 70_000), JeLine.cr("1100", 70_000)));
    }

    /** What every shop does this month. */
    void thisMonthsBusiness(Shop s) {
        LocalDate d = LocalDate.parse(today(s.books));
        String second = sale(s, "/invoices", "Buyer B", d, d.plusDays(30), s.goods, 1, 400_000, "invoice 2");
        pay(s, "/payments", "Buyer B", second, d, 472_000);
        String third = sale(s, "/invoices", "Buyer A", d, d.plusDays(30), s.service, 2, 300_000, "invoice 3");
        credit(s, "Buyer A", third, d, 100_000, "credit note 1");
        sale(s, "/vendor-bills", "Supplier S", d, d.plusDays(30), s.goods, 1, 300_000, "bill 2");
    }

    /** An invoice or bill over one line with VAT, posted. */
    String sale(Shop s, String route, String partner, LocalDate date, LocalDate due, String product, int quantity,
            int price, String name) {
        JsonNode created = good(moneyAs(s.books, "POST", route, Map.of("partnerId", s.partner(partner), "issueDate",
                date.toString(), "dueDate", due.toString(), "reference", "Ref " + name, "lines", List.of(Map.of(
                        "productId", product, "quantity", quantity, "unitPrice", price, "taxIds", List.of(s.tax))))));
        return posted(s, route, created, name);
    }

    String credit(Shop s, String partner, String invoice, LocalDate date, int net, String name) {
        JsonNode created = good(moneyAs(s.books, "POST", "/credit-notes", Map.of("partnerId", s.partner(partner),
                "issueDate", date.toString(), "reversedDocumentId", invoice, "lines", List.of(Map.of("description",
                        "Allowance", "quantity", 1, "unitPrice", net, "taxIds", List.of(s.tax))))));
        return posted(s, "/credit-notes", created, name);
    }

    private String posted(Shop s, String route, JsonNode created, String name) {
        String id = s.named(created.get("id").asString(), name);
        JsonNode done = good(moneyAs(s.books, "POST", route + "/" + id + "/post", Map.of()));
        s.names.put(done.get("documentNumber").asString(), "<" + name + " no.>");
        return id;
    }

    void pay(Shop s, String route, String partner, String document, LocalDate date, int amount) {
        good(moneyAs(s.books, "POST", route, Map.of("partnerId", s.partner(partner), "paymentDate", date.toString(),
                "amount", amount, "paymentMethod", "cash", "allocations", List.of(Map.of("documentId", document,
                        "amount", amount)))));
    }

    /** What the old books had in the bank, posted at {@code at}; the form for it comes with a later step. */
    void oldBank(Shop s, Instant at, int amount) {
        old(s, at, account(s.books.org(), "1100"), amount);
    }

    /**
     * An old balance on an account, posted at {@code at}: {@code amount} on the debit side, or on the credit side below
     * zero.
     */
    void old(Shop s, Instant at, String accountId, int amount) {
        inTenant(s.books.org(), s.books.ownerId(), () -> {
            OpeningEntries.Target target = opening.target("GEN");
            String id = UUID.randomUUID().toString();
            String value = String.valueOf(Math.abs(amount));
            opening.post(target, PostingRequest.of(target.journalCode(), at, "Balance from the old books",
                    "opening_balance", id, "opening_balance:" + id, List.of(PostingRequest.Line.debit(amount > 0
                    ? accountId : target.equityAccountId(), value, "Old balance"),
                    PostingRequest.Line.credit(amount > 0 ? target.equityAccountId() : accountId, value,
                    "Old balance"))));
        });
    }

    /** The older Opening Balances page: customers and suppliers, dated {@code day}. */
    void olderPage(Shop s, LocalDate day) {
        good(moneyAs(s.books, "POST", "/opening-balances", Map.of("date", day.toString(), "customers", List.of(
                        Map.of("partnerId", s.partner("Buyer A"), "amount", 2_500_000, "dueDate", day.plusDays(20)
                                .toString(), "reference", "OLD-001"),
                        Map.of("partnerId", s.partner("Old debtor"), "amount", 750_000, "reference", "OLD-002")),
                "suppliers", List.of(
                        Map.of("partnerId", s.partner("Supplier S"), "amount", 900_000, "dueDate", day.plusDays(20)
                                .toString(), "reference", "BILL-7"),
                        Map.of("partnerId", s.partner("Old creditor"), "amount", 640_000, "reference", "BILL-8")))));
    }

    /**
     * The nightly tie-out of customers and suppliers with the ledger; {@code /reports/accounting/tieout} shows the last
     * one.
     */
    void nightlyTieOut(Shop s) {
        inTenant(s.books.org(), s.books.ownerId(), () -> {
            snapshots.runTieOut(s.books.org(), Instant.now());
        });
    }

    // ------------------------------------------------------------------ comparing answers

    /** Accounts are written by their code from now on. */
    void nameAccounts(Shop s) {
        inTenant(s.books.org(), s.books.ownerId(), () -> jdbc.sql("SELECT id, code FROM \"Account\" WHERE"
                + " \"organizationId\" = ?").param(s.books.org()).query().listOfRows().forEach(a ->
                s.named((String) a.get( "id"), "account " + a.get("code"))));
    }

    /** The answer with names instead of ids, numbers and moments, and every list in one order. */
    JsonNode named(Shop s, JsonNode answer) {
        return mapper.valueToTree(plainValue(s, answer));
    }

    private Object plainValue(Shop s, JsonNode n) {
        if (n.isObject()) {
            Map<String, Object> out = new TreeMap<>();
            n.properties().forEach(e -> out.put(names(s, e.getKey()), plainValue(s, e.getValue())));
            return out;
        }
        if (n.isArray()) {
            List<Object> out = new ArrayList<>();
            n.forEach(x -> out.add(plainValue(s, x)));
            out.sort(Comparator.comparing(x -> mapper.writeValueAsString(x)));
            return out;
        }
        if (n.isNumber()) {
            return new BigDecimal(n.asString()).stripTrailingZeros().toPlainString();
        }
        return n.isString() ? names(s, n.asString()) : n.isNull() ? null : n.asString();
    }

    private String names(Shop s, String text) {
        String t = text;
        for (Map.Entry<String, String> e : s.names.entrySet()) {
            t = t.replace(e.getKey(), e.getValue());
        }
        t = MOMENT.matcher(t).replaceAll("<moment>");
        t = ID.matcher(t).replaceAll("<id>");
        return NUMBER.matcher(t).replaceAll(Matcher.quoteReplacement("<no.>"));
    }

    /**
     * Where old balances may show in a report: fields, columns and rows by name ({@code totals/amount} is a field in a
     * part, {@code OLD:} the start of a name). Rows in which all figures {@code moved} are zero are there for them too.
     */
    record Besides(Set<String> hidden, Set<String> moved) {

        static Besides of(String hidden, String moved) {
            return new Besides(words(hidden + "|resultHash"), words(moved));
        }

        private static Set<String> words(String list) {
            return Arrays.stream(list.split("\\|")).filter(w -> !w.isEmpty()).collect(Collectors.toSet());
        }

        private boolean hides(String parent, String field) {
            return hidden.contains(field) || hidden.contains(parent + "/" + field);
        }

        private boolean hides(JsonNode row) {
            for (Map.Entry<String, JsonNode> e : row.properties()) {
                String text = e.getValue().isString() ? e.getValue().asString() : null;
                if (text != null && (hidden.contains(text) || hidden.stream().anyMatch(h -> h.endsWith(":") && text
                        .startsWith(h)))) {
                    return true;
                }
            }
            JsonNode figures = row.path("values").isObject() ? row.get("values") : row;
            return moved.stream().anyMatch(figures::has) && moved.stream().allMatch(m -> nothing(figures.get(m)));
        }
    }

    /** The answer without what old balances may change. */
    JsonNode without(Besides besides, JsonNode answer) {
        return mapper.valueToTree(without(besides, "", answer));
    }

    private Object without(Besides b, String parent, JsonNode n) {
        if (n.isObject()) {
            Map<String, Object> out = new TreeMap<>();
            n.properties().stream().filter(e -> !b.hides(parent, e.getKey())).forEach(e ->
                    out.put(e.getKey(), without(b, e.getKey(), e.getValue())));
            return out;
        }
        if (n.isArray()) {
            List<Object> out = new ArrayList<>();
            n.forEach(x -> {
                if (!x.isObject() || !b.hides(x)) {
                    out.add(without(b, parent, x));
                }
            });
            out.sort(Comparator.comparing(x -> mapper.writeValueAsString(x)));
            return out;
        }
        return n;
    }

    /** Not there, empty or zero: they say the same. */
    private static boolean nothing(JsonNode n) {
        return n == null || n.isNull() || n.isValueNode() && (n.asString().isEmpty() || n.asString()
                .matches("0(\\.0+)?"));
    }

    /** Where two answers differ: path → "one | other". */
    static Map<String, String> differences(JsonNode one, JsonNode other) {
        Map<String, String> out = new LinkedHashMap<>();
        compare("", one, other, out);
        return out;
    }

    private static void compare(String path, JsonNode a, JsonNode b, Map<String, String> out) {
        if (a == null || b == null) {
            if (!nothing(a == null ? b : a)) {
                out.put(path, shortText(a) + " | " + shortText(b));
            }
        } else if (a.isObject() && b.isObject()) {
            List<String> keys = new ArrayList<>();
            a.propertyNames().forEach(keys::add);
            b.propertyNames().forEach(k -> {
                if (!keys.contains(k)) {
                    keys.add(k);
                }
            });
            keys.forEach(k -> compare(path + "/" + k, a.get(k), b.get(k), out));
        } else if (a.isArray() && b.isArray()) {
            Map<String, JsonNode> one = byName(a);
            Map<String, JsonNode> other = byName(b);
            if (one != null && other != null) {
                List<String> keys = new ArrayList<>(one.keySet());
                other.keySet().stream().filter(k -> !keys.contains(k)).forEach(keys::add);
                keys.forEach(k -> compare(path + "/" + k, one.get(k), other.get(k), out));
                return;
            }
            if (a.size() != b.size()) {
                out.put(path + "[]", a.size() + " rows | " + b.size() + " rows");
            }
            List<String> have = new ArrayList<>();
            b.forEach(x -> have.add(x.toString()));
            for (int i = 0; i < a.size(); i++) {
                if (!have.remove(a.get(i).toString())) {
                    out.put(path + "[" + i + "]", shortText(a.get(i)) + " | not there");
                }
            }
            for (int i = 0; i < have.size(); i++) {
                out.put(path + "[+" + i + "]", "not there | " + shorten(have.get(i)));
            }
        } else if (!a.equals(b)) {
            out.put(path, shortText(a) + " | " + shortText(b));
        }
    }

    /** The elements of a list by what names them, or null when nothing does. */
    private static Map<String, JsonNode> byName(JsonNode list) {
        for (String field : List.of("key", "id", "accountCode", "code", "label", "bucket", "name", "partnerId",
                "customer", "partnerName", "salesperson")) {
            Map<String, JsonNode> out = new LinkedHashMap<>();
            for (JsonNode x : list) {
                JsonNode name = x.isObject() ? x.get(field) : null;
                if (name == null || !name.isString() || out.put(name.asString(), x) != null) {
                    out = null;
                    break;
                }
            }
            if (out != null) {
                return out;
            }
        }
        return null;
    }

    private static String shortText(JsonNode n) {
        return n == null ? "not there" : shorten(n.toString());
    }

    private static String shorten(String s) {
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
