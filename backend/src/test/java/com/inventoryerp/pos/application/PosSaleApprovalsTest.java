package com.inventoryerp.pos.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.PosLines.Resolved;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** ADR-S113: what a manager approves with a sale is one value. The same sale has it again, a changed one does not. */
class PosSaleApprovalsTest {

    /** Two pieces at 8,000. */
    static Map<String, Object> row() {
        return new LinkedHashMap<>(Map.of("productId", "good", "description", "Good", "quantity", 2, "unitPrice",
                8000));
    }

    static Map<String, Object> with(String key, Object value) {
        Map<String, Object> changed = row();
        changed.put(key, value);
        return changed;
    }

    static String approved(String list, String customer, Map<String, Object> discount, List<Map<String, Object>> rows) {
        List<Resolved> lines = new ArrayList<>();
        rows.forEach(r -> lines.add(PosLines.itemToResolved(r)));
        return PosSaleApprovals.fingerprint(list, customer, PosSaleApprovals.saleDiscount(discount, Map.of()), lines);
    }

    static String changed(String key, Object value) {
        return approved("list", "customer", Map.of(), List.of(with(key, value)));
    }

    @Test
    @DisplayName("the same sale is the same: also with the decimals of the database and its lines in another order")
    void sameSale() {
        String sale = approved("list", "customer", Map.of(), List.of(row(), with("productId", "spare")));
        assertThat(sale).hasSize(64);
        Map<String, Object> stored = with("quantity", new BigDecimal("2.000000"));
        stored.put("unitPrice", new BigDecimal("8000.000000"));
        stored.put("discountType", "percentage");
        stored.put("discountPercent", new BigDecimal("0.0000"));
        stored.put("discountAmount", new BigDecimal("0.000000"));
        assertThat(approved("list", "customer", Map.of("transactionDiscountType", "percentage",
                "transactionDiscountPercent", new BigDecimal("0.0000")), List.of(with("productId", "spare"), stored)))
                .isEqualTo(sale);
    }

    @Test
    @DisplayName("any change is another sale: the list, the customer, a line, a quantity, a price, a discount")
    void changedSale() {
        Map<String, Object> lineAmount = with("discountType", "fixed_amount");
        lineAmount.put("discountAmount", 5);
        List<String> changes = List.of(
                approved("other", "customer", Map.of(), List.of(row())),
                approved("list", "other", Map.of(), List.of(row())),
                approved("list", null, Map.of(), List.of(row())),
                approved("list", "customer", Map.of("transactionDiscountPercent", 5), List.of(row())),
                approved("list", "customer", Map.of("transactionDiscountType", "fixed_amount",
                        "transactionDiscountAmount", 5), List.of(row())),
                approved("list", "customer", Map.of(), List.of(row(), row())),
                approved("list", "customer", Map.of(), List.of(lineAmount)),
                changed("productId", "spare"), changed("variantId", "blue"), changed("quantity", 2.5),
                changed("unitPrice", 7999.99), changed("discountPercent", 5),
                // the same price, but typed by somebody in the place of another one
                changed("originalUnitPrice", 9900));
        assertThat(changes).doesNotContain(approved("list", "customer", Map.of(), List.of(row())))
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the discount of the sale is the one the payment names, else the saved one")
    void discountOfThePayment() {
        Map<String, Object> saved = Map.of("transactionDiscountType", "percentage", "transactionDiscountPercent",
                new BigDecimal("5.0000"));
        assertThat(PosSaleApprovals.saleDiscount(Map.of(), saved)).isEqualTo("%5");
        assertThat(PosSaleApprovals.saleDiscount(Map.of("transactionDiscountPercent", 10), saved)).isEqualTo("%10");
        assertThat(PosSaleApprovals.saleDiscount(Map.of("transactionDiscountPercent", 0), saved)).isEmpty();
        assertThat(PosSaleApprovals.saleDiscount(Map.of("transactionDiscountType", "fixed_amount",
                "transactionDiscountAmount", 500), saved)).isEqualTo("-500");
        assertThat(PosSaleApprovals.saleDiscount(Map.of(), Map.of())).isEmpty();
    }
}
