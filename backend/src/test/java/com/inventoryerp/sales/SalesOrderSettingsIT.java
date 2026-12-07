package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Sales Order settings (V833, owner decision 2026-12-07): Delivery % by lines or by value, the fleet button, a "No tax"
 * line choice, the unsaved-changes guard, and D1 — a maximum discount per role, taken from the roles of the person who
 * last saved the order's lines (highest of several; replaces the company-wide limit; approvers are not limited).
 */
class SalesOrderSettingsIT extends SaleTestBase {

    record SalesUser(String id, String token) {}

    @AfterEach
    void defaults() {
        ok(200, "PUT", "/sales/settings", Map.of("roleDiscountLimits", List.of(), "orderDeliveryProgressBasis", "lines",
                "orderLineNoTaxOption", false, "orderFleetDeliveryButton", false, "orderUnsavedGuard", true,
                "orderMaxDiscountPercent", 10, "orderApprovalAmount", 0, "orderApprovalAlways", false));
    }

    /** A user with a fresh role holding {@code permissions}; returns the user and the role id via {@link #roleOf}. */
    SalesUser salesUser(String name, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + " " + sfx, permissions).update();
        String email = name + "-" + sfx + "@demo.test";
        String id = createUser(demoOrg, email, "Limits@12345", role);
        return new SalesUser(id, login("DEMO", email, "Limits@12345"));
    }

    String roleOf(SalesUser u) {
        return jdbc.sql("SELECT \"A\" FROM \"_UserRoles\" WHERE \"B\" = ? LIMIT 1").param(u.id()).query(String.class)
                .single();
    }

    static final String[] SELLER = {"sales:order:read", "sales:order:read_all", "sales:order:write", "sales:order:confirm"};

    Map<String, Object> discounted(String c, double discount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("branchId", branch);
        body.put("partnerId", c);
        body.put("lines", List.of(Map.of("productId", goods, "quantity", 2, "unitPrice", 100, "discountPercent", discount,
                "taxId", vat)));
        return body;
    }

    JsonNode by(SalesUser u, int status, String method, String path, Object body) {
        Res r = call(method, path, body, u.token());
        assertThat(r.status()).as(method + " " + path + " → " + r.raw().body()).isEqualTo(status);
        return r.body();
    }

    static List<String> reasons(JsonNode o) {
        List<String> out = new ArrayList<>();
        if (o.get("approvalReasons") != null) {
            o.get("approvalReasons").forEach(r -> out.add(r.asString()));
        }
        return out;
    }

    void limits(Object... roleAndPercent) {
        List<Map<String, Object>> l = new ArrayList<>();
        for (int i = 0; i < roleAndPercent.length; i += 2) {
            l.add(Map.of("roleId", roleAndPercent[i], "maxDiscountPercent", roleAndPercent[i + 1]));
        }
        ok(200, "PUT", "/sales/settings", Map.of("roleDiscountLimits", l));
    }

    // ------------------------------------------------------------------ settings

    @Test
    @DisplayName("new settings: defaults, validation, 403 without sales:configure")
    void settingsFields() {
        JsonNode s = ok(200, "GET", "/sales/settings", null);
        assertThat(s.get("orderDeliveryProgressBasis").asString()).isEqualTo("lines");
        assertThat(s.get("orderFleetDeliveryButton").asBoolean()).isFalse();
        assertThat(s.get("orderLineNoTaxOption").asBoolean()).isFalse();
        assertThat(s.get("orderUnsavedGuard").asBoolean()).isTrue();
        assertThat(s.get("roleDiscountLimits").isArray()).isTrue();

        JsonNode saved = ok(200, "PUT", "/sales/settings", Map.of("orderDeliveryProgressBasis", "value",
                "orderFleetDeliveryButton", true, "orderUnsavedGuard", false));
        assertThat(saved.get("orderDeliveryProgressBasis").asString()).isEqualTo("value");
        assertThat(saved.get("orderFleetDeliveryButton").asBoolean()).isTrue();
        assertThat(saved.get("orderUnsavedGuard").asBoolean()).isFalse();

        Res bad = as("PUT", "/sales/settings", Map.of("orderDeliveryProgressBasis", "quantity"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(message(bad)).isEqualTo("orderDeliveryProgressBasis must be one of: lines, value");

        String reader = user("set-reader", null, "sales:order:read");
        assertThat(call("PUT", "/sales/settings", Map.of("orderUnsavedGuard", true), reader).status()).isEqualTo(403);
        assertThat(call("GET", "/sales/settings", null, reader).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("role limits: replace set, unknown / other-organization role 404, out of range 400, tenant isolation")
    void roleLimitsCrud() {
        SalesUser a = salesUser("lim-a", SELLER);
        SalesUser b = salesUser("lim-b", SELLER);
        limits(roleOf(a), 5, roleOf(b), 25);
        JsonNode s = ok(200, "GET", "/sales/settings", null);
        assertThat(s.get("roleDiscountLimits").size()).isEqualTo(2);
        assertThat(s.get("roleDiscountLimits").toString()).contains(roleOf(a), "lim-a " + sfx);

        limits(roleOf(b), 30); // a full replacement
        s = ok(200, "GET", "/sales/settings", null);
        assertThat(s.get("roleDiscountLimits").size()).isEqualTo(1);
        assertThat(s.get("roleDiscountLimits").get(0).get("maxDiscountPercent").asDouble()).isEqualTo(30);

        Res unknown = as("PUT", "/sales/settings", Map.of("roleDiscountLimits", List.of(Map.of("roleId",
                UUID.randomUUID().toString(), "maxDiscountPercent", 5))));
        assertThat(unknown.status()).isEqualTo(404);
        assertThat(message(unknown)).isEqualTo("Role not found");
        Res range = as("PUT", "/sales/settings", Map.of("roleDiscountLimits", List.of(Map.of("roleId", roleOf(a),
                "maxDiscountPercent", 101))));
        assertThat(range.status()).isEqualTo(400);
        assertThat(message(range)).isEqualTo("maxDiscountPercent is out of range");
        // the refused requests changed nothing
        assertThat(ok(200, "GET", "/sales/settings", null).get("roleDiscountLimits").size()).isEqualTo(1);

        // another organization neither sees these limits nor can name this organization's roles
        Res other = call("GET", "/sales/settings", null, otherToken);
        assertThat(other.status()).isEqualTo(200);
        assertThat(other.body().get("roleDiscountLimits").toString()).doesNotContain(roleOf(b));
        Res foreign = call("PUT", "/sales/settings", Map.of("roleDiscountLimits", List.of(Map.of("roleId", roleOf(b),
                "maxDiscountPercent", 50))), otherToken);
        assertThat(foreign.status()).isEqualTo(404);
    }

    // ------------------------------------------------------------------ D1: discount limit per role

    @Test
    @DisplayName("D1: a role limit replaces the company limit, both lower (5 %) and higher (25 %)")
    void roleLimitReplacesCompanyLimit() {
        SalesUser low = salesUser("lim-low", SELLER);
        SalesUser high = salesUser("lim-high", SELLER);
        SalesUser plain = salesUser("lim-plain", SELLER);
        limits(roleOf(low), 5, roleOf(high), 25);

        JsonNode o1 = by(low, 201, "POST", "/sales/orders", discounted(customer(), 6));
        assertThat(reasons(o1)).contains("Discount 6% exceeds the 5% limit");
        assertThat(o1.get("approvalStatus").asString()).isEqualTo("required");

        JsonNode o2 = by(high, 201, "POST", "/sales/orders", discounted(customer(), 20));
        assertThat(reasons(o2)).noneMatch(r -> r.startsWith("Discount"));
        assertThat(o2.get("approvalStatus").asString()).isEqualTo("not_required");

        // no role limit: the company-wide 10 %
        JsonNode o3 = by(plain, 201, "POST", "/sales/orders", discounted(customer(), 12));
        assertThat(reasons(o3)).contains("Discount 12% exceeds the 10% limit");
        JsonNode o4 = by(plain, 201, "POST", "/sales/orders", discounted(customer(), 8));
        assertThat(reasons(o4)).noneMatch(r -> r.startsWith("Discount"));
    }

    @Test
    @DisplayName("D1: with several roles the highest limit counts")
    void highestRoleWins() {
        SalesUser u = salesUser("lim-two", SELLER);
        String second = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(second, demoOrg, "lim-second " + sfx, new String[] {})
                .update();
        jdbc.sql("INSERT INTO \"_UserRoles\" (\"A\", \"B\") VALUES (?, ?)").params(second, u.id()).update();
        limits(roleOf(u), 5, second, 25);
        JsonNode o = by(u, 201, "POST", "/sales/orders", discounted(customer(), 20));
        assertThat(reasons(o)).noneMatch(r -> r.startsWith("Discount"));
        assertThat(o.get("discountLimitPercent").asDouble()).isEqualTo(25);
    }

    @Test
    @DisplayName("D1: the limit of who last saved the lines holds when someone else confirms; a re-save by another user"
            + " applies theirs")
    void limitOfTheLastSaver() {
        SalesUser high = salesUser("lim-saver", SELLER);
        SalesUser low = salesUser("lim-confirmer", SELLER);
        limits(roleOf(high), 25, roleOf(low), 5);
        JsonNode o = by(high, 201, "POST", "/sales/orders", discounted(customer(), 20));
        String id = o.get("id").asString();
        assertThat(o.get("approvalStatus").asString()).isEqualTo("not_required");

        // a header-only save by the 5 % user (notes) keeps the saver's 25 %
        JsonNode noted = by(low, 200, "PUT", "/sales/orders/" + id, Map.of("notes", "call first"));
        assertThat(noted.get("discountLimitPercent").asDouble()).isEqualTo(25);
        assertThat(noted.get("approvalStatus").asString()).isEqualTo("not_required");

        // the 5 % user saves the lines: their limit applies now
        JsonNode resaved = by(low, 200, "PUT", "/sales/orders/" + id, Map.of("lines", discounted(customer(), 20).get(
                "lines")));
        assertThat(resaved.get("discountLimitPercent").asDouble()).isEqualTo(5);
        assertThat(reasons(resaved)).contains("Discount 20% exceeds the 5% limit");
        assertThat(resaved.get("approvalStatus").asString()).isEqualTo("required");

        // and a third order saved by the 25 % user confirms when the 5 % user confirms it (no approval needed)
        String other = by(high, 201, "POST", "/sales/orders", discounted(customer(), 20)).get("id").asString();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + low.token());
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        Res confirmed = call("POST", "/sales/orders/" + other + "/confirm", null, h);
        assertThat(confirmed.status()).as(confirmed.raw().body()).isEqualTo(200);
        assertThat(sale(other).get("status").asString()).isEqualTo("confirmed");
    }

    @Test
    @DisplayName("D1: the preview's approval reasons are the save's (the previewing user's limit)")
    void previewUsesTheUsersLimit() {
        SalesUser low = salesUser("lim-preview", SELLER);
        limits(roleOf(low), 5);
        Map<String, Object> body = discounted(customer(), 7);
        JsonNode preview = by(low, 200, "POST", "/sales/orders/preview", body);
        JsonNode saved = by(low, 201, "POST", "/sales/orders", body);
        assertThat(reasons(preview)).contains("Discount 7% exceeds the 5% limit");
        assertThat(reasons(preview)).isEqualTo(reasons(saved));
    }

    // ------------------------------------------------------------------ "No tax"

    @Test
    @DisplayName("No tax: switching it on creates one EXEMPT tax; an exempt line is untaxed on the order and its invoice")
    void noTaxLine() {
        String exempt = ok(200, "PUT", "/sales/settings", Map.of("orderLineNoTaxOption", true)).get("exemptTaxId")
                .asString();
        ok(200, "PUT", "/sales/settings", Map.of("orderLineNoTaxOption", true));
        assertThat(count("SELECT count(*) FROM \"Tax\" WHERE \"organizationId\" = ? AND code = 'EXEMPT' AND"
                + " \"deletedAt\" IS NULL", demoOrg)).isEqualTo(1);
        ok(200, "PUT", "/sales/settings", Map.of("requireLineTax", true));
        try {
            // a service product whose own tax is VAT 18 %: an empty line tax would take it
            String service = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                    + " \"costPrice\", \"trackInventory\", \"invoicePolicy\", \"taxId\", \"categoryId\", \"updatedAt\") VALUES"
                    + " (?, ?, ?, ?, 'service'::\"ProductType\", 1000, 0, false, 'ordered', ?, ?, now())").params(service,
                            demoOrg, "NT-" + sfx, "No tax service " + sfx, vat, category).update();
            Map<String, Object> body = Map.of("partnerId", customer(), "branchId", branch, "lines", List.of(Map.of(
                    "productId", service, "quantity", 3, "taxId", exempt)));
            JsonNode preview = ok(200, "POST", "/sales/orders/preview", body);
            JsonNode o = ok(201, "POST", "/sales/orders", body);
            assertThat(o.get("taxAmount").asDouble()).isZero();
            assertThat(o.get("total").asDouble()).isEqualTo(3000);
            assertThat(preview.get("total").asDouble()).isEqualTo(o.get("total").asDouble());
            assertThat(o.get("lines").get(0).get("taxId").asString()).isEqualTo(exempt);

            String so = o.get("id").asString();
            assertThat(call("POST", "/sales/orders/" + so + "/confirm", null, key(adminToken)).status()).isEqualTo(200);
            Res inv = call("POST", "/sales/orders/" + so + "/invoices", Map.of("mode", "regular"), key(adminToken));
            assertThat(inv.status()).as(inv.raw().body()).isEqualTo(200);
            String invId = inv.body().get("id").asString();
            assertThat(inv.body().get("totalAmount").asDouble()).isEqualTo(3000);
            assertThat(new BigDecimal(jdbc.sql("SELECT COALESCE(sum(\"taxAmount\"), 0)::text FROM \"DocumentLine\" WHERE"
                    + " \"documentId\" = ?").param(invId).query(String.class).single())).isZero();
            ok(200, "POST", "/invoices/" + invId + "/post", null);
        } finally {
            ok(200, "PUT", "/sales/settings", Map.of("requireLineTax", false));
        }
    }

    // ------------------------------------------------------------------ Delivery % basis

    @Test
    @DisplayName("Delivery %: by lines = mean of line %, by value = weighted by net line value")
    void deliveryBasis() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("branchId", branch);
        body.put("partnerId", customer());
        body.put("lines", List.of(Map.of("productId", goods, "quantity", 100, "unitPrice", 10, "taxId", vat),
                Map.of("productId", goods, "quantity", 2, "unitPrice", 1000, "taxId", vat)));
        String id = ok(201, "POST", "/sales/orders", body).get("id").asString();
        JsonNode lines = sale(id).get("lines");
        // the delivered projections: line 1 half (50 of 100, value 1,000), line 2 complete (2 of 2, value 2,000)
        jdbc.sql("UPDATE \"SalesOrderLine\" SET \"qtyDelivered\" = 50 WHERE id = ?").param(lines.get(0).get("id")
                .asString()).update();
        jdbc.sql("UPDATE \"SalesOrderLine\" SET \"qtyDelivered\" = 2 WHERE id = ?").param(lines.get(1).get("id")
                .asString()).update();

        JsonNode byLines = sale(id).get("deliveryProgress");
        assertThat(byLines.get("basis").asString()).isEqualTo("lines");
        assertThat(byLines.get("ratio").asDouble()).isEqualTo(0.75);
        assertThat(byLines.get("linesComplete").asInt()).isEqualTo(1);
        assertThat(byLines.get("linesTotal").asInt()).isEqualTo(2);

        ok(200, "PUT", "/sales/settings", Map.of("orderDeliveryProgressBasis", "value"));
        JsonNode byValue = sale(id).get("deliveryProgress");
        assertThat(byValue.get("basis").asString()).isEqualTo("value");
        assertThat(byValue.get("ratio").asDouble()).isEqualTo(0.8333);
    }
}
