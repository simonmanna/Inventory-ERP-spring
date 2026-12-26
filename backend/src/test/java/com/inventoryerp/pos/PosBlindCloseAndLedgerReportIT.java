package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.OrgDates;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * POS readiness W2 (2026-12-14).
 * <ul>
 * <li>Blind close is enforced by the server: with the {@code blindClose} capability on, a cashier (no
 * {@code cash_session:approve_variance}) gets no expected cash for an open shift from the X report, the shift
 * reconciliation or the expected-cash route. A supervisor still does.</li>
 * <li>The POS-vs-ledger report compares the POS with the entries the POS posted: a journal from elsewhere no longer
 * shows as a POS difference, and the till payments are compared with the ledger per tender.</li>
 * </ul>
 */
class PosBlindCloseAndLedgerReportIT extends ApiTestSupport {

    @Autowired
    PostingService posting;

    String sfx;
    String adminId;
    String registerId;
    String sessionId;
    String productId;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE email = 'admin@demo.test'").query(String.class).single();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "BCL-" + sfx, "name", "Blind till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
        productId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'service', false,"
                + " 'AVCO', 0, 500, now())").params(productId, demoOrg, "BCL-" + sfx, "Counter sale " + sfx).update();
    }

    @AfterAll
    void cleanup() {
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of()));
        releaseHeldOrders();
        forceCloseSessions(List.of(registerId));
    }

    Res keyed(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    /** One cash sale of 500 in the shift. */
    void sell() {
        String orderId = ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1,
                "cashSessionId", sessionId, "lines", List.of(Map.of("productId", productId, "description", "Sale",
                        "quantity", 1, "unitPrice", 500)))).get("id").asString();
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId, "tenders",
                List.of(Map.of("method", "cash", "amount", 500))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
    }

    static JsonNode cashRow(JsonNode byMethod) {
        for (JsonNode r : byMethod) {
            if ("cash".equals(r.get("method").asString())) {
                return r;
            }
        }
        return null;
    }

    @Test
    @DisplayName("blind close: a cashier gets no expected cash for an open shift from any route; a supervisor does")
    void blindCloseIsServerSide() {
        sell();
        String cashier = tokenHolding("cash_session:read", "pos:reports", "pos:read");
        String x = "/pos/reports/x-report?cashSessionId=" + sessionId;
        String recon = "/cash-sessions/" + sessionId + "/reconciliation";
        String expected = "/cash-sessions/" + sessionId + "/expected";

        // Not blind: the cashier sees the figures, as before.
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", false)));
        JsonNode open = call("GET", x, null, cashier).body();
        assertThat(new BigDecimal(open.get("totals").get("expectedCash").asString())).isGreaterThanOrEqualTo(
                new BigDecimal("500"));
        assertThat(call("GET", expected, null, cashier).body().get("expectedCash").isNull()).isFalse();

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        JsonNode blindX = call("GET", x, null, cashier).body();
        assertThat(blindX.get("totals").get("expectedCash").isNull()).as("x-report expected cash").isTrue();
        assertThat(blindX.get("totals").get("cashCollected").isNull()).isTrue();
        assertThat(cashRow(blindX.get("byMethod")).get("total").isNull()).as("cash tender total").isTrue();
        assertThat(blindX.get("totals").get("saleCount").asInt()).as("the rest of the report stays").isPositive();

        JsonNode blindRecon = call("GET", recon, null, cashier).body();
        assertThat(blindRecon.get("blind").asBoolean()).isTrue();
        assertThat(blindRecon.get("ledgerCash").isNull()).isTrue();
        assertThat(blindRecon.get("report").get("totals").get("expectedCash").isNull()).isTrue();
        assertThat(blindRecon.has("issues")).as("what the close needs is still there").isTrue();
        assertThat(call("GET", expected, null, cashier).body().get("expectedCash").isNull()).isTrue();

        // The sales totals go too (with the float they tell the cash), unless the company switched that off.
        assertThat(blindX.get("totals").get("grossSales").isNull()).isTrue();
        assertThat(blindRecon.get("report").get("totals").get("salesTotal").isNull()).isTrue();
        for (JsonNode c : blindRecon.get("report").get("byCategory")) {
            assertThat(c.get("total").isNull()).as("sales by category").isTrue();
        }
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true, "blindSales", false)));
        JsonNode shown = call("GET", recon, null, cashier).body().get("report").get("totals");
        assertThat(shown.get("salesTotal").isNull()).isFalse();
        assertThat(shown.get("expectedCash").isNull()).as("the cash stays hidden").isTrue();

        // A supervisor (the admin can approve a variance) still sees the drawer.
        JsonNode supervisor = ok(200, "GET", x, null);
        assertThat(new BigDecimal(supervisor.get("totals").get("expectedCash").asString())).isGreaterThanOrEqualTo(
                new BigDecimal("500"));
        assertThat(ok(200, "GET", recon, null).has("blind")).isFalse();
    }

    @Test
    @DisplayName("blind close: the other views of an open shift do not tell its cash either; a supervisor sees it")
    void otherViewsStayBlind() {
        sell();
        String cashier = tokenHolding("cash_session:read", "cash_session:open", "pos:read");
        String open = "/cash-sessions/open?registerId=" + registerId;
        String movements = "/cash-sessions/" + sessionId + "/movements";
        String balance = "/cash-registers/" + registerId + "/drawer-balance";
        String openedAt = ok(200, "GET", "/cash-sessions/" + sessionId, null).get("openedAt").asString();
        String zone = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class).single();
        String daily = "/cash-sessions/report/daily?date=" + OrgDates.tradingDate(Instant.parse(openedAt), ZoneId.of(zone))
                .atOffset(ZoneOffset.UTC).toLocalDate();

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        for (String path : List.of(open, movements)) {
            JsonNode body = call("GET", path, null, cashier).body();
            assertThat(body.get("movements").isEmpty()).isFalse();
            for (JsonNode m : body.get("movements")) {
                assertThat(m.get("amount").isNull()).as(path).isEqualTo("sale".equals(m.get("movementType").asString()));
                assertThat(m.has("runningTotal") && !m.get("runningTotal").isNull()).as(path).isFalse();
            }
        }
        assertThat(call("GET", balance, null, cashier).body().get("ledger").isNull()).isTrue();
        JsonNode day = call("GET", daily, null, cashier).body();
        assertThat(day.get("totals").get("expectedCash").isNull()).isTrue();
        assertThat(day.get("totals").get("salesTotal").isNull()).isTrue();
        JsonNode mine = shift(day);
        assertThat(mine.get("expectedCash").isNull()).isTrue();
        assertThat(mine.get("salesTotal").isNull()).isTrue();

        // A supervisor, and a cashier once it is switched off, see the figures.
        assertThat(shift(ok(200, "GET", daily, null)).get("expectedCash").isNull()).isFalse();
        assertThat(ok(200, "GET", balance, null).get("ledger").isNull()).isFalse();
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", false)));
        assertThat(shift(call("GET", daily, null, cashier).body()).get("expectedCash").isNull()).isFalse();
        assertThat(call("GET", movements, null, cashier).body().get("movements").get(0).get("runningTotal").isNull()).isFalse();
    }

    @Test
    @DisplayName("blind close: the money pages do not tell a cashier what the open drawer holds; an accountant reads them")
    void moneyPagesStayBlind() {
        sell();
        String cashier = tokenHolding("cash_session:open", "cash_session:close", "account:read");
        String accountant = tokenHolding("account:read");
        String drawer = jdbc.sql("SELECT \"drawerAccountId\" FROM \"CashSession\" WHERE id = ?").param(sessionId)
                .query(String.class).single();
        List<String> pages = List.of("/overview", "/activity", "/report", "/transactions", "/" + drawer + "/transactions");

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        for (String page : pages) {
            Res r = call("GET", "/accounts/cash-flow" + page, null, cashier);
            assertThat(r.status()).as(page + " " + r.raw().body()).isEqualTo(403);
            assertThat(r.body().get("message").asString()).startsWith("This page shows what the open tills hold.");
            assertThat(call("GET", "/accounts/cash-flow" + page, null, accountant).status()).as(page).isEqualTo(200);
        }
        JsonNode mine = account(call("GET", "/accounts/cash-flow", null, cashier).body(), drawer);
        for (String figure : List.of("balance", "todayIn", "todayOut")) {
            assertThat(mine.get(figure).isNull()).as(figure).isTrue();
        }
        assertThat(account(call("GET", "/accounts/cash-flow", null, accountant).body(), drawer).get("balance").isNull())
                .isFalse();

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", false)));
        assertThat(call("GET", "/accounts/cash-flow/overview", null, cashier).status()).isEqualTo(200);
        assertThat(account(call("GET", "/accounts/cash-flow", null, cashier).body(), drawer).get("balance").isNull())
                .isFalse();
    }

    private static JsonNode account(JsonNode accounts, String id) {
        for (JsonNode a : accounts) {
            if (id.equals(a.get("id").asString())) {
                return a;
            }
        }
        throw new AssertionError("the drawer is not in the list");
    }

    private JsonNode shift(JsonNode day) {
        for (JsonNode s : day.get("sessions")) {
            if (sessionId.equals(s.get("sessionId").asString())) {
                return s;
            }
        }
        throw new AssertionError("the shift is not in the report of its day");
    }

    @Test
    @DisplayName("blind close: a refused close does not tell the cashier the expected figures; switched off, it does")
    void refusedCloseStaysBlind() {
        sell();
        String cashier = tokenHolding("cash_session:read", "cash_session:close", "pos:read");
        ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId", sessionId,
                "lines", List.of(Map.of("productId", productId, "description", "Open", "quantity", 1, "unitPrice", 500))));
        Map<String, Object> close = Map.of("sessionId", sessionId, "closingCounted", 0);

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        JsonNode blind = refused(close, cashier, "OPEN_ORDERS").get("reconciliation");
        assertThat(blind.get("blind").asBoolean()).isTrue();
        assertThat(blind.get("ledgerCash").isNull()).isTrue();
        assertThat(blind.get("report").get("totals").get("expectedCash").isNull()).isTrue();

        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", false)));
        JsonNode open = refused(close, cashier, "OPEN_ORDERS").get("reconciliation");
        assertThat(open.has("blind")).isFalse();
        assertThat(open.get("report").get("totals").get("expectedCash").isNull()).isFalse();
        releaseHeldOrders();

        // A wallet or bank balance that is off: the account is named, what it should hold is not.
        Map<String, Object> counts = new LinkedHashMap<>();
        for (JsonNode a : ok(200, "GET", "/cash-sessions/" + sessionId + "/reconciliation", null).get("accounts")) {
            counts.put(a.get("accountId").asString(), 987654);
        }
        jdbc.sql("SELECT DISTINCT \"accountId\" FROM \"PosPaymentMethod\" WHERE \"organizationId\" = ? AND \"isActive\" = true"
                + " AND \"deletedAt\" IS NULL AND \"trackInShift\" = true AND \"accountId\" IS NOT NULL").param(demoOrg)
                .query(String.class).list().forEach(id -> counts.put(id, 987654));
        String drawer = jdbc.sql("SELECT \"drawerAccountId\" FROM \"CashSession\" WHERE id = ?").param(sessionId)
                .query(String.class).single();
        counts.remove(drawer);
        assertThat(counts).as("DEMO tills track a wallet or bank account").isNotEmpty();
        Map<String, Object> counted = Map.of("sessionId", sessionId, "closingCounted", 0, "closingAccounts", counts);
        JsonNode seen = refused(counted, cashier, "PROVIDER_BALANCE_VARIANCE").get("accounts").get(0);
        assertThat(seen.get("expected").isNull()).isFalse();
        ok(200, "PATCH", "/pos/settings", Map.of("capabilities", Map.of("blindClose", true)));
        JsonNode hidden = refused(counted, cashier, "PROVIDER_BALANCE_VARIANCE").get("accounts").get(0);
        assertThat(hidden.get("name").asString()).isNotBlank();
        assertThat(hidden.get("expected").isNull()).isTrue();
        assertThat(hidden.get("difference").isNull()).isTrue();
    }

    private JsonNode refused(Map<String, Object> body, String token, String code) {
        Res r = call("POST", "/cash-sessions/close", body, Map.of("Authorization", "Bearer " + token,
                "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(r.body().get("code").asString()).as(r.raw().body()).isEqualTo(code);
        return r.body();
    }

    @Test
    @DisplayName("POS-vs-ledger report: a journal the POS did not post changes nothing; a POS sale moves both sides"
            + " and its cash payment shows per tender")
    void ledgerReportFollowsPosEntries() {
        String path = "/reports/accounting/pos-gl-reconciliation";
        JsonNode before = ok(200, "GET", path, null);
        assertThat(before.get("scope").asString()).isEqualTo("pos");

        // Revenue credited by a manual journal: not a POS entry.
        String revenue = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.\"reportSection\" = 'revenue' AND a.\"isPostable\" = true AND"
                + " a.\"isActive\" = true AND a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg)
                .query(String.class).single();
        String expense = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                + " WHERE a.\"organizationId\" = ? AND c.\"reportSection\" = 'operating_expense' AND a.\"isPostable\" = true"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg)
                .query(String.class).single();
        String key = "w2-manual-" + sfx;
        TenantContext.run(TenantStore.user(demoOrg, adminId), () -> posting.post(new PostingRequest("GEN",
                Instant.now(), "Manual revenue " + sfx, null, null, "w2_manual", key, null, key, null, null, null,
                List.of(PostingRequest.Line.debit(expense, "12345", "Manual"),
                        PostingRequest.Line.credit(revenue, "12345", "Manual")))));
        JsonNode afterManual = ok(200, "GET", path, null);
        assertThat(new BigDecimal(afterManual.get("gl").get("actualNetRevenue").asString()))
                .as("the ledger side ignores what the POS did not post")
                .isEqualByComparingTo(before.get("gl").get("actualNetRevenue").asString());
        assertThat(new BigDecimal(afterManual.get("variance").get("revenue").asString()))
                .isEqualByComparingTo(before.get("variance").get("revenue").asString());

        JsonNode cashBefore = cashRow(afterManual.get("tenders").get("rows"));
        sell();
        JsonNode afterSale = ok(200, "GET", path, null);
        BigDecimal posMoved = new BigDecimal(afterSale.get("pos").get("expectedNetRevenue").asString())
                .subtract(new BigDecimal(afterManual.get("pos").get("expectedNetRevenue").asString()));
        BigDecimal glMoved = new BigDecimal(afterSale.get("gl").get("actualNetRevenue").asString())
                .subtract(new BigDecimal(afterManual.get("gl").get("actualNetRevenue").asString()));
        assertThat(posMoved.signum()).isPositive();
        assertThat(glMoved).as("a POS sale moves the POS side and the ledger side alike").isEqualByComparingTo(posMoved);

        JsonNode cashAfter = cashRow(afterSale.get("tenders").get("rows"));
        assertThat(cashAfter).isNotNull();
        BigDecimal posCash = new BigDecimal(cashAfter.get("pos").asString())
                .subtract(cashBefore == null ? BigDecimal.ZERO : new BigDecimal(cashBefore.get("pos").asString()));
        BigDecimal glCash = new BigDecimal(cashAfter.get("gl").asString())
                .subtract(cashBefore == null ? BigDecimal.ZERO : new BigDecimal(cashBefore.get("gl").asString()));
        assertThat(posCash).as("the cash payment of the sale").isEqualByComparingTo("500");
        assertThat(glCash).as("is on the drawer account in the ledger").isEqualByComparingTo("500");
        assertThat(cashAfter.get("unposted").asLong()).isZero();
    }

    @Test
    @DisplayName("settlement sources say when a card or wallet method is mapped straight to a bank account")
    void directToBankFlag() {
        for (JsonNode s : ok(200, "GET", "/cash-sessions/tender-settlements/sources", null).get("sources")) {
            assertThat(s.get("directToBank").asBoolean()).isEqualTo("bank".equals(s.get("accountType").asString()));
        }
    }
}
