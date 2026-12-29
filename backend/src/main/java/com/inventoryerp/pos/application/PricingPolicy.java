package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.dec;
import static com.inventoryerp.pos.application.PosSql.num;
import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Discount rules shared by quote and settle (port of {@code pricing-policy.ts}). Lines are JS-shaped maps
 * ({@code quantity}, {@code unitPrice}, {@code discountType}, {@code discountAmount}, {@code discountPercent},
 * {@code discountReason}); inputs carry {@code transactionDiscount*}, {@code discountReason}, {@code overrideById},
 * {@code overridePin}.
 */
@Component
public class PricingPolicy {

    /** Fallback when an org has not configured {@code discountApproval.tier1}. */
    public static final double DEFAULT_DISCOUNT_TIER1 = 10;
    public static final double DEFAULT_DISCOUNT_TIER1_AMOUNT = 0;

    /** {@code PricingAuthority}. */
    public record Verdict(double maxDiscountPercent, double threshold, double discountAmount, double thresholdAmount,
            boolean requiresReason, boolean requiresApproval, boolean hasDiscountPermission) {
        public Map<String, Object> toMap() {
            return Obj.of("maxDiscountPercent", PosSql.js(maxDiscountPercent), "threshold", PosSql.js(threshold),
                    "discountAmount", PosSql.js(discountAmount), "thresholdAmount", PosSql.js(thresholdAmount),
                    "requiresReason", requiresReason, "requiresApproval", requiresApproval,
                    "hasDiscountPermission", hasDiscountPermission);
        }
    }

    private final JdbcClient jdbc;
    private final PosOverridesService overrides;

    public PricingPolicy(JdbcClient jdbc, PosOverridesService overrides) {
        this.jdbc = jdbc;
        this.overrides = overrides;
    }

    /** Normalize line and order discounts once; quote and invoice use identical inputs. */
    public static List<Map<String, Object>> discountedLines(List<Map<String, Object>> lines, Map<String, Object> input) {
        String type = input.get("transactionDiscountType") == null ? "percentage"
                : input.get("transactionDiscountType").toString();
        BigDecimal value = dec("fixed_amount".equals(type) ? orZero(input.get("transactionDiscountAmount"))
                : orZero(input.get("transactionDiscountPercent")));
        if (value.signum() < 0 || ("percentage".equals(type) && value.compareTo(BigDecimal.valueOf(100)) > 0)) {
            throw ApiException.badRequest("Invalid order discount");
        }
        List<BigDecimal[]> amounts = new ArrayList<>();
        for (Map<String, Object> line : lines) {
            BigDecimal gross = dec(line.get("quantity")).multiply(dec(line.get("unitPrice")));
            BigDecimal discount = "fixed_amount".equals(line.get("discountType"))
                    ? dec(orZero(line.get("discountAmount")))
                    : div(gross.multiply(dec(orZero(line.get("discountPercent")))), BigDecimal.valueOf(100));
            if (gross.signum() < 0 || discount.signum() < 0 || discount.compareTo(gross) > 0) {
                throw ApiException.badRequest("Invalid line price or discount");
            }
            amounts.add(new BigDecimal[] {gross, discount, gross.subtract(discount)});
        }
        BigDecimal net = BigDecimal.ZERO;
        for (BigDecimal[] a : amounts) {
            net = net.add(a[2]);
        }
        if ("fixed_amount".equals(type) && value.compareTo(net) > 0) {
            throw ApiException.badRequest("Order discount exceeds the remaining subtotal");
        }
        BigDecimal allocated = BigDecimal.ZERO;
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            BigDecimal[] a = amounts.get(i);
            BigDecimal extra;
            if ("percentage".equals(type)) {
                extra = div(a[2].multiply(value), BigDecimal.valueOf(100));
            } else if (net.signum() == 0) {
                extra = BigDecimal.ZERO;
            } else if (i == lines.size() - 1) {
                extra = value.subtract(allocated);
            } else {
                extra = div(value.multiply(a[2]), net).setScale(6, RoundingMode.HALF_UP);
            }
            allocated = allocated.add(extra);
            Map<String, Object> l = new LinkedHashMap<>(lines.get(i));
            l.put("discountType", "fixed_amount");
            l.put("discountAmount", a[1].add(extra));
            l.put("discountPercent", 0);
            out.add(l);
        }
        return out;
    }

    private static Object orZero(Object v) {
        return v == null ? 0 : v;
    }

    private static BigDecimal div(BigDecimal a, BigDecimal b) {
        return a.divide(b, com.inventoryerp.kernel.common.Money.DECIMAL_JS);
    }

    /** Evaluate the discount rules without enforcing them. */
    public Verdict evaluate(List<Map<String, Object>> lines, Map<String, Object> input) {
        List<Map<String, Object>> discounted = discountedLines(lines, input);
        double max = 0;
        for (Map<String, Object> l : discounted) {
            double gross = num(l.get("quantity")) * num(l.get("unitPrice"));
            max = Math.max(max, gross > 0 ? num(l.get("discountAmount")) / gross * 100 : 0);
        }
        if (max == 0) {
            return new Verdict(0, DEFAULT_DISCOUNT_TIER1, 0, 0, false, false, true);
        }
        List<String> permissions = currentPermissions(TenantContext.userId());
        JsonNode approval = discountApproval();
        double threshold = resolveDiscountThreshold(approval == null ? null : approval.get("tier1"));
        double thresholdAmount = resolveDiscountAmountThreshold(approval == null ? null : approval.get("tier1Amount"));
        double discountAmount = 0;
        for (Map<String, Object> l : discounted) {
            discountAmount += num(l.get("discountAmount"));
        }
        boolean hasDiscount = permissions.contains("pos:discount");
        Object orderDiscountRaw = PosSql.truthy(input.get("transactionDiscountPercent"))
                ? input.get("transactionDiscountPercent") : input.get("transactionDiscountAmount");
        boolean orderDiscount = num(orderDiscountRaw) > 0;
        boolean everyLineReasoned = true;
        for (Map<String, Object> l : lines) {
            boolean discountedLine = PosSql.truthy(num(l.get("discountPercent")))
                    || PosSql.truthy(num(l.get("discountAmount")));
            Object reason = l.get("discountReason");
            if (discountedLine && (reason == null || reason.toString().trim().isEmpty())) {
                everyLineReasoned = false;
            }
        }
        Object reason = input.get("discountReason");
        boolean noReason = reason == null || reason.toString().trim().isEmpty();
        boolean requiresReason = noReason && (orderDiscount || !everyLineReasoned);
        boolean requiresApproval = !hasDiscount || max > threshold
                || (thresholdAmount > 0 && discountAmount > thresholdAmount);
        return new Verdict(max, threshold, discountAmount, thresholdAmount, requiresReason, requiresApproval,
                hasDiscount);
    }

    private PosPriceLists tillLists;

    /** ADR-S113: which price lists a customer has anyway (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setTillLists(PosPriceLists tillLists) {
        this.tillLists = tillLists;
    }

    /** {@link #assertAuthority(List, Map)} for a sale that is about to be billed: also the price list chosen for it. */
    public double assertAuthority(List<Map<String, Object>> lines, Map<String, Object> input,
            PosSaleApprovals.Sale sale) {
        assertPriceList(sale, input);
        return assertAuthority(lines, input);
    }

    /** Input key: who approved the price list chosen for the sale ({@link PosSaleApprovals.By}, set below). */
    public static final String PRICE_LIST_BY = "_priceListBy";
    /** Input key: why the chosen price list of a sale from an offline till has no approval that counts (set below). */
    static final String PRICE_LIST_PROBLEM = "_priceListProblem";

    /**
     * ADR-S113: a price list chosen by hand that the bill's customer does not have anyway needs the
     * {@code pos:price_override} right, else a manager's approval for {@code price_list}: the one named with the
     * payment, or the one kept with the order for exactly this sale. A sale from an offline till is never refused, the
     * customer has paid: without an approval it is kept and flagged ({@link PosPriceLists#flag}).
     */
    void assertPriceList(PosSaleApprovals.Sale sale, Map<String, Object> input) {
        input.remove(PRICE_LIST_BY);
        input.remove(PRICE_LIST_PROBLEM);
        if (sale.pricelistId() == null || !tillLists.needsApproval(sale.pricelistId(), sale.partnerId())) {
            return;
        }
        boolean offline = com.inventoryerp.kernel.common.OfflineReplay.active();
        boolean mayDecide = TenantContext.has(com.inventoryerp.kernel.security.Permissions.POS__PRICE_OVERRIDE);
        String approver = approver(input, PosSaleApprovals.PRICE_LIST);
        if (kept(input, approver, PosSaleApprovals.PRICE_LIST)) {
            // One approved before the payment stays approved by that manager, whoever takes the money.
            input.put(PRICE_LIST_BY, new PosSaleApprovals.By(approver, true));
        } else if (offline) {
            OfflineApproval state = offlineApproval(input, PosSaleApprovals.PRICE_LIST);
            if (state == OfflineApproval.CHECKED) {
                input.put(PRICE_LIST_BY, new PosSaleApprovals.By(approver, true));
            } else if (state != OfflineApproval.REPORTED && mayDecide) {
                // Whoever sold it decides themselves. Who that was, only the till says.
                input.put(PRICE_LIST_BY, new PosSaleApprovals.By(TenantContext.userId(), false));
            } else if (state == OfflineApproval.MISSING) {
                input.put(PRICE_LIST_PROBLEM, "no manager approval");
                PosPriceLists.flag(input, "The price list needs a manager's approval for this customer, and none came");
            } else if (state == OfflineApproval.NOT_VERIFIED) {
                input.put(PRICE_LIST_PROBLEM, "manager approval not verified");
                PosPriceLists.flag(input, "The approval of the price list could not be verified");
            } // else the till names somebody: PosSaleApprovals records it, and says when they had no right to
        } else if (mayDecide) {
            input.put(PRICE_LIST_BY, new PosSaleApprovals.By(TenantContext.userId(), true));
        } else if (approver == null) {
            throw ApiException.forbidden("This price list requires manager approval and PIN");
        } else {
            verifySaleApproval(input, PosSaleApprovals.PRICE_LIST);
            input.put(PRICE_LIST_BY, new PosSaleApprovals.By(approver, true));
        }
    }

    /**
     * The approval of {@code kind} on a sale from an offline till: {@code CHECKED} by the server (kept with the order,
     * or named with the sale and verified now), {@code REPORTED} by the till for a manager who has the right to it,
     * {@code REFUSED} when that manager has not, {@code NOT_VERIFIED} for one that is named and wrong.
     */
    private enum OfflineApproval { CHECKED, REPORTED, REFUSED, NOT_VERIFIED, MISSING }

    private OfflineApproval offlineApproval(Map<String, Object> input, String kind) {
        if (approver(input, kind) != null) {
            try {
                verifySaleApproval(input, kind);
                return OfflineApproval.CHECKED;
            } catch (RuntimeException e) {
                return OfflineApproval.NOT_VERIFIED;
            }
        }
        PosSaleApprovals.Reported said = PosSaleApprovals.reported(input);
        return said == null || !said.names(kind) ? OfflineApproval.MISSING
                : said.covers(kind) ? OfflineApproval.REPORTED : OfflineApproval.REFUSED;
    }

    /**
     * Who approves {@code kind} on this sale: the manager the request names, else the one whose approval is kept with
     * the order and covers it ({@link PosSaleApprovals}); null when nobody does.
     */
    static String approver(Map<String, Object> input, String kind) {
        String named = PosSql.str(input, "overrideById");
        PosSaleApprovals.Kept kept = PosSaleApprovals.kept(input);
        return PosSql.truthy(named) ? named : kept != null && kept.covers(kind) ? kept.approvedById() : null;
    }

    /** Verifies the approval of {@code kind} by its {@link #approver}, unless it is one kept with the order. */
    void verifySaleApproval(Map<String, Object> input, String kind) {
        String managerId = approver(input, kind);
        if (!kept(input, managerId, kind)) { // a kept one was checked when this payment read it
            verifySaleApproval(managerId, PosSql.str(input, "overridePin"), kind);
        }
    }

    private static boolean kept(Map<String, Object> input, String managerId, String kind) {
        PosSaleApprovals.Kept kept = PosSaleApprovals.kept(input);
        return kept != null && kept.approvedById().equals(managerId) && kept.covers(kind);
    }

    /** Input key set when an offline replay kept a discount it could not authorise (value: why). */
    public static final String OFFLINE_DISCOUNT_FLAG = "_offlineDiscountUnapproved";

    /** Enforce: reason + manager approval when above the threshold. Returns the max discount %. */
    public double assertAuthority(List<Map<String, Object>> lines, Map<String, Object> input) {
        assertPriceOverrides(lines, input);
        Verdict v = evaluate(lines, input);
        if (v.maxDiscountPercent() == 0) {
            return 0;
        }
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            // R-series (audit P0-1): an offline sale already happened and the customer paid. A discount the device took
            // without a reason or a verifiable manager approval is kept and flagged for review, never dead-lettered.
            String problem = v.requiresReason() ? "no reason" : null;
            if (problem == null && v.requiresApproval()) {
                problem = switch (offlineApproval(input, "discount")) {
                    case CHECKED, REPORTED -> null;
                    case REFUSED -> "approved by somebody who may not";
                    case NOT_VERIFIED -> "manager approval not verified";
                    case MISSING -> "no manager approval";
                };
            }
            if (problem != null && input != null) {
                String note = "Offline discount without approval (" + problem + ")";
                Object notes = input.get("notes");
                if (notes == null || !notes.toString().contains("Offline discount without approval")) {
                    input.put("notes", notes == null || notes.toString().isBlank() ? note : notes + " | " + note);
                }
                input.put(OFFLINE_DISCOUNT_FLAG, problem);
            }
            return v.maxDiscountPercent();
        }
        if (v.requiresReason()) {
            throw ApiException.badRequest("A discount reason is required");
        }
        if (v.requiresApproval()) {
            if (approver(input, "discount") == null) {
                throw ApiException.forbidden("This discount requires manager approval and PIN");
            }
            verifySaleApproval(input, "discount");
        }
        return v.maxDiscountPercent();
    }

    /** {@code settings.discountApproval} of the current org. */
    public JsonNode discountApproval() {
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT settings FROM \"Organization\" WHERE id = ?").param(org()));
        Object settings = row == null ? null : row.get("settings");
        if (settings instanceof JsonNode n && n.isObject()) {
            JsonNode d = n.get("discountApproval");
            return d != null && d.isObject() ? d : null;
        }
        return null;
    }

    /** The org's tier-1 threshold, clamped and defaulted. */
    public static double resolveDiscountThreshold(JsonNode configured) {
        double n = configured == null || configured.isNull() ? DEFAULT_DISCOUNT_TIER1 : jsNumber(configured);
        return Double.isFinite(n) ? Math.max(0, Math.min(100, n)) : DEFAULT_DISCOUNT_TIER1;
    }

    public static double resolveDiscountAmountThreshold(JsonNode configured) {
        double n = configured == null || configured.isNull() ? DEFAULT_DISCOUNT_TIER1_AMOUNT : jsNumber(configured);
        return Double.isFinite(n) && n > 0 ? n : DEFAULT_DISCOUNT_TIER1_AMOUNT;
    }

    static double jsNumber(JsonNode n) {
        if (n.isNumber()) {
            return n.asDouble();
        }
        if (n.isBoolean()) {
            return n.asBoolean() ? 1 : 0;
        }
        if (n.isString()) {
            return com.inventoryerp.kernel.common.JsNumbers.number(n.asString());
        }
        return Double.NaN;
    }

    /** A-030: the caller's live permissions from their current roles. */
    public List<String> currentPermissions(String userId) {
        if (userId == null) {
            return List.of();
        }
        return jdbc.sql("SELECT DISTINCT p FROM \"User\" u JOIN \"_UserRoles\" ur ON ur.\"B\" = u.id"
                        + " JOIN \"Role\" r ON r.id = ur.\"A\", unnest(r.permissions) p"
                        + " WHERE u.id = ? AND u.\"isActive\" = true AND u.\"deletedAt\" IS NULL")
                .param(userId).query(String.class).list();
    }

    /** Input key: the user who approved the bill's manual price changes (set by {@link #assertPriceOverrides}). */
    public static final String PRICE_OVERRIDE_BY = "_priceOverrideBy";

    /**
     * R-series (docs/spec/pos-retail.md): lines whose price the cashier changed ({@code originalUnitPrice} set) need the
     * {@code pos:price_override} right, else a manager approval for {@code price_change} ({@code overrideById} + PIN, or
     * the transaction-bound approval). An offline replay is never refused: the change is noted and flagged
     * ({@link #OFFLINE_DISCOUNT_FLAG}) for review.
     */
    void assertPriceOverrides(List<Map<String, Object>> lines, Map<String, Object> input) {
        if (lines == null || lines.stream().noneMatch(l -> l != null && l.get("originalUnitPrice") != null)) {
            return;
        }
        if (TenantContext.has(com.inventoryerp.kernel.security.Permissions.POS__PRICE_OVERRIDE)) {
            if (input != null) {
                input.put(PRICE_OVERRIDE_BY, TenantContext.userId());
            }
            return;
        }
        String approver = approver(input, "price_change");
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            String problem = switch (offlineApproval(input, "price_change")) {
                case CHECKED, REPORTED -> null;
                case REFUSED -> "price change approved by somebody who may not";
                case NOT_VERIFIED -> "price change approval not verified";
                case MISSING -> "price change without manager approval";
            };
            if (input != null) {
                if (problem != null) {
                    String note = "Offline " + problem;
                    Object notes = input.get("notes");
                    if (notes == null || !notes.toString().contains(note)) {
                        input.put("notes", notes == null || notes.toString().isBlank() ? note : notes + " | " + note);
                    }
                    input.put(OFFLINE_DISCOUNT_FLAG, problem);
                } else if (approver != null) { // one the till reports is kept apart (PosSaleApprovals)
                    input.put(PRICE_OVERRIDE_BY, approver);
                }
            }
            return;
        }
        if (approver == null) {
            throw ApiException.forbidden("This price change requires manager approval and PIN");
        }
        verifySaleApproval(input, "price_change");
        if (input != null) {
            input.put(PRICE_OVERRIDE_BY, approver);
        }
    }

    /** What a manager can approve on one sale: a discount, a changed price, selling below cost, a chosen price list. */
    private static final java.util.Set<String> SALE_KINDS = java.util.Set.of("discount", "price_change",
            PosBelowCost.APPROVAL, PosSaleApprovals.PRICE_LIST);

    /**
     * Verifies a manager's approval of {@code kind} on a sale. A sale carries one transaction-bound approval for all
     * that needs one on it, given for the kind the till asked for: the same manager then also needs the approver right
     * of {@code kind}.
     */
    void verifySaleApproval(String managerId, String pin, String kind) {
        com.inventoryerp.kernel.idempotency.BusinessOutcome.Operation op =
                com.inventoryerp.kernel.idempotency.BusinessOutcome.current();
        if (op != null && managerId.equals(op.approvedById()) && op.approvedKind() != null
                && SALE_KINDS.contains(op.approvedKind())) {
            overrides.assertCanOverride(managerId, kind);
            return;
        }
        overrides.verifyOperationApproval(managerId, pin, kind);
    }

    /** A sale that names an approver must carry a real approval of it, whatever it was given for. */
    void verifyNamedApprover(Map<String, Object> input) {
        String managerId = PosSql.str(input, "overrideById");
        PosSaleApprovals.Kept kept = PosSaleApprovals.kept(input);
        if (!PosSql.truthy(managerId) || kept != null && kept.approvedById().equals(managerId)) {
            return;
        }
        com.inventoryerp.kernel.idempotency.BusinessOutcome.Operation op =
                com.inventoryerp.kernel.idempotency.BusinessOutcome.current();
        boolean granted = op != null && managerId.equals(op.approvedById()) && op.approvedKind() != null
                && SALE_KINDS.contains(op.approvedKind());
        verifySaleApproval(managerId, PosSql.str(input, "overridePin"), granted ? op.approvedKind() : "discount");
    }
}
