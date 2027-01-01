package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.pos.application.PosLines.Resolved;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Retail setting {@code removalsRequireApproval}: items leave a saved sale, and a parked sale is given up, only with a
 * manager's PIN (kind {@code void}: the approver holds {@code pos:override} and {@code pos:void}).
 */
@Component
public class RemovalApproval {

    private static final BigDecimal EPSILON = new BigDecimal("0.000001");

    private final ObjectProvider<PosSettingsService> settings;
    private final PosOverridesService overrides;

    public RemovalApproval(ObjectProvider<PosSettingsService> settings, PosOverridesService overrides) {
        this.settings = settings;
        this.overrides = overrides;
    }

    /** What a till recorded without a connection has happened already: it is not asked about again. */
    boolean needed() {
        return !OfflineReplay.active() && settings.getObject().removalsNeedApproval();
    }

    /** Verify the manager; {@code what} ends the sentence the till shows without one. */
    void require(String managerId, String pin, String what) {
        if (managerId == null || managerId.isEmpty()) {
            throw ApiException.forbidden("A manager approval and PIN are required to " + what);
        }
        overrides.verifyOperationApproval(managerId, pin, "void");
    }

    /** What {@code after} holds less of than {@code before}: a description and the quantity that is gone. */
    static List<Map<String, Object>> gone(List<Map<String, Object>> before, List<Resolved> after) {
        Map<String, BigDecimal> left = new LinkedHashMap<>();
        Map<String, Object> names = new LinkedHashMap<>();
        for (Map<String, Object> row : before) {
            String key = key(row.get("productId"), row.get("variantId"), row.get("menuItemId"), row.get("comboId"),
                    row.get("description"));
            left.merge(key, PosSql.dec(row.get("quantity")), BigDecimal::add);
            names.putIfAbsent(key, row.get("description"));
        }
        for (Resolved r : after) {
            left.computeIfPresent(key(r.productId(), r.variantId(), r.menuItemId(), r.comboId(), r.description()),
                    (k, qty) -> qty.subtract(PosSql.decOf(r.quantity())));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        left.forEach((key, qty) -> {
            if (qty.compareTo(EPSILON) > 0) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("description", names.get(key));
                one.put("quantity", PosSql.js(qty));
                out.add(one);
            }
        });
        return out;
    }

    private static String key(Object product, Object variant, Object menuItem, Object combo, Object description) {
        if (product == null && menuItem == null && combo == null) {
            return "text:" + description;
        }
        return product + "|" + variant + "|" + menuItem + "|" + combo;
    }
}
