package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR-S095: cash sales are retired; users sell through sales orders. A cash sale cannot be created, the cash-sale and
 * branch-profile routes are gone, no cash-sale permission or table is left, and the fiscal provider is an organization
 * setting.
 */
class CashSaleRetiredIT extends SaleTestBase {

    @Test
    @DisplayName("a sales order of type cash is refused; an order is the only sale type")
    void cashSaleTypeIsRefused() {
        Map<String, Object> body = orderBody(branch, customer(), goods, 1);
        body.put("saleType", "cash");
        Res r = as("POST", "/sales/orders", body);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(message(r)).isEqualTo("saleType must be one of: order, direct");

        body.put("saleType", "order");
        String id = ok(201, "POST", "/sales/orders", body).get("id").asString();
        assertThat(sale(id).get("saleType").asString()).isEqualTo("order");
    }

    @Test
    @DisplayName("the cash-sale, branch-profile and cash Sale routes are gone")
    void routesAreGone() {
        String id = ok(201, "POST", "/sales/orders", orderBody(branch, customer(), goods, 1)).get("id").asString();
        assertThat(as("GET", "/sales/cash-sales", null).status()).isEqualTo(404);
        assertThat(as("GET", "/sales/branch-profiles", null).status()).isEqualTo(404);
        assertThat(as("GET", "/sales/orders/" + id + "/events", null).status()).isEqualTo(404);
        // The cash-sale tender capture is gone; GET /{id}/payments is now the read-only receipts view of the order.
        assertThat(call("POST", "/sales/orders/" + id + "/payments", Map.of("method", "cash", "amount", 1),
                key(adminToken)).status()).isIn(404, 405);
        assertThat(as("DELETE", "/sales/orders/" + id + "/payments/x", null).status()).isIn(404, 405);
        assertThat(call("POST", "/sales/orders/" + id + "/reverse", Map.of("reason", "x"), key(adminToken)).status())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("no cash-sale permission, table or column is left; the fiscal provider is an organization setting")
    void catalogAndSchemaAreClean() {
        assertThat(count("SELECT count(*) FROM \"Permission\" WHERE key LIKE 'sales:cash_sale:%' OR key ="
                + " 'sales:branch_profile:manage'")).isZero();
        assertThat(count("SELECT count(*) FROM \"Role\" WHERE EXISTS (SELECT 1 FROM unnest(permissions) x WHERE x LIKE"
                + " 'sales:cash_sale:%')")).isZero();
        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name IN"
                + " ('SalesSubmission', 'SalesOrderPayment', 'SalesOrderEvent', 'BranchSalesProfile')")).isZero();
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'SalesOrder' AND column_name"
                + " IN ('customerName', 'profileId', 'fiscalStatus', 'reversedAt')")).isZero();

        var s = ok(200, "GET", "/sales/settings", null);
        assertThat(s.get("fiscalProvider").asString()).isEqualTo("none");
        assertThat(s.get("fiscalProviders").valueStream().map(v -> v.asString())).contains("none", "mock");
        Res bad = as("PUT", "/sales/settings", Map.of("fiscalProvider", "nowhere"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(message(bad)).startsWith("fiscalProvider must be one of: ");
    }

    @Test
    @DisplayName("payment modes for the customer form need order or partner read")
    void paymentModes() {
        String partnerReader = user("pm-partner", null, "partner:read");
        String outsider = user("pm-outsider", null, "sales:quotation:read");
        Res ok = call("GET", "/sales/orders/payment-modes", null, partnerReader);
        assertThat(ok.status()).as(ok.raw().body()).isEqualTo(200);
        assertThat(ok.body().isArray()).isTrue();
        assertThat(call("GET", "/sales/orders/payment-modes", null, outsider).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("a payment mode whose receiving account cannot take a receipt is not offered")
    void paymentModeNeedsAUsableAccount() {
        String[] acc = new String[1];
        inTenant(() -> acc[0] = accounts.ensureByCode("10" + rnd(), "PM wallet " + sfx, "mobile_money", null));
        String code = "PM" + rnd();
        Res created = as("POST", "/accounts/pos-payment-methods", Map.of("code", code, "label", "Wallet " + sfx, "kind",
                "mobile_money", "accountId", acc[0]));
        assertThat(created.status()).as(created.raw().body()).isEqualTo(201);
        assertThat(modeCodes()).contains(code);

        jdbc.sql("UPDATE \"Account\" SET \"isActive\" = false WHERE id = ?").param(acc[0]).update();
        assertThat(modeCodes()).doesNotContain(code);
    }

    java.util.List<String> modeCodes() {
        return ok(200, "GET", "/sales/orders/payment-modes", null).valueStream().map(m -> m.path("code").asString(""))
                .toList();
    }
}
