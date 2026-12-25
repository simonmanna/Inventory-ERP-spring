package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * The cost model shared by every simulator (DC-COST-1..4). An income-statement account behaves in one of four ways
 * when volume or price changes; the default follows the account's report section and an override in
 * {@code DcCostClass} replaces it. The defaults are proposals awaiting the owner's sign-off (spec §Sign-off).
 *
 * <ul>
 *   <li>{@code variable_unit}: moves with volume (cost of sales);</li>
 *   <li>{@code variable_revenue}: moves with revenue, so with price and volume (returns and discounts, payment fees,
 *       commissions);</li>
 *   <li>{@code fixed}: moves only by an explicit driver;</li>
 *   <li>{@code step_fixed}: fixed up to a capacity in % of today's volume, then one more step.</li>
 * </ul>
 * Income accounts are {@code income} and cannot be overridden.
 */
@Component
public class CostClasses {

    public static final Set<String> BEHAVIOURS = Set.of("variable_unit", "variable_revenue", "fixed", "step_fixed");
    public static final Set<String> COST_SECTIONS = Set.of("contra_revenue", "cogs", "operating_expense",
            "other_expense");

    /** Behaviour and directness of an account. */
    public record CostClass(String behaviour, String directness, java.math.BigDecimal stepCapacity,
            boolean overridden) {}

    private final DcDb db;

    CostClasses(DcDb db) {
        this.db = db;
    }

    /** DC-COST-2: the default of a report section. */
    public static CostClass defaultFor(String section) {
        return switch (section == null ? "" : section) {
            case "cogs" -> new CostClass("variable_unit", "direct", null, false);
            case "contra_revenue" -> new CostClass("variable_revenue", "direct", null, false);
            case "operating_expense", "other_expense" -> new CostClass("fixed", "indirect", null, false);
            default -> new CostClass("income", "direct", null, false);
        };
    }

    /** accountId → override of the current company. */
    Map<String, CostClass> overrides() {
        Map<String, CostClass> out = new LinkedHashMap<>();
        for (Map<String, Object> r : db.rows("SELECT \"accountId\", behaviour, directness, \"stepCapacity\" FROM"
                + " \"DcCostClass\" WHERE \"organizationId\" = ?", DcDb.org())) {
            out.put((String) r.get("accountId"), new CostClass((String) r.get("behaviour"), (String) r.get(
                    "directness"), r.get("stepCapacity") == null ? null : DcDb.dec(r.get("stepCapacity")), true));
        }
        return out;
    }

    /** The class of one account: its override, else the default of its section. */
    static CostClass effective(String accountId, String section, Map<String, CostClass> overrides) {
        CostClass o = overrides.get(accountId);
        return o != null && COST_SECTIONS.contains(section) ? o : defaultFor(section);
    }

    static void validate(String section, String behaviour, String directness, java.math.BigDecimal stepCapacity) {
        if (!COST_SECTIONS.contains(section)) {
            throw ApiException.badRequest("Only cost and deduction accounts have a cost class");
        }
        if (!BEHAVIOURS.contains(behaviour)) {
            throw ApiException.badRequest("behaviour must be one of variable_unit, variable_revenue, fixed, step_fixed");
        }
        if (!"direct".equals(directness) && !"indirect".equals(directness)) {
            throw ApiException.badRequest("directness must be direct or indirect");
        }
        if ("step_fixed".equals(behaviour) != (stepCapacity != null)) {
            throw ApiException.badRequest("stepCapacity is required for step_fixed and only for step_fixed");
        }
        if (stepCapacity != null && stepCapacity.signum() <= 0) {
            throw ApiException.badRequest("stepCapacity must be greater than 0");
        }
    }
}
