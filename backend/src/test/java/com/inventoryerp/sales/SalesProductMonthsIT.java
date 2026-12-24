package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.sales.application.SalesReportFacts;
import com.inventoryerp.sales.application.SalesReportFacts.ProductMonth;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * {@link SalesReportFacts#productMonths}, the read the Decision Center's pricing simulator uses (ADR-S107 DC-1):
 * sales and returns of a product per month, split, in the same figures as the sales reports.
 */
class SalesProductMonthsIT extends SaleTestBase {

    @Autowired
    SalesReportFacts facts;

    final LocalDate today = demoToday();

    @Test
    @DisplayName("DC-PRC-2: 10 sold at 1,000 less 10 %, one credited: sold, discount, returns and cost per month")
    void productMonths() {
        String product = ok(201, "POST", "/products", Map.of("code", "PM-" + sfx, "name", "Pricing survey " + sfx,
                "productType", "service", "salesPrice", 1000, "costPrice", 400, "categoryId", category)).get("id")
                .asString();
        jdbc.sql("UPDATE \"Product\" SET \"invoicePolicy\" = 'ordered' WHERE id = ?").param(product).update();
        String customer = customer();
        String invoice = ok(200, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", today.toString(),
                "dueDate", today.plusDays(30).toString(), "lines", List.of(Map.of("productId", product, "quantity", 10,
                        "unitPrice", 1000, "discountPercent", 10)))).get("id").asString();
        ok(200, "POST", "/invoices/" + invoice + "/post", null);
        String credit = ok(200, "POST", "/credit-notes", Map.of("partnerId", customer, "issueDate", today.toString(),
                "reversedDocumentId", invoice, "lines", List.of(Map.of("productId", product, "quantity", 1,
                        "unitPrice", 1000)))).get("id").asString();
        ok(200, "POST", "/credit-notes/" + credit + "/post", null);

        List<ProductMonth> rows = asTenant(() -> facts.productMonths(today, today, List.of(), category));
        ProductMonth m = rows.stream().filter(r -> r.productId().equals(product)).findFirst().orElseThrow();
        assertThat(m.month()).isEqualTo(today.toString().substring(0, 7));
        assertThat(m.soldQty()).isEqualByComparingTo("10");
        assertThat(m.revenue()).isEqualByComparingTo("9000");
        assertThat(m.discount()).isEqualByComparingTo("1000");
        assertThat(m.cost()).isEqualByComparingTo("4000");
        assertThat(m.returnQty()).isEqualByComparingTo("1");
        assertThat(m.returns()).isEqualByComparingTo("1000");
        // nothing came back to stock: the customer kept the goods, so their cost stays (the sales fact's rule, #259)
        assertThat(m.returnCost()).isEqualByComparingTo("0");
        assertThat(m.lines()).isEqualTo(2);
        assertThat(m.actualCostLines()).isEqualTo(2); // both posted documents carry their own cost

        List<ProductMonth> elsewhere = asTenant(() -> facts.productMonths(today, today, List.of("-"), category));
        assertThat(elsewhere).noneMatch(r -> r.productId().equals(product));
    }
}
