package com.inventoryerp.inventory.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.security.Permissions;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * K2 (IPR S13): stock adjustments and count variances post their gain / loss side to a per-reason account mapping
 * ({@code stock_theft_expense}, {@code stock_damage_expense}, {@code stock_expiry_expense}, {@code stock_found_income},
 * {@code stock_count_loss_expense}, {@code stock_count_gain_income}); an unmapped reason keeps today's stock adjustment
 * income / expense; a reversal hits the account the original posted to. Each scenario ends with the integrity report
 * and the GL tie-out (organisation and by account).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class K2AdjustmentAccountsIT extends InventoryAuditSupport {

    private final List<String> picked = new ArrayList<>();

    /** A postable, active account of {@code categories} not yet used by this class nor mapped to {@code avoid}. */
    private String freshAccount(String categories, String... avoid) {
        List<String> exclude = new ArrayList<>(picked);
        for (String key : avoid) {
            exclude.add(account(key));
        }
        String id = jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                        + " WHERE a.\"organizationId\" = ? AND c.key = ANY(string_to_array(?, ',')) AND a.\"isPostable\""
                        + " AND a.\"isActive\" AND NOT (a.id = ANY(?::text[])) ORDER BY a.code LIMIT 1")
                .params(org, categories, exclude.toArray(String[]::new)).query(String.class).single();
        picked.add(id);
        return id;
    }

    private String expenseAccount() {
        return freshAccount("operating_expense,other_expense", "stock_adjustment_expense");
    }

    private String incomeAccount() {
        return freshAccount("other_income,revenue", "stock_adjustment_income");
    }

    private void map(String key, String accountId) {
        okA(200, "PUT", "/account-mappings/" + key, Map.of("accountId", accountId));
    }

    /** Net debit of {@code accountId} over the audit org's non-draft entries. */
    private BigDecimal bal(String accountId) {
        return jdbc.sql("SELECT COALESCE(SUM(l.debit - l.credit), 0) FROM \"JournalLine\" l JOIN \"JournalEntry\" e"
                        + " ON e.id = l.\"journalEntryId\" WHERE e.\"organizationId\" = ? AND l.\"accountId\" = ?"
                        + " AND e.status::text <> 'draft'")
                .params(org, accountId).query(BigDecimal.class).single();
    }

    /** Create and approve an adjustment document of {@code reason} counting {@code product} at {@code actual}. */
    private String adjust(String product, String reason, int actual) {
        JsonNode doc = okA(200, "POST", "/inventory/adjustments", Map.of("locationId", main, "reason", reason,
                "responsibleById", auditUserId, "approvedById", auditUserId, "items",
                List.of(Map.of("productId", product, "qtyActual", actual))));
        String id = doc.get("id").asString();
        okA(200, "POST", "/inventory/adjustments/" + id + "/approve", Map.of());
        return id;
    }

    private void green() {
        List<String> failing = failingChecks(integrityReport(), "checks");
        assertThat(failing).as("integrity checks " + failing).isEmpty();
        assertGlTieOut();
    }

    @Test
    @Order(1)
    @DisplayName("K2: each adjustment reason posts to its mapped account; unmapped reasons keep the stock adjustment"
            + " income / expense")
    void reasonAccounts() {
        String p = product("K2-REASON");
        receive(p, main, 100, 5, null);
        String adjExp = account("stock_adjustment_expense");
        String adjInc = account("stock_adjustment_income");

        // Unmapped: theft posts to stock adjustment expense, exactly as before K2.
        BigDecimal e0 = bal(adjExp);
        adjust(p, "theft", 98);
        assertThat(bal(adjExp).subtract(e0)).as("unmapped theft → stock adjustment expense").isEqualByComparingTo("10");
        green();

        String theft = expenseAccount();
        String damage = expenseAccount();
        String found = incomeAccount();
        map("stock_theft_expense", theft);
        map("stock_damage_expense", damage);
        map("stock_found_income", found);

        e0 = bal(adjExp);
        BigDecimal i0 = bal(adjInc);
        adjust(p, "theft", 96);                 // loss 2 × 5
        assertThat(bal(theft)).as("theft loss debits the theft account").isEqualByComparingTo("10");
        adjust(p, "damaged", 95);               // loss 1 × 5
        assertThat(bal(damage)).as("damaged loss debits the damage account").isEqualByComparingTo("5");
        adjust(p, "found", 98);                 // gain 3 × 5
        assertThat(bal(found)).as("found gain credits the found account").isEqualByComparingTo("-15");
        adjust(p, "theft", 99);                 // gain under a loss reason credits the theft account back
        assertThat(bal(theft)).as("theft recount gain credits the theft account").isEqualByComparingTo("5");
        assertThat(bal(adjExp).subtract(e0)).as("stock adjustment expense untouched").isEqualByComparingTo("0");
        assertThat(bal(adjInc).subtract(i0)).as("stock adjustment income untouched").isEqualByComparingTo("0");
        green();

        // Unmapped reasons fall back: other (never has an own account) and expired (stock_expiry_expense unmapped).
        adjust(p, "other", 97);                 // loss 2 × 5
        adjust(p, "expired", 96);               // loss 1 × 5
        adjust(p, "other", 97);                 // gain 1 × 5
        assertThat(bal(adjExp).subtract(e0)).as("other / expired → stock adjustment expense").isEqualByComparingTo("15");
        assertThat(bal(adjInc).subtract(i0)).as("other gain → stock adjustment income").isEqualByComparingTo("-5");
        String expiry = expenseAccount();
        map("stock_expiry_expense", expiry);
        adjust(p, "expired", 95);               // loss 2 × 5
        assertThat(bal(expiry)).as("expired loss debits the expiry account once mapped").isEqualByComparingTo("10");
        green();
    }

    @Test
    @Order(2)
    @DisplayName("K2: count variances (adjustment documents and count sessions) use the count gain / loss accounts")
    void countReasonAccounts() {
        String p = product("K2-COUNT");
        receive(p, main, 50, 4, null);
        String loss = expenseAccount();
        String gain = incomeAccount();
        map("stock_count_loss_expense", loss);
        map("stock_count_gain_income", gain);
        String adjExp = account("stock_adjustment_expense");
        String adjInc = account("stock_adjustment_income");
        BigDecimal e0 = bal(adjExp);
        BigDecimal i0 = bal(adjInc);

        adjust(p, "cycle_count", 47);           // loss 3 × 4
        assertThat(bal(loss)).as("cycle count loss → count loss account").isEqualByComparingTo("12");

        // A count session: counted 49 against 47 → gain 2 × 4.
        JsonNode session = okA(201, "POST", "/inventory/counts/start", Map.of("locationId", main, "countType", "spot",
                "scopeProductIds", List.of(p)));
        String lineId = null;
        for (JsonNode l : session.get("lines")) {
            if (p.equals(l.get("productId").asString())) {
                lineId = l.get("id").asString();
            }
        }
        String id = session.get("id").asString();
        okA(200, "PATCH", "/inventory/counts/" + id + "/draft", Map.of("lines",
                List.of(Map.of("lineId", lineId, "countedQty", 49, "reason", "counted"))));
        okA(200, "POST", "/inventory/counts/" + id + "/submit", Map.of());
        assertThat(onHand(p, main)).isEqualByComparingTo("49");
        assertThat(bal(gain)).as("count session gain → count gain account").isEqualByComparingTo("-8");
        assertThat(bal(adjExp).subtract(e0)).as("stock adjustment expense untouched").isEqualByComparingTo("0");
        assertThat(bal(adjInc).subtract(i0)).as("stock adjustment income untouched").isEqualByComparingTo("0");
        green();
    }

    @Test
    @Order(3)
    @DisplayName("K2: reversing an adjustment after its reason was remapped hits the account the adjustment posted to")
    void reversalKeepsOriginalAccount() {
        String p = product("K2-REV");
        receive(p, main, 20, 6, null);
        String first = expenseAccount();
        String second = expenseAccount();
        map("stock_damage_expense", first);
        BigDecimal f0 = bal(first);
        String adj = adjust(p, "damaged", 17);  // loss 3 × 6
        assertThat(bal(first).subtract(f0)).isEqualByComparingTo("18");
        map("stock_damage_expense", second);
        okA(200, "POST", "/inventory/adjustments/" + adj + "/reverse", Map.of("reason", "Wrong count"));
        assertThat(onHand(p, main)).isEqualByComparingTo("20");
        assertThat(bal(first).subtract(f0)).as("reversal credits the original account").isEqualByComparingTo("0");
        assertThat(bal(second)).as("the new mapping is untouched").isEqualByComparingTo("0");
        green();
    }

    @Test
    @Order(4)
    @DisplayName("K2: the reason accounts are in the account-mapping registry; setting one needs account_mapping:update")
    void settingsRoute() {
        JsonNode registry = okA(200, "GET", "/account-mappings/registry", null);
        List<String> keys = new ArrayList<>();
        registry.forEach(d -> keys.add(d.get("key").asString()));
        assertThat(keys).contains("stock_theft_expense", "stock_damage_expense", "stock_found_income",
                "stock_count_loss_expense", "stock_count_gain_income", "stock_expiry_expense");
        String readOnly = tokenHolding(Permissions.ACCOUNT_MAPPING__READ);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accountId", account("stock_adjustment_expense"));
        Res denied = call("PUT", "/account-mappings/stock_theft_expense", body, readOnly);
        assertThat(denied.status()).as(denied.raw().body()).isEqualTo(403);
    }
}
