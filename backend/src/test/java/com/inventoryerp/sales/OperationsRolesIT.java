package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.kernel.common.BusinessZone;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * The operations role templates (V854) are enough for the work they are named after, and only for that: a user holding
 * just the Sales Cashier (Warehouse) permissions does the counter's (store's) day and is refused the other's and the
 * second person's steps.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OperationsRolesIT extends SaleTestBase {

    private String as(String template) {
        RoleTemplates.Template t = RoleTemplates.OPERATIONS.stream().filter(r -> r.name().equals(template)).findFirst()
                .orElseThrow();
        return user(template.toLowerCase().replace(' ', '-') + rnd(), branch, t.permissions().toArray(String[]::new));
    }

    private JsonNode done(String token, String path, Object body) {
        Res r = call("POST", path, body, key(token));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isBetween(200, 299);
        return r.body();
    }

    private void refused(String token, String path, Object body) {
        Res r = call("POST", path, body, key(token));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isEqualTo(403);
    }

    @Test
    @DisplayName("V854 gives an existing organization both templates once, as editable roles, and keeps a role that"
            + " already has the name")
    void migrated() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V854__operations_role_templates.sql"));
        // DEMO is seeded after the migrations ran, so it stands for an organization that existed before this one.
        jdbc.sql("DELETE FROM \"Role\" WHERE \"organizationId\" = ? AND name IN ('Sales Cashier', 'Warehouse')")
                .param(demoOrg).update();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, 'Warehouse', false, ARRAY['product:read'], now())")
                .params(UUID.randomUUID().toString(), demoOrg).update();
        jdbc.sql(sql).update();
        jdbc.sql(sql).update();
        String stored = "SELECT array_to_string(permissions, ',') FROM \"Role\" WHERE \"organizationId\" = ? AND name = ?"
                + " AND NOT \"isSystem\"";
        assertThat(jdbc.sql(stored).params(demoOrg, "Sales Cashier").query(String.class).single())
                .isEqualTo(String.join(",", RoleTemplates.OPERATIONS.get(0).permissions()));
        assertThat(jdbc.sql(stored).params(demoOrg, "Warehouse").query(String.class).single()).isEqualTo("product:read");
    }

    @Test
    @DisplayName("Sales Cashier: a paid direct sale, a credit one and its later receipt; no void, refund or stock work")
    void cashier() {
        String cashier = as("Sales Cashier");
        String[] till = new String[1];
        inTenant(() -> till[0] = accounts.ensureByCode("10" + rnd(), "Counter cash " + sfx, "cash", null));
        String mode = ok(201, "POST", "/accounts/pos-payment-methods", Map.of("code", "OR" + rnd(), "label", "Counter "
                + sfx, "kind", "cash", "accountId", till[0])).get("id").asString();
        String c = customer();
        // the lists the sale form loads
        for (String list : List.of("/taxes", "/branches", "/inventory/locations", "/currencies", "/uoms", "/products")) {
            assertThat(call("GET", list, null, cashier).status()).as(list).isEqualTo(200);
        }

        Map<String, Object> cash = orderBody(branch, c, goods, 1);
        cash.put("locationId", location);
        cash.put("paymentMode", "cash");
        cash.put("tenders", List.of(Map.of("paymentModeId", mode, "amount", 118)));
        assertThat(done(cashier, "/sales/direct-sales", cash).get("directSale").get("stage").asString())
                .isEqualTo("done");

        Map<String, Object> credit = orderBody(branch, c, goods, 1);
        credit.put("locationId", location);
        credit.put("paymentMode", "credit");
        String invoice = done(cashier, "/sales/direct-sales", credit).get("directSale").get("invoiceId").asString();
        // the Receive payment form: the customer's open invoices, then one receipt
        JsonNode open = call("GET", "/invoices?partnerId=" + c + "&status=posted&paymentStatus=unpaid", null, cashier)
                .body().get("data");
        assertThat(open.size()).isEqualTo(1);
        assertThat(open.get(0).get("id").asString()).isEqualTo(invoice);
        JsonNode receipt = done(cashier, "/payments", Map.of("partnerId", c, "paymentDate",
                LocalDate.now(BusinessZone.get()).toString(), "amount", 118, "paymentMethod", "cash", "accountId",
                till[0], "allocations", List.of(Map.of("documentId", invoice, "amount", 118))));

        refused(cashier, "/payments/" + receipt.get("id").asString() + "/void", Map.of("reason", "mistake"));
        refused(cashier, "/sales/orders/" + UUID.randomUUID() + "/deliveries", Map.of());
        refused(cashier, "/inventory/adjustments", Map.of());
    }

    @Test
    @DisplayName("Warehouse: receives goods, dispatches and confirms a delivery, drafts an adjustment it cannot approve;"
            + " no sale, invoice or receipt")
    void warehouse() {
        String store = as("Warehouse");
        String supplier = customer();
        jdbc.sql("UPDATE \"Partner\" SET \"isSupplier\" = true WHERE id = ?").param(supplier).update();
        done(store, "/procurement/goods-receipts/adhoc", Map.of("partnerId", supplier, "warehouseId", location,
                "receivedAt", Instant.now().toString(), "lines", List.of(Map.of("productId", goods, "description",
                        "Cement", "quantity", 5, "unitCost", 60))));

        Map<String, Object> body = orderBody(branch, customer(), goods, 2);
        body.put("locationId", location);
        String order = ok(201, "POST", "/sales/orders", body).get("id").asString();
        ok(200, "POST", "/sales/orders/" + order + "/confirm", null);
        JsonNode d = done(store, "/sales/orders/" + order + "/deliveries", Map.of("vehiclePlate", "UAX 854",
                "driverName", "Okello"));
        String delivery = d.get("id").asString();
        done(store, "/sales/deliveries/" + delivery + "/issue", null);
        done(store, "/sales/deliveries/" + delivery + "/confirm", Map.of("receiverName", "Site agent", "lines",
                List.of(Map.of("loadLineId", d.get("lines").get(0).get("id").asString(), "deliveredQty", 2))));
        assertThat(sale(order).get("deliveryStatus").asString()).isEqualTo("full");

        String adjustment = done(store, "/inventory/adjustments", Map.of("locationId", location, "responsibleById",
                adminId, "approvedById", adminId, "items", List.of(Map.of("productId", goods, "qtyActual", 3))))
                .get("id").asString();
        refused(store, "/inventory/adjustments/" + adjustment + "/approve", Map.of());
        refused(store, "/inventory/direct-stock/in", Map.of());
        refused(store, "/sales/direct-sales", Map.of());
        refused(store, "/payments", Map.of());
        refused(store, "/sales/orders", body);
    }
}
