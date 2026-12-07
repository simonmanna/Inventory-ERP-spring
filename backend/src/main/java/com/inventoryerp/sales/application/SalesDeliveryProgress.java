package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.common.JsNumbers;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sales Order settings (V833, owner decision 2026-12-07): the order's Delivery %, counted by lines or by value. One
 * formula for every screen (Overview and Deliveries tab read it from the order). Pure functions, no Spring context.
 *
 * <p>Per product line: deliverable = ordered − cancelled (closed short); delivered = delivered − returned, capped at
 * deliverable; a line within its {@code tolerancePct} counts as complete. Lines with nothing deliverable are left out.
 * <ul>
 *   <li>{@code lines}: the mean of the line ratios (each line compares quantities in its own unit, so metres and bags
 *   are never added up).</li>
 *   <li>{@code value}: the line ratios weighted by the lines' net value ({@code lineSubtotal}, after discounts); when
 *   that value is 0 it counts by lines.</li>
 * </ul>
 */
final class SalesDeliveryProgress {

    static final String LINES = "lines";
    static final String VALUE = "value";

    private SalesDeliveryProgress() {}

    /** {@code {basis, ratio (0..1, null without a deliverable line), linesComplete, linesTotal}}. */
    static Map<String, Object> compute(List<Map<String, Object>> lines, String basis) {
        String b = VALUE.equals(basis) ? VALUE : LINES;
        BigDecimal ratioSum = BigDecimal.ZERO;
        BigDecimal weighted = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        int total = 0;
        int complete = 0;
        for (Map<String, Object> l : lines) {
            if (l.get("productId") == null) {
                continue;
            }
            Map<?, ?> q = l.get("qty") instanceof Map<?, ?> m ? m : Map.of();
            BigDecimal ordered = dec(q.containsKey("ordered") ? q.get("ordered") : l.get("quantity"));
            BigDecimal cancelled = dec(q.containsKey("cancelled") ? q.get("cancelled") : l.get("qtyCancelled"));
            BigDecimal deliverable = ordered.subtract(cancelled).max(BigDecimal.ZERO);
            if (deliverable.signum() <= 0) {
                continue;
            }
            BigDecimal delivered = dec(q.get("delivered")).subtract(dec(q.get("returned"))).max(BigDecimal.ZERO)
                    .min(deliverable);
            BigDecimal tolerance = dec(l.get("tolerancePct")).max(BigDecimal.ZERO).movePointLeft(2);
            boolean done = delivered.compareTo(deliverable.multiply(BigDecimal.ONE.subtract(tolerance))) >= 0;
            BigDecimal ratio = done ? BigDecimal.ONE : delivered.divide(deliverable, 10, RoundingMode.HALF_UP);
            total++;
            complete += done ? 1 : 0;
            ratioSum = ratioSum.add(ratio);
            BigDecimal value = dec(l.get("lineSubtotal")).abs();
            weighted = weighted.add(ratio.multiply(value));
            weight = weight.add(value);
        }
        BigDecimal ratio = null;
        if (total > 0) {
            ratio = VALUE.equals(b) && weight.signum() > 0 ? weighted.divide(weight, 4, RoundingMode.HALF_UP)
                    : ratioSum.divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP);
            ratio = ratio.min(BigDecimal.ONE).max(BigDecimal.ZERO);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("basis", b);
        out.put("ratio", ratio == null ? null : JsNumbers.js(ratio));
        out.put("linesComplete", complete);
        out.put("linesTotal", total);
        return out;
    }

    private static BigDecimal dec(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        if (v instanceof BigDecimal d) {
            return d;
        }
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }
}
