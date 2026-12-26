package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The Report Center adds up the lists of expenses and of purchase orders page by page (docs/spec/accounting.md, "Report
 * Center page"). Rows of the same time must therefore keep their order from one page to the next: otherwise a page
 * repeats a row of the one before, and another row is on no page. Runs in DEMO on rows of its own.
 */
class PagedListOrderIT extends AccountingFixtures {

    private static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** The ids on the pages of two rows each, in the order they come. */
    private List<String> paged(String path) {
        List<String> ids = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            ok(200, "GET", path + "&page=" + page, null).get("data").forEach(r -> ids.add(r.get("id").asString()));
        }
        return ids;
    }

    /** Gives the five rows of a test one time, as rows have that were brought in together. */
    private void sameMoment(String table, String time, String column, String value) {
        assertThat(jdbc.sql("UPDATE \"" + table + "\" SET \"" + time + "\" = now() WHERE \"" + column + "\" = ?")
                .param(value).update()).isEqualTo(5);
    }

    private List<String> byId(String table, String column, String value) {
        return jdbc.sql("SELECT id FROM \"" + table + "\" WHERE \"" + column + "\" = ? ORDER BY id").param(value)
                .query(String.class).list();
    }

    @Test
    @DisplayName("purchase orders of the same moment: the pages hold every order once")
    void ordersOfOneMoment() {
        String supplier = demoPartner("Paging supplier", true);
        String product = demoProduct("Paging item " + sfx(), true, 0, 0);
        String warehouse = ok(201, "POST", "/inventory/locations", Map.of("code", "PAG-" + sfx(), "name", "Paging "
                + sfx(), "type", "warehouse")).get("id").asString();
        for (int i = 1; i <= 5; i++) {
            ok(201, "POST", "/procurement/purchase-orders", Map.of("partnerId", supplier, "warehouseId", warehouse,
                    "paymentType", "credit", "lines", List.of(Map.of("productId", product, "description", "Cement",
                            "quantity", i, "unitPrice", 100))));
        }
        sameMoment("PurchaseOrder", "orderDate", "partnerId", supplier);
        assertThat(paged("/procurement/purchase-orders?pageSize=2&partnerId=" + supplier)).hasSize(5)
                .isEqualTo(byId("PurchaseOrder", "partnerId", supplier));
    }

    @Test
    @DisplayName("expenses of the same moment: the pages hold every expense once")
    void expensesOfOneMoment() {
        String category = ok(201, "POST", "/expense-categories", Map.of("name", "Paging " + sfx())).get("id")
                .asString();
        for (int i = 1; i <= 5; i++) {
            demoMoney("POST", "/expenses", Map.of("title", "Paging " + i, "amount", 100 * i, "categoryId", category,
                    "expenseDate", demoToday().toString(), "paymentType", "CREDIT"));
        }
        sameMoment("Expense", "createdAt", "categoryId", category);
        assertThat(paged("/expenses?limit=2&categoryId=" + category)).hasSize(5)
                .isEqualTo(byId("Expense", "categoryId", category));
    }
}
