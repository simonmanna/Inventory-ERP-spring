package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.sales.web.SalesMeasurementController;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;
import tools.jackson.databind.JsonNode;

/** ADR-S111: site measurements from a pasted message to the customer's quotation and its size list. */
class SalesMeasurementIT extends ApiTestSupport {

    static final String BASE = "/sales/measurements";

    final String sfx = UUID.randomUUID().toString().substring(0, 8);
    String slab;
    String skirting;
    String customer;
    String customerB;

    @BeforeAll
    void fixtures() {
        // DEMO has the metre; a company that sells granite adds the square metre
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") SELECT ?, ?, 'M2', 'Square metre', 'area', 1, 1, 0.0001, now() WHERE"
                + " NOT EXISTS (SELECT 1 FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? AND upper(code) = 'M2')")
                .params(UUID.randomUUID().toString(), demoOrg, demoOrg).update();
        slab = product("Granite slab " + sfx, 260_000, "M2", "area");
        skirting = product("Granite skirting " + sfx, 45_000, "M", "length");
        customer = partner("Measure buyer " + sfx, "0772" + digits());
        customerB = partner("Measure other " + sfx, "0773" + digits());
    }

    static String digits() {
        return String.valueOf(100_000 + (int) (Math.random() * 899_999));
    }

    String unit(String code) {
        return jdbc.sql("SELECT id FROM \"UnitOfMeasure\" WHERE \"organizationId\" = ? AND upper(code) = ? AND \"deletedAt\""
                + " IS NULL ORDER BY \"createdAt\" LIMIT 1").params(demoOrg, code).query(String.class).single();
    }

    String product(String name, int price, String uom, String mode) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\", \"costPrice\","
                + " \"trackInventory\", \"uomId\", \"updatedAt\") VALUES (?, ?, ?, ?, 'service'::\"ProductType\", ?, 0, false, ?,"
                + " now())").params(id, demoOrg, "MS-" + UUID.randomUUID().toString().substring(0, 8), name, price, unit(uom))
                .update();
        if (mode != null) {
            ok(200, "PUT", "/products/" + id + "/sizing", Map.of("sizingMode", mode));
        }
        return id;
    }

    String partner(String name, String phone) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, phone, \"isCustomer\", \"updatedAt\") VALUES (?,"
                + " ?, ?, ?, ?, true, now())").params(id, demoOrg, "MP-" + UUID.randomUUID().toString().substring(0, 8), name,
                        phone).update();
        return id;
    }

    String site(String partnerId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"FleetCustomerSite\" (id, \"organizationId\", code, \"partnerId\", name) VALUES (?, ?, ?, ?,"
                + " 'Site')").params(id, demoOrg, "S-" + id.substring(0, 8), partnerId).update();
        return id;
    }

    /** A user of DEMO with only {@code permissions}: {@code [token, id]}. */
    String[] user(String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, permissions, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(role, demoOrg, "measure " + role, permissions).update();
        String email = "measure-" + role.substring(0, 8) + "@demo.test";
        String id = createUser(demoOrg, email, "Measure@12345", role);
        return new String[] {login("DEMO", email, "Measure@12345"), id};
    }

    String[] technician() {
        return user(RoleTemplates.FIELD.getFirst().permissions().toArray(String[]::new));
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    static Map<String, Object> row(double a, double b, int pieces) {
        return map("sideA", a, "sideB", b, "pieces", pieces, "piecesSource", "stated");
    }

    static Map<String, Object> group(String name, Object... rows) {
        return map("name", name, "rows", List.of(rows));
    }

    static int rev(JsonNode sheet) {
        return sheet.get("revision").asInt();
    }

    static String id(JsonNode n) {
        return n.get("id").asString();
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> groups(JsonNode version) {
        return (List<Map<String, Object>>) mapper.convertValue(version.get("groups"), List.class);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Map<String, Object> group) {
        return (List<Map<String, Object>>) group.get("rows");
    }

    static void refused(Res r, int status, String words) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        assertThat(r.body().get("message").asString()).contains(words);
    }

    JsonNode draft(Object... more) {
        Map<String, Object> b = map("partnerId", customer, "groups", List.of(group("Steps", row(2, 0.5, 4)), group("Skirting",
                row(2, 0.15, 4))));
        b.putAll(map(more));
        return ok(201, "POST", BASE, b);
    }

    JsonNode submitted(Object... more) {
        JsonNode s = draft(more);
        return ok(200, "POST", BASE + "/" + id(s) + "/submit", map("revision", rev(s)));
    }

    /** Steps by area on the slab, skirting per metre. */
    Map<String, Object> quoteBody(JsonNode sheet, Object... more) {
        JsonNode g = sheet.get("version").get("groups");
        Map<String, Object> b = map("revision", rev(sheet), "groups", List.of(map("groupId", id(g.get(0)), "productId", slab,
                "billBy", "area"), map("groupId", id(g.get(1)), "productId", skirting, "billBy", "length")));
        b.putAll(map(more));
        return b;
    }

    JsonNode quote(JsonNode sheet, Object... more) {
        return ok(201, "POST", BASE + "/" + id(sheet) + "/quotation", quoteBody(sheet, more));
    }

    String text(byte[] pdf) throws Exception {
        PdfReader r = new PdfReader(pdf);
        StringBuilder out = new StringBuilder();
        for (int i = 1; i <= r.getNumberOfPages(); i++) {
            out.append("[page ").append(i).append("]\n").append(new PdfTextExtractor(r).getTextFromPage(i)).append('\n');
        }
        return out.toString();
    }

    @Test
    @DisplayName("the whole message: read, checked, submitted, quoted and printed with the agreed figures")
    void wholeMessage() throws Exception {
        String message;
        try (var in = getClass().getResourceAsStream("/measurements/staircase-message.txt")) {
            message = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        JsonNode parsed = ok(200, "POST", BASE + "/parse", map("text", message));
        assertThat(parsed.get("unread").size()).isZero();
        assertThat(parsed.get("customerName").asString()).isEqualTo("Mrs example");
        JsonNode s = ok(201, "POST", BASE, map("prospectName", "Mrs example", "prospectPhone", "+256 700 000 111", "stone",
                "Royal Red", "unit", parsed.get("unit").asString(), "originalText", message, "groups", groups(parsed)));
        JsonNode totals = s.get("version").get("totals");
        assertThat(totals.get("rows").asInt()).isEqualTo(49);
        assertThat(totals.get("pieces").asInt()).isEqualTo(105);
        assertThat(totals.get("inferred").asInt()).isEqualTo(21);
        assertThat(totals.get("area").asDouble()).isEqualTo(63.9811);
        assertThat(totals.get("unchosen").asInt()).isEqualTo(2);
        assertThat(totals.get("toCheck").asInt()).isEqualTo(1);

        String path = BASE + "/" + id(s);
        refused(as("POST", path + "/submit", map("revision", rev(s))), 400, "21 row(s)");
        List<Map<String, Object>> edit = groups(s.get("version"));
        edit.forEach(g -> rows(g).forEach(r -> {
            if ("inferred".equals(r.get("piecesSource"))) {
                r.put("piecesSource", "stated"); // the message does not say it: the server does not believe this
            }
        }));
        s = ok(200, "PUT", path, map("revision", rev(s), "groups", edit));
        assertThat(s.get("version").get("totals").get("inferred").asInt()).isEqualTo(21);
        edit = groups(s.get("version"));
        edit.forEach(g -> rows(g).forEach(r -> {
            if ("inferred".equals(r.get("piecesSource"))) {
                r.put("piecesSource", "confirmed");
            }
        }));
        s = ok(200, "PUT", path, map("revision", rev(s), "groups", edit));
        refused(as("POST", path + "/submit", map("revision", rev(s))), 400, "look unusual");
        edit = groups(s.get("version"));
        rows(edit.get(2)).get(5).put("acknowledged", true); // 2.50 * 1.70 under Skirting, left as written here
        s = ok(200, "PUT", path, map("revision", rev(s), "groups", edit));
        s = ok(200, "POST", path + "/submit", map("revision", rev(s)));
        assertThat(s.get("status").asString()).isEqualTo("submitted");
        JsonNode odd = s.get("version").get("groups").get(2).get("rows").get(6);
        assertThat(odd.get("sideA").asDouble()).as("kept as written").isEqualTo(0.15);
        assertThat(odd.get("sideB").asDouble()).isEqualTo(1.93);
        assertThat(odd.get("runSide").isNull()).isTrue();
        assertThat(odd.get("originalText").asString()).isEqualTo("0.15 * 1.93");

        JsonNode g = s.get("version").get("groups");
        List<Map<String, Object>> choice = new ArrayList<>(List.of(map("groupId", id(g.get(0)), "productId", slab, "billBy",
                "area"), map("groupId", id(g.get(1)), "productId", slab, "billBy", "area"), map("groupId", id(g.get(2)),
                        "productId", skirting, "billBy", "length"), map("groupId", id(g.get(3)), "productId", skirting,
                                "billBy", "length")));
        refused(as("POST", path + "/quotation", map("revision", rev(s), "groups", choice)), 400, "Link the customer first");
        s = ok(200, "POST", path + "/customer", map("revision", rev(s), "partnerId", customer));
        assertThat(s.get("prospectName").asString()).as("the name given on site stays").isEqualTo("Mrs example");
        refused(as("POST", path + "/quotation", map("revision", rev(s), "groups", choice)), 400, "Choose the side to bill for 1");
        choice.get(2).put("runSides", map(id(odd), "b"));
        JsonNode q = ok(201, "POST", path + "/quotation", map("revision", rev(s), "groups", choice));
        double[] want = {34.7775, 11.1716, 65.98, 28.4};
        for (int i = 0; i < 4; i++) {
            JsonNode l = q.get("lines").get(i);
            assertThat(l.get("quantity").asDouble()).isEqualTo(want[i]);
            assertThat(l.get("pieces").isNull()).as("a plain quantity, not a size").isTrue();
            assertThat(l.get("uomId").asString()).isEqualTo(unit(i < 2 ? "M2" : "M"));
            assertThat(l.get("unitPrice").asDouble()).isEqualTo(i < 2 ? 260_000 : 45_000);
        }
        assertThat(q.get("measurement").get("differences").size()).isZero();

        String pdf = text(downloadBytes("/sales/quotations/" + id(q) + "/pdf").body());
        String list = pdf.substring(pdf.indexOf("Size list"));
        assertThat(pdf.indexOf("Size list")).as("after the quotation").isGreaterThan(pdf.indexOf("[page 2]"));
        for (String total : List.of("34.7775", "11.1716", "65.98", "28.4")) {
            assertThat(pdf.substring(0, pdf.indexOf("Size list"))).contains(total);
            assertThat(list).contains(total);
        }
        assertThat(list.lines().filter(x -> x.matches(".*\\d\\.\\d+ × \\d.*")).count()).as("every row prints").isEqualTo(49);
        assertThat(list).contains("0.15 × 1.93", "landing", "riser");

        // The letterhead style carries the list as well.
        ok(200, "PUT", "/sales/settings", map("quoteLayout", map("template", "letterhead")));
        try {
            String form = text(downloadBytes("/sales/quotations/" + id(q) + "/pdf").body());
            assertThat(form).contains("BILL TO:");
            assertThat(form.substring(form.indexOf("Size list"))).contains("34.7775", "65.98");
        } finally {
            ok(200, "PUT", "/sales/settings", map("quoteLayout", map("template", "classic")));
        }

        ok(200, "PUT", "/sales/quotations/" + id(q), map("measurementPrintSizes", false));
        assertThat(text(downloadBytes("/sales/quotations/" + id(q) + "/pdf").body())).doesNotContain("Size list");
    }

    @Test
    @DisplayName("a pack-sold slab is quoted per m², the same price a line sold by size gets, and never per slab")
    void slabPack() {
        String pack = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, category, factor, ratio,"
                + " \"roundingPrecision\", \"updatedAt\") VALUES (?, ?, ?, 'Slab', 'unit', 1, 1, 1, now())").params(pack, demoOrg,
                        "SLB-" + sfx).update();
        String p = product("Pack slab " + sfx, 500_000, "M2", "area");
        ok(200, "PATCH", "/products/" + p, Map.of("units", List.of(Map.of("uomId", pack, "factor", 5, "isPurchase", true,
                "isSales", true))));
        jdbc.sql("UPDATE \"Product\" SET \"salesUomId\" = ? WHERE id = ?").params(pack, p).update();
        JsonNode s = submitted();
        Map<String, Object> b = quoteBody(s);
        b.put("groups", List.of(map("groupId", id(s.get("version").get("groups").get(0)), "productId", p, "billBy", "area"),
                map("groupId", id(s.get("version").get("groups").get(1)), "skip", true)));
        JsonNode l = ok(201, "POST", BASE + "/" + id(s) + "/quotation", b).get("lines");
        assertThat(l.size()).as("a group left out on purpose").isEqualTo(1);
        assertThat(l.get(0).get("quantity").asDouble()).isEqualTo(4);
        assertThat(l.get(0).get("uomFactor").asDouble()).isEqualTo(1);
        assertThat(l.get(0).get("unitPrice").asDouble()).as("500,000 a slab of 5 m² is 100,000 a m²").isEqualTo(100_000);
    }

    @Test
    @DisplayName("a product that is not sold that way is refused by the sizing engine")
    void units() {
        JsonNode s = submitted();
        String path = BASE + "/" + id(s) + "/quotation";
        String g0 = id(s.get("version").get("groups").get(0));
        String g1 = id(s.get("version").get("groups").get(1));
        Map<String, Object> skip = map("groupId", g1, "skip", true);
        refused(as("POST", path, map("revision", rev(s), "groups", List.of(map("groupId", g0, "productId", skirting, "billBy",
                "area"), skip))), 400, "is sold by length, not by area");
        refused(as("POST", path, map("revision", rev(s), "groups", List.of(map("groupId", g0, "productId", product("Plain "
                + sfx, 1, "M2", null), "billBy", "area"), skip))), 400, "is not sold by size");
        refused(as("POST", path, map("revision", rev(s), "groups", List.of(skip))), 400, "Choose a product for Steps");
        assertThat(ok(200, "GET", BASE + "/" + id(s), null).get("quotations").size()).isZero();
    }

    @Test
    @DisplayName("saves: an old copy is refused, two at once give one, a repeated create gives the first sheet")
    void concurrency() {
        String own = UUID.randomUUID().toString();
        Map<String, Object> body = map("id", own, "partnerId", customer, "groups", List.of(group("Steps", row(2, 0.5, 4))));
        List<Res> made = atOnce(4, i -> as("POST", BASE, body));
        assertThat(made).allSatisfy(r -> {
            assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
            assertThat(id(r.body())).isEqualTo(own);
        });
        assertThat(made.stream().map(r -> r.body().get("number").asString()).distinct()).hasSize(1);
        Map<String, Object> other = new LinkedHashMap<>(body);
        other.put("stone", "Another");
        refused(as("POST", BASE, other), 409, "already used");
        assertThat(call("POST", BASE, body, technician()[0]).status()).as("someone else's id").isIn(403, 409);

        List<Res> saves = atOnce(2, i -> as("PUT", BASE + "/" + own, map("revision", 1, "notes", "save " + i)));
        assertThat(saves.stream().map(Res::status)).containsExactlyInAnyOrder(200, 409);
        refused(as("PUT", BASE + "/" + own, map("revision", 1, "notes", "late")), 409, "nothing was saved");
        refused(as("PUT", BASE + "/" + own, map("notes", "late")), 400, "revision is required");
    }

    @Test
    @DisplayName("a submitted version cannot be changed, not even by SQL; a correction is a new version and the old one stays")
    void versions() {
        JsonNode s = submitted();
        String path = BASE + "/" + id(s);
        String v1 = id(s.get("version"));
        refused(as("PUT", path, map("revision", rev(s), "groups", List.of())), 409, "make a new version");
        for (String sql : List.of("UPDATE \"SalesMeasurementRow\" SET pieces = 9 WHERE \"versionId\" = ?",
                "DELETE FROM \"SalesMeasurementRow\" WHERE \"versionId\" = ?", "DELETE FROM \"SalesMeasurementGroup\" WHERE"
                        + " \"versionId\" = ?", "UPDATE \"SalesMeasurementVersion\" SET unit = 'cm' WHERE id = ?",
                "DELETE FROM \"SalesMeasurementVersion\" WHERE id = ?")) {
            assertThatThrownBy(() -> jdbc.sql(sql).param(v1).update()).as(sql).hasMessageContaining("submitted");
        }
        JsonNode q = quote(s);
        refused(as("POST", path + "/correct", map("revision", rev(s))), 400, "Write why");
        JsonNode c = ok(200, "POST", path + "/correct", map("revision", rev(s), "reason", "Landing measured again"));
        assertThat(c.get("status").asString()).isEqualTo("draft");
        assertThat(c.get("version").get("versionNo").asInt()).isEqualTo(2);
        assertThat(c.get("version").get("totals")).isEqualTo(s.get("version").get("totals"));
        List<Map<String, Object>> g = groups(c.get("version"));
        rows(g.get(0)).get(0).put("pieces", 5);
        c = ok(200, "PUT", path, map("revision", rev(c), "groups", g));
        c = ok(200, "POST", path + "/submit", map("revision", rev(c)));
        JsonNode all = ok(200, "GET", path + "/versions", null);
        assertThat(all.get(0).get("totals").get("pieces").asInt()).isEqualTo(9);
        assertThat(all.get(1).get("totals").get("pieces").asInt()).isEqualTo(8);
        assertThat(id(all.get(1))).isEqualTo(v1);

        JsonNode m = ok(200, "GET", "/sales/quotations/" + id(q), null).get("measurement");
        assertThat(m.get("versionNo").asInt()).as("the quotation keeps its version").isEqualTo(1);
        assertThat(m.get("newerVersionNo").asInt()).isEqualTo(2);

        c = ok(200, "POST", path + "/correct", map("revision", rev(c), "reason", "By mistake"));
        c = ok(200, "POST", path + "/discard-correction", map("revision", rev(c)));
        assertThat(c.get("status").asString()).isEqualTo("submitted");
        assertThat(c.get("version").get("versionNo").asInt()).isEqualTo(2);
        refused(as("POST", path + "/discard-correction", map("revision", rev(c))), 409, "no correction");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'SalesMeasurementSheet' AND \"entityId\" = ?").params(demoOrg, id(s)).query(Long.class).single())
                .as("created, submitted, quoted, corrected, saved, submitted, corrected, discarded").isEqualTo(8);
    }

    @Test
    @DisplayName("sheet and quotation statuses never change each other")
    void statuses() {
        JsonNode s = submitted();
        String quotation = id(quote(s));
        ok(200, "POST", "/sales/quotations/" + quotation + "/cancel", map("reason", "test"));
        JsonNode after = ok(200, "GET", BASE + "/" + id(s), null);
        assertThat(after.get("status").asString()).isEqualTo("submitted");
        assertThat(after.get("quoted").asBoolean()).isFalse();
        String second = id(quote(after)); // the cancelled one is out of the way
        refused(as("POST", BASE + "/" + id(s) + "/cancel", map("revision", rev(after))), 400, "Write why");
        ok(200, "POST", BASE + "/" + id(s) + "/cancel", map("revision", rev(after), "reason", "Customer withdrew"));
        assertThat(ok(200, "GET", "/sales/quotations/" + second, null).get("status").asString()).isEqualTo("draft");
        refused(as("POST", BASE + "/" + id(s) + "/submit", map("revision", rev(after) + 1)), 409, "cancelled");
    }

    @Test
    @DisplayName("a second offer is made only on purpose, under its own name; repeats and two people at once give one")
    void alternatives() {
        JsonNode s = submitted();
        String path = BASE + "/" + id(s) + "/quotation";
        List<Res> both = atOnce(3, i -> as("POST", path, quoteBody(s)));
        assertThat(both.stream().map(Res::status)).containsExactlyInAnyOrder(201, 409, 409);
        Res no = both.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
        assertThat(no.body().get("code").asString()).isEqualTo("ALREADY_QUOTED");
        assertThat(no.body().get("quotations").size()).isEqualTo(1);

        refused(as("POST", path, quoteBody(s, "alternative", true)), 400, "Give this alternative a name");
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = quoteBody(s, "alternative", true, "alternativeName", "Viscount White");
        Res first = sendKeyed(key, "POST", path, body);
        Res again = sendKeyed(key, "POST", path, body);
        assertThat(first.status()).as(first.raw().body()).isEqualTo(201);
        assertThat(id(again.body())).isEqualTo(id(first.body()));
        refused(as("POST", path, quoteBody(s, "alternative", true, "alternativeName", "viscount white")), 409, "already named");
        assertThat(first.body().get("measurement").get("others").size()).isEqualTo(1);
        assertThat(ok(200, "GET", BASE + "/" + id(s), null).get("quotations").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("a copy keeps the measurements for the same customer, site and opportunity, under a name; an edit to"
            + " another customer takes them off after a confirmation")
    void copies() {
        String site = site(customer);
        JsonNode s = submitted("siteId", site);
        String q = id(quote(s));
        JsonNode plain = ok(201, "POST", "/sales/quotations/" + q + "/duplicate", null);
        assertThat(plain.get("measurementLink").asString()).isEqualTo("no_name");
        assertThat(plain.has("measurement")).isFalse();
        assertThat(plain.get("lines").get(0).get("quantity").asDouble()).isEqualTo(4);
        JsonNode copy = ok(201, "POST", "/crm/quotations/" + q + "/duplicate", map("measurementName", "Option B"));
        assertThat(copy.get("measurementLink").asString()).isEqualTo("kept");
        assertThat(copy.get("measurement").get("differences").size()).as("tied to its own lines").isZero();
        refused(as("POST", "/sales/quotations/" + q + "/duplicate", map("measurementName", "option b")), 409, "already named");

        String c = id(copy);
        List<Map<String, Object>> lines = new ArrayList<>();
        copy.get("lines").forEach(l -> lines.add(map("id", id(l), "productId", l.get("productId").asString(), "uomId",
                l.get("uomId").asString(), "quantity", l.get("quantity").asDouble())));
        lines.getFirst().put("quantity", 9);
        JsonNode changed = ok(200, "PUT", "/sales/quotations/" + c, map("lines", lines));
        assertThat(changed.get("measurement").get("differences").get(0).get("quoted").asDouble()).isEqualTo(9);

        Res stop = as("PUT", "/sales/quotations/" + c, map("partnerId", customerB, "siteId", null));
        refused(stop, 409, "the lines stay");
        assertThat(stop.body().get("code").asString()).isEqualTo("MEASUREMENTS_REMOVED");
        JsonNode moved = ok(200, "PUT", "/sales/quotations/" + c, map("partnerId", customerB, "siteId", null,
                "removeMeasurements", true));
        assertThat(moved.has("measurement")).isFalse();
        assertThat(moved.get("lines").size()).isEqualTo(2);

        JsonNode now = ok(200, "GET", BASE + "/" + id(s), null);
        refused(as("POST", BASE + "/" + id(s) + "/customer", map("revision", rev(now), "partnerId", customerB)), 409,
                "cancel it first");
    }

    @Test
    @DisplayName("jobs start on site or in the office; creator, technician and salesperson stay apart; access follows the job")
    void jobs() {
        String[] one = technician();
        String[] two = technician();
        String[] sales = user(RoleTemplates.SALES.getFirst().permissions().toArray(String[]::new));
        Res site = call("POST", BASE, map("prospectName", "Walk-in " + sfx, "groups", List.of(group("Steps", row(2, 0.5, 4)))),
                one[0]);
        assertThat(site.status()).as(site.raw().body()).isEqualTo(201);
        assertThat(site.body().get("technicianId").asString()).isEqualTo(one[1]);
        assertThat(site.body().has("quotations")).as("no quotation shown to a technician").isFalse();
        assertThat(site.raw().body()).doesNotContainIgnoringCase("price");
        assertThat(call("POST", BASE, map("prospectName", "x", "technicianId", two[1]), one[0]).status()).isEqualTo(403);
        assertThat(call("POST", BASE, map("partnerId", customer), one[0]).status()).isEqualTo(403);

        Res office = call("POST", BASE, map("partnerId", customer, "instructions", "Both stairs", "plannedDate", "2027-01-05",
                "salespersonId", sales[1]), sales[0]);
        assertThat(office.status()).as(office.raw().body()).isEqualTo(201);
        assertThat(office.body().get("technicianId").isNull()).as("unassigned").isTrue();
        String path = BASE + "/" + id(office.body());
        assertThat(call("GET", path, null, one[0]).status()).isEqualTo(404);
        refused(call("POST", path + "/assign", map("revision", 1, "technicianId", tokenless()), sales[0]), 400, "cannot measure");
        JsonNode j = call("POST", path + "/assign", map("revision", 1, "technicianId", one[1]), sales[0]).body();
        Res measured = call("PUT", path, map("revision", rev(j), "groups", List.of(group("Steps", row(2, 0.5, 4)))), one[0]);
        assertThat(measured.status()).as(measured.raw().body()).isEqualTo(200);
        j = call("POST", path + "/assign", map("revision", rev(measured.body()), "technicianId", two[1]), sales[0]).body();
        assertThat(call("GET", path, null, one[0]).status()).as("no longer their job").isEqualTo(404);
        JsonNode seen = call("GET", path, null, two[0]).body();
        assertThat(seen.get("createdById").asString()).isEqualTo(sales[1]);
        assertThat(seen.get("technicianId").asString()).isEqualTo(two[1]);
        assertThat(seen.get("salespersonId").asString()).isEqualTo(sales[1]);
        assertThat(seen.get("version").get("groups").get(0).get("rows").get(0).get("measuredById").asString()).as(
                "who measured stays").isEqualTo(one[1]);
        assertThat(call("GET", BASE, null, two[0]).body().get("meta").get("total").asInt()).isEqualTo(1);
        refused(call("PUT", path, map("revision", rev(seen), "salespersonId", two[1]), two[0]), 400, "Use assign");
    }

    String tokenless() {
        return user("product:read")[1];
    }

    @Test
    @DisplayName("a prospect's customer is suggested by phone or name and linked only by a person")
    void customers() {
        String phone = "0774" + digits();
        String known = partner("Kato " + sfx, phone);
        JsonNode s = ok(201, "POST", BASE, map("prospectName", "Mr. Kato " + sfx, "prospectPhone", "+256 " + phone.substring(1)));
        JsonNode m = ok(200, "GET", BASE + "/" + id(s) + "/customer-matches", null);
        assertThat(m.size()).isEqualTo(1);
        assertThat(id(m.get(0))).isEqualTo(known);
        assertThat(ok(200, "GET", BASE + "/" + id(s), null).get("partnerId").isNull()).isTrue();
        refused(as("POST", BASE + "/" + id(s) + "/customer", map("revision", 1, "partnerId", known, "siteId", site(customer))),
                400, "does not belong");
        assertThat(ok(200, "POST", BASE + "/" + id(s) + "/customer", map("revision", 1, "partnerId", known)).get("partnerId")
                .asString()).isEqualTo(known);
        refused(as("POST", BASE, map("groups", List.of())), 400, "Choose the customer or write their name");
    }

    @Test
    @DisplayName("the field app gets the stones, and the customers only with the right to choose one")
    void lists() {
        String[] plain = technician();
        JsonNode l = call("GET", BASE + "/lists", null, plain[0]).body();
        assertThat(l.get("customers").isNull()).isTrue();
        assertThat(l.get("stones").toString()).contains(slab).doesNotContain(skirting).doesNotContain("rice");
        String mine = UUID.randomUUID().toString();
        refused(call("POST", BASE, map("id", mine, "partnerId", customer), plain[0]), 403, "sales links the customer");

        String[] trusted = user("sales:measurement:read", "sales:measurement:write", "sales:measurement:customers");
        String supplier = partner("Measure supplier " + sfx, "0775" + digits());
        jdbc.sql("UPDATE \"Partner\" SET \"isCustomer\" = false WHERE id = ?").params(supplier).update();
        String held = partner("Measure held " + sfx, "0776" + digits());
        jdbc.sql("UPDATE \"Partner\" SET \"suspendedAt\" = now(), \"suspendedReason\" = 'secret' WHERE id = ?").params(held).update();
        JsonNode c = call("GET", BASE + "/lists", null, trusted[0]).body().get("customers");
        assertThat(c.toString()).contains(customer).doesNotContain(supplier).doesNotContain(held);
        assertThat(c.get(0).propertyNames()).containsExactlyInAnyOrder("id", "name", "phone");
        Res no = call("POST", BASE, map("partnerId", held), trusted[0]);
        refused(no, 400, "can no longer be chosen");
        assertThat(no.raw().body()).doesNotContain("secret");
        refused(call("POST", BASE, map("partnerId", supplier), trusted[0]), 400, "can no longer be chosen");
        refused(call("POST", BASE, map("partnerId", customer, "siteId", site(customer)), trusted[0]), 403, "sales links");

        JsonNode s = call("POST", BASE, map("partnerId", customer, "stone", "Slab", "stoneProductId", slab, "thickness", "20"),
                trusted[0]).body();
        assertThat(s.get("partnerId").asString()).isEqualTo(customer);
        // An existing job keeps the customer it has
        refused(call("PUT", BASE + "/" + id(s), map("revision", rev(s), "partnerId", customerB), trusted[0]), 403, "sales links");
        assertThat(call("GET", BASE + "/lists", null, otherToken).raw().body()).doesNotContain(slab).doesNotContain(customer);
    }

    @Test
    @DisplayName("stone and thickness: kept, checked, and the product goes when the words change without it")
    void stone() {
        refused(as("POST", BASE, map("prospectName", "X", "thickness", "25")), 400, "thickness must be one of");
        JsonNode s = ok(201, "POST", BASE, map("prospectName", "X", "stone", "Slab", "stoneProductId", slab, "thickness", "unsure"));
        assertThat(s.get("stoneProductId").asString()).isEqualTo(slab);
        assertThat(s.get("thickness").asString()).isEqualTo("unsure");
        // An app that knows neither field changes only the notes
        s = ok(200, "PUT", BASE + "/" + id(s), map("revision", rev(s), "stone", "Slab", "notes", "n"));
        assertThat(s.get("stoneProductId").asString()).isEqualTo(slab);
        assertThat(s.get("thickness").asString()).isEqualTo("unsure");
        s = ok(200, "PUT", BASE + "/" + id(s), map("revision", rev(s), "stone", "Other", "thickness", "30"));
        assertThat(s.get("stoneProductId").isNull()).isTrue();
        assertThat(s.get("thickness").asString()).isEqualTo("30");
        // Not sold by the square metre, or gone: the words stay
        s = ok(200, "PUT", BASE + "/" + id(s), map("revision", rev(s), "stone", "Skirting", "stoneProductId", skirting));
        assertThat(s.get("stone").asString()).isEqualTo("Skirting");
        assertThat(s.get("stoneProductId").isNull()).isTrue();
    }

    @Test
    @DisplayName("skirting: only the chosen rows, along the chosen side, shown and not stored")
    void skirting() {
        JsonNode s = ok(201, "POST", BASE, map("partnerId", customer, "groups", List.of(group("Steps", row(1.87, 0.44, 5),
                row(1.00, 1.93, 1), row(2.15, 0.37, 1)))));
        JsonNode rows = s.get("version").get("groups").get(0).get("rows");
        String path = BASE + "/" + id(s);
        refused(as("POST", path + "/skirting-preview", map("width", 0.15, "rowIds", List.of(id(rows.get(1))))), 400,
                "Choose the running side of 1 * 1.93");
        JsonNode p = ok(200, "POST", path + "/skirting-preview", map("width", 0.15, "rowIds", List.of(id(rows.get(0)))));
        assertThat(p.get("groups").get(0).get("rows").size()).isEqualTo(1);
        assertThat(p.get("groups").get(0).get("totals").get("run").asDouble()).isEqualTo(9.35);
        assertThat(ok(200, "GET", path, null).get("version").get("groups").size()).as("nothing stored").isEqualTo(1);

        List<Map<String, Object>> g = groups(s.get("version"));
        g.addAll(groups(p));
        s = ok(200, "PUT", path, map("revision", rev(s), "groups", g));
        JsonNode made = s.get("version").get("groups").get(1).get("rows").get(0);
        assertThat(made.get("sourceRowId").asString()).isEqualTo(id(s.get("version").get("groups").get(0).get("rows").get(0)));
        // the step changes: its skirting is not touched
        g = groups(s.get("version"));
        rows(g.get(0)).get(0).put("sideA", 1.5);
        s = ok(200, "PUT", path, map("revision", rev(s), "groups", g));
        assertThat(s.get("version").get("groups").get(1).get("rows").get(0).get("sideA").asDouble()).isEqualTo(1.87);
    }

    Res photo(String path, byte[] bytes, String token) throws Exception {
        String b = "x" + UUID.randomUUID();
        byte[] head = ("--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"stairs.jpg\"\r\nContent-Type:"
                + " image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + b + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = java.nio.ByteBuffer.allocate(head.length + bytes.length + tail.length).put(head).put(bytes).put(tail)
                .array();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Authorization", "Bearer " + token).header("Content-Type", "multipart/form-data; boundary=" + b)
                .POST(HttpRequest.BodyPublishers.ofByteArray(all)).build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), mapper.readTree(r.body()), r);
    }

    /** What {@code userId} was told about the sheet, oldest first: title | body. */
    List<String> told(String userId, JsonNode sheet) {
        return jdbc.sql("SELECT title || ' | ' || body FROM \"Notification\" WHERE \"organizationId\" = ? AND \"userId\" = ? AND"
                + " payload ->> 'entityId' = ? AND payload ->> 'href' = ? AND channel = 'in_app' ORDER BY \"createdAt\"")
                .params(demoOrg, userId, id(sheet), "/sales/measurements/" + id(sheet)).query(String.class).list();
    }

    static JsonNode good(Res r, int status) {
        assertThat(r.status()).as(r.raw().body()).isEqualTo(status);
        return r.body();
    }

    @Test
    @DisplayName("sales sends a sheet back with a question: a new version, answered or corrected by the technician; each is"
            + " told, and nobody hears of what they did themselves")
    void question() {
        String[] tech = technician();
        String[] sales = user(RoleTemplates.SALES.getFirst().permissions().toArray(String[]::new));
        JsonNode s = good(call("POST", BASE, map("partnerId", customer, "technicianId", tech[1], "salespersonId", sales[1],
                "plannedDate", "2027-01-05", "groups", List.of(group("Steps", row(2, 0.5, 4), row(1.8, 0.5, 3)))), sales[0]), 201);
        String path = BASE + "/" + id(s);
        s = good(call("POST", path + "/submit", map("revision", rev(s)), tech[0]), 200);
        assertThat(told(tech[1], s)).singleElement().asString().startsWith("New job to measure").contains("planned 2027-01-05");
        assertThat(told(sales[1], s)).singleElement().asString().startsWith("Measurements to quote").contains("Measure buyer");
        String asked = s.get("version").get("groups").get(0).get("rows").get(1).get("id").asString();

        Map<String, Object> ask = map("revision", rev(s), "question", "Row 2 looks short", "rowIds", List.of(asked));
        assertThat(call("POST", path + "/send-back", ask, tech[0]).status()).as("only sales asks").isEqualTo(403);
        refused(call("POST", path + "/send-back", map("revision", rev(s)), sales[0]), 400, "Write what");
        refused(call("POST", path + "/send-back", map("revision", rev(s), "question", "x", "rowIds", List.of("other")), sales[0]),
                400, "not on this sheet");
        JsonNode b = good(call("POST", path + "/send-back", ask, sales[0]), 200);
        refused(call("POST", path + "/send-back", ask, sales[0]), 409, "Someone else changed");
        assertThat(b.get("status").asString()).isEqualTo("draft");
        assertThat(b.get("sentBack").asBoolean()).isTrue();
        assertThat(b.get("version").get("versionNo").asInt()).isEqualTo(2);
        assertThat(b.get("version").get("correctionReason").asString()).isEqualTo("Row 2 looks short");
        assertThat(b.get("version").get("askedByName").asString()).isNotBlank();
        assertThat(b.get("version").get("askedRows")).singleElement().satisfies(r -> {
            assertThat(r.get("group").asString()).isEqualTo("Steps");
            assertThat(r.get("row").asInt()).isEqualTo(2);
            assertThat(r.get("sideA").asDouble()).isEqualTo(1.8);
        });
        assertThat(told(tech[1], s)).last().asString().isEqualTo("Question about " + s.get("number").asString()
                + " | Row 2 looks short");

        refused(call("POST", path + "/discard-correction", map("revision", rev(b)), tech[0]), 403, "write an answer");
        refused(call("POST", path + "/submit", map("revision", rev(b)), tech[0]), 400, "Nothing was changed");
        JsonNode done = good(call("POST", path + "/submit", map("revision", rev(b), "answer", "Measured twice, it is right"),
                tech[0]), 200);
        assertThat(done.get("sentBack").asBoolean()).isFalse();
        assertThat(done.get("version").get("answer").asString()).isEqualTo("Measured twice, it is right");
        assertThat(told(sales[1], s)).last().asString().startsWith("Corrected measurements").contains("Answer: Measured twice");

        // The second question is answered by a new size, without words
        b = good(call("POST", path + "/send-back", map("revision", rev(done), "question", "And row 1?"), sales[0]), 200);
        assertThat(b.get("version").get("askedRows")).isEmpty();
        List<Map<String, Object>> g = groups(b.get("version"));
        rows(g.get(0)).get(0).put("sideA", 2.1);
        b = good(call("PUT", path, map("revision", rev(b), "groups", g), tech[0]), 200);
        assertThat(b.get("sentBack").asBoolean()).as("saving keeps the question").isTrue();
        done = good(call("POST", path + "/submit", map("revision", rev(b)), tech[0]), 200);

        // The technician finds a mistake of their own; sales may take a question back
        b = good(call("POST", path + "/correct", map("revision", rev(done), "reason", "Forgot the landing"), tech[0]), 200);
        assertThat(b.get("sentBack").asBoolean()).isFalse();
        assertThat(told(sales[1], s)).last().asString().startsWith("Being corrected").endsWith("| Forgot the landing");
        done = good(call("POST", path + "/discard-correction", map("revision", rev(b)), tech[0]), 200);
        b = good(call("POST", path + "/send-back", map("revision", rev(done), "question", "?"), sales[0]), 200);
        done = good(call("POST", path + "/discard-correction", map("revision", rev(b)), sales[0]), 200);

        good(call("POST", path + "/quotation", map("revision", rev(done), "groups", List.of(map("groupId", id(done.get("version")
                .get("groups").get(0)), "productId", slab, "billBy", "area"))), sales[0]), 201);
        assertThat(told(tech[1], s)).last().asString().startsWith("Quoted: ").doesNotContain("QT-");
        assertThat(told(tech[1], s)).hasSize(5);
        assertThat(told(sales[1], s)).hasSize(4);
    }

    @Test
    @DisplayName("a job without a salesperson is announced to those who quote, without the customer; the list tells when it"
            + " was first submitted and first quoted")
    void arrival() {
        String[] tech = technician();
        String[] sales = user(RoleTemplates.SALES.getFirst().permissions().toArray(String[]::new));
        JsonNode s = good(call("POST", BASE, map("prospectName", "Secret " + sfx, "groups", List.of(group("Steps", row(2, 0.5,
                4)))), tech[0]), 201);
        assertThat(told(tech[1], s)).as("their own job").isEmpty();
        assertThat(s.get("firstSubmittedAt").isNull()).isTrue();
        String path = BASE + "/" + id(s);
        s = good(call("POST", path + "/submit", map("revision", rev(s)), tech[0]), 200);
        String first = s.get("firstSubmittedAt").asString();
        assertThat(told(sales[1], s)).singleElement().asString().startsWith("Measurements to quote").doesNotContain("Secret");
        s = ok(200, "POST", path + "/assign", map("revision", rev(s), "salespersonId", sales[1]));
        assertThat(told(sales[1], s)).last().asString().contains("Secret");
        refused(as("POST", path + "/send-back", map("revision", rev(ok(200, "POST", path + "/assign", map("revision", rev(s),
                "technicianId", null))), "question", "x")), 400, "Choose who measures");
        s = ok(200, "GET", path, null);
        s = ok(200, "POST", path + "/customer", map("revision", rev(s), "partnerId", customer));
        s = ok(200, "POST", path + "/correct", map("revision", rev(s), "reason", "Again"));
        s = ok(200, "POST", path + "/submit", map("revision", rev(s)));
        assertThat(s.get("firstSubmittedAt").asString()).as("counts from the first time").isEqualTo(first);
        assertThat(s.get("firstQuotedAt").isNull()).isTrue();
        ok(201, "POST", path + "/quotation", map("revision", rev(s), "groups", List.of(map("groupId", id(s.get("version")
                .get("groups").get(0)), "productId", slab, "billBy", "area"))));
        assertThat(ok(200, "GET", BASE + "?q=" + s.get("number").asString(), null).get("data").get(0).get("firstQuotedAt")
                .isNull()).isFalse();
    }

    @Test
    @DisplayName("photos: pictures only, a repeat gives the same one, only the job's people, none after submitting")
    void photos() throws Exception {
        JsonNode s = draft();
        String path = BASE + "/" + id(s) + "/photos";
        byte[] jpeg = new byte[64];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        assertThat(photo(path, "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8), adminToken).status()).isEqualTo(400);
        assertThat(photo(path, jpeg, technician()[0]).status()).isEqualTo(404);
        photo(path, jpeg, adminToken);
        Res again = photo(path, jpeg, adminToken);
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
        assertThat(again.body().get("photos").size()).isEqualTo(1);
        JsonNode sent = ok(200, "POST", BASE + "/" + id(s) + "/submit", map("revision", rev(s)));
        assertThat(photo(path, jpeg, adminToken).status()).isEqualTo(409);
        assertThat(as("DELETE", path + "/" + id(sent.get("photos").get(0)), null).status()).isEqualTo(409);
    }

    @Test
    @DisplayName("bad content is refused as a whole")
    void validation() {
        for (Object bad : List.of(row(0, 1, 1), row(1, -1, 1), row(1, 1, 0), row(1.23456, 1, 1), map("sideA", "x", "sideB", 1),
                map("sideA", 1, "sideB", 1, "pieces", 1.5), map("sideA", 1, "sideB", 1, "runSide", "c"))) {
            assertThat(as("POST", BASE, map("partnerId", customer, "groups", List.of(group("Steps", bad)))).status()).as(
                    bad.toString()).isEqualTo(400);
        }
        assertThat(as("POST", BASE, map("partnerId", customer, "unit", "ft")).status()).isEqualTo(400);
        assertThat(as("POST", BASE + "/parse", map("text", "1.2*1\n".repeat(10_000))).status()).isEqualTo(400);
        assertThat(as("PUT", "/sales/settings", map("measurementOfflineDays", 61)).status()).isEqualTo(400);
        assertThat(ok(200, "GET", "/sales/settings", null).get("measurementOfflineDays").asInt()).isEqualTo(14);
        JsonNode counted = ok(201, "POST", BASE, map("partnerId", customer, "groups", List.of(group("Steps", map("sideA", 1,
                "sideB", 1)))));
        assertThat(counted.get("version").get("totals").get("inferred").asInt()).as("no number sent").isEqualTo(1);
        refused(as("POST", BASE + "/" + id(draft("groups", List.of())) + "/submit", map("revision", 1)), 400,
                "no measurements");
    }

    @Test
    @DisplayName("every route needs its permission, and another company sees nothing")
    void access() {
        assertThat(assertAuthorizationMatrix(SalesMeasurementController.class)).isEqualTo(20);
        JsonNode s = submitted();
        assertThat(call("GET", BASE + "/" + id(s), null, otherToken).status()).isEqualTo(404);
        assertThat(call("GET", BASE + "/" + id(s) + "/versions", null, otherToken).status()).isEqualTo(404);
        assertThat(call("POST", BASE + "/" + id(s) + "/quotation", quoteBody(s), otherToken).status()).isEqualTo(404);
        assertThat(call("POST", BASE + "/" + id(s) + "/cancel", map("revision", rev(s), "reason", "x"), otherToken).status())
                .isEqualTo(404);
        assertThat(call("GET", BASE, null, otherToken).raw().body()).doesNotContain(id(s));
    }
}
