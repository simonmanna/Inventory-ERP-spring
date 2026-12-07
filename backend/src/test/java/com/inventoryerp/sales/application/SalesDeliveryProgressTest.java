package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Sales Order settings (V833): the order's Delivery % by lines or by value. */
class SalesDeliveryProgressTest {

    static Map<String, Object> line(double ordered, double delivered, double subtotal) {
        return line(ordered, delivered, 0, 0, subtotal, 0);
    }

    static Map<String, Object> line(double ordered, double delivered, double returned, double cancelled, double subtotal,
            double tolerance) {
        Map<String, Object> l = new HashMap<>();
        l.put("productId", "p");
        l.put("qty", Map.of("ordered", ordered, "delivered", delivered, "returned", returned, "cancelled", cancelled));
        l.put("lineSubtotal", subtotal);
        l.put("tolerancePct", tolerance);
        return l;
    }

    static double ratio(List<Map<String, Object>> lines, String basis) {
        Object r = SalesDeliveryProgress.compute(lines, basis).get("ratio");
        return r == null ? -1 : ((Number) r).doubleValue();
    }

    @Test
    @DisplayName("by lines: the mean of the line ratios, whatever the units; by value: weighted by net line value")
    void linesVersusValue() {
        // 50 of 100 bags (value 1,000) and 2 of 2 tonnes (value 2,000)
        List<Map<String, Object>> lines = List.of(line(100, 50, 1000), line(2, 2, 2000));
        assertThat(ratio(lines, "lines")).isEqualTo(0.75);
        assertThat(ratio(lines, "value")).isEqualTo(0.8333);
        Map<String, Object> out = SalesDeliveryProgress.compute(lines, "value");
        assertThat(out.get("basis")).isEqualTo("value");
        assertThat(out.get("linesComplete")).isEqualTo(1);
        assertThat(out.get("linesTotal")).isEqualTo(2);
        // anything else counts by lines
        assertThat(SalesDeliveryProgress.compute(lines, null).get("basis")).isEqualTo("lines");
        assertThat(SalesDeliveryProgress.compute(lines, "quantity").get("basis")).isEqualTo("lines");
    }

    @Test
    @DisplayName("returns are netted, closed-short quantity leaves the deliverable, tolerance completes a line")
    void returnsCancelAndTolerance() {
        assertThat(ratio(List.of(line(10, 10, 4, 0, 100, 0)), "lines")).isEqualTo(0.6);
        assertThat(ratio(List.of(line(10, 6, 0, 4, 100, 0)), "lines")).isEqualTo(1.0);
        assertThat(ratio(List.of(line(100, 96, 0, 0, 100, 5)), "lines")).isEqualTo(1.0);
        assertThat(ratio(List.of(line(100, 94, 0, 0, 100, 5)), "lines")).isEqualTo(0.94);
        // over-delivery is capped at the deliverable quantity
        assertThat(ratio(List.of(line(10, 15, 100)), "value")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("value 0 counts by lines; no deliverable product line gives no ratio")
    void fallbacks() {
        assertThat(ratio(List.of(line(4, 1, 0), line(4, 3, 0)), "value")).isEqualTo(0.5);
        Map<String, Object> text = new HashMap<>(line(1, 0, 10));
        text.put("productId", null);
        Map<String, Object> out = SalesDeliveryProgress.compute(List.of(text, line(5, 0, 0, 5, 10, 0)), "lines");
        assertThat(out.get("ratio")).isNull();
        assertThat(out.get("linesTotal")).isEqualTo(0);
    }
}
