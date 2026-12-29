package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.core.application.PricingEngine;
import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.PreparedLine;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * R-series (docs/spec/pos-retail.md "Selling below cost", owner decision 2026-12-23): when the organisation asks for it
 * ({@code retail.belowCostRequiresApproval}), a till line sold for less than it costs needs a manager's approval and a
 * reason, and leaves a record on its invoice in the append-only audit trail.
 *
 * <p>A line is compared on its own, never against the rest of the bill: what it brings in without tax after every
 * discount (its share of a bill discount included), against what issuing its stock from the till's location costs now
 * ({@link StockService#currentCostOf}) — the product in its sales unit, or the components of a combo or stock-tracked
 * menu item with their extras. An item without a known cost is not judged. Whatever made the price low (a changed
 * price, a discount, a price list, the price of the item itself) counts, and a manager at the till approves like
 * anybody else.
 *
 * <p>ADR-S113: with {@code retail.minimumMarginRequiresApproval} a line needs the same approval, reason and record when
 * it earns something, but less than the smallest margin the company set for it (its margin floors,
 * {@link PricingEngine#smallestMargin}). The figures are the ones above: a margin of 10 % asks for a line that brings
 * in less than its cost divided by 0.9.
 *
 * <p>The till is told which lines are concerned, never what they cost: costs stay with those who may see them.
 */
@Component
public class PosBelowCost {

    /** The kind of the audit row a below-cost sale leaves on its invoice. */
    public static final String KIND = "below_cost_sale";
    /** The same for a sale with no line below cost, but one below the smallest margin (ADR-S113). */
    public static final String MARGIN_KIND = "below_margin_sale";
    /** The override kind its manager approves ({@link PosOverridesService#APPROVER_PERMISSION}). */
    public static final String APPROVAL = "below_cost";
    /** What such a sale of an offline till lacks when a manager approved it there: the server saw no PIN (ADR-S113). */
    static final String TILL_REPORTED = "approval reported by the till";

    /** Differences up to this share of the cost are rounding of prices and averages, not a sale below cost. */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.001");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int MAX_REASON = 500;

    /** Whose sale is judged, and at which till: the shift, the customer and the branch the bill names. */
    public record Bill(String cashSessionId, String partnerId, String branchId) {

        /** The bill of this order for {@code partnerId}; in the shift of its payment when the order has none. */
        static Bill of(Map<String, Object> order, Object partnerId, Object cashSessionId) {
            Object shift = order.get("cashSessionId") != null ? order.get("cashSessionId") : cashSessionId;
            return new Bill((String) shift, (String) partnerId, (String) order.get("branchId"));
        }

        static Bill of(Map<String, Object> cart) {
            return new Bill((String) cart.get("cashSessionId"), (String) cart.get("partnerId"),
                    (String) cart.get("branchId"));
        }
    }

    /**
     * A line sold for too little: what it brings in without tax and what it costs, in the organisation's currency.
     * {@code minMargin}: null when it is below its cost, else the smallest margin (percent of the price) it is under.
     */
    public record Line(int index, String productId, String menuItemId, String comboId, String variantId,
            String description, BigDecimal quantity, BigDecimal net, BigDecimal cost, BigDecimal minMargin) {

        boolean belowCost() {
            return minMargin == null;
        }

        /** What the line loses; nothing when it only earns too little. */
        BigDecimal loss() {
            return belowCost() ? cost.subtract(net) : BigDecimal.ZERO;
        }

        Map<String, Object> toMap() {
            return PosSql.defined("line", index + 1, "productId", productId, "menuItemId", menuItemId, "comboId", comboId,
                    "variantId", variantId, "description", description, "quantity", JsNumbers.dec(quantity),
                    "net", JsNumbers.dec(net), "cost", JsNumbers.dec(cost), "loss",
                    belowCost() ? JsNumbers.dec(loss()) : null, "minMarginPercent",
                    belowCost() ? null : JsNumbers.dec(minMargin));
        }
    }

    /**
     * The lines of a bill sold for too little, why, and who approved them. {@code problem}: what was missing on a sale
     * an offline till had already made; such a sale is kept and recorded as not approved.
     */
    public record Finding(List<Line> lines, String reason, String approvedById, String problem) {

        static final Finding NONE = new Finding(List.of(), null, null, null);
    }

    private final JdbcClient jdbc;
    private final PosSettingsService settings;
    private final PricingPolicy pricing;
    private final StockService stock;
    private final PosStockSnapshot snapshots;
    private final PosStockLocation locations;
    private final UomConversionService uom;
    private final DocumentBuilderService builder;
    private final AuditService audit;
    private final PosPriceLists tillLists;
    private final ObjectProvider<PricingEngine> engine;

    public PosBelowCost(JdbcClient jdbc, PosSettingsService settings, PricingPolicy pricing, StockService stock,
            PosStockSnapshot snapshots, PosStockLocation locations, UomConversionService uom,
            DocumentBuilderService builder, AuditService audit, PosPriceLists tillLists,
            ObjectProvider<PricingEngine> engine) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.pricing = pricing;
        this.stock = stock;
        this.snapshots = snapshots;
        this.locations = locations;
        this.uom = uom;
        this.builder = builder;
        this.audit = audit;
        this.tillLists = tillLists;
        this.engine = engine;
    }

    /** The organisation asks for an approval and a reason below cost, below its smallest margin, or both. */
    public boolean active() {
        return active(settings.retail());
    }

    private static boolean active(RetailSettings rules) {
        return rules.belowCostRequiresApproval() || rules.minimumMarginRequiresApproval();
    }

    /**
     * The lines of {@code items} (cart lines or order lines, each with its {@code modifiers}) that are below cost or
     * below the smallest margin; empty when the organisation does not ask. {@code prepared}: the same lines priced and
     * discounted, in order (any further ones, a service charge or a rounding line, are not goods).
     */
    public List<Line> find(List<Map<String, Object>> items, List<PreparedLine> prepared, Bill bill) {
        RetailSettings rules = settings.retail();
        if (items.isEmpty() || !active(rules)) {
            return List.of();
        }
        Map<String, Object> shift = shift(bill.cashSessionId());
        String location = locations.resolve(org(), (String) shift.get("locationId"));
        Object branchId = shift.get("branchId") != null ? shift.get("branchId") : bill.branchId();
        Margins margins = !rules.minimumMarginRequiresApproval() ? null : new Margins(engine.getIfAvailable(),
                tillLists.namedCustomer(bill.partnerId()), (String) branchId);
        BigDecimal unit = BigDecimal.ONE.movePointLeft(builder.moneyScale());
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < items.size() && i < prepared.size(); i++) {
            Map<String, Object> it = items.get(i);
            PreparedLine p = prepared.get(i);
            if (PosInvoiceService.noStockLine(it) || p.quantity() == null || p.quantity().signum() <= 0) {
                continue;
            }
            BigDecimal cost = cost(it, p, location);
            if (cost.signum() <= 0) {
                continue;
            }
            boolean belowCost = under(cost, p.subtotal(), unit);
            BigDecimal margin = margins == null || belowCost && rules.belowCostRequiresApproval() ? null
                    : margins.of(it.get("menuItemId") != null || it.get("comboId") != null ? null
                            : (String) it.get("productId"));
            boolean belowMargin = margin != null && under(priceFor(cost, margin), p.subtotal(), unit);
            if (belowMargin || belowCost && rules.belowCostRequiresApproval()) {
                out.add(new Line(i, (String) it.get("productId"), (String) it.get("menuItemId"),
                        (String) it.get("comboId"), (String) it.get("variantId"), (String) it.get("description"),
                        p.quantity(), p.subtotal(), cost.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros(),
                        belowCost ? null : margin));
            }
        }
        return out;
    }

    /** What goods of this cost have to bring in for a margin of {@code percent} of the price. */
    private static BigDecimal priceFor(BigDecimal cost, BigDecimal percent) {
        BigDecimal left = BigDecimal.ONE.subtract(percent.divide(HUNDRED, 10, RoundingMode.HALF_UP));
        return cost.divide(left, 6, RoundingMode.HALF_UP);
    }

    /** {@code net} is less than {@code needed} by more than rounding. */
    private static boolean under(BigDecimal needed, BigDecimal net, BigDecimal unit) {
        return needed.subtract(net).compareTo(needed.multiply(TOLERANCE).max(unit)) >= 0;
    }

    /** The smallest margins of one bill, for its customer and branch. */
    private record Margins(PricingEngine engine, String partnerId, String branchId) {

        BigDecimal of(String productId) {
            return engine == null ? null : engine.smallestMargin(productId, partnerId, branchId, BusinessZone.today());
        }
    }

    /**
     * What the quote of a cart says about it, in its {@code authority}: the numbers of the lines (from 0) below cost
     * and of those below the smallest margin, each only when there are any. What an item costs is not the till's to
     * know.
     */
    static void mark(Map<String, Object> authority, List<Line> lines) {
        List<Integer> cost = lines.stream().filter(Line::belowCost).map(Line::index).toList();
        List<Integer> margin = lines.stream().filter(l -> !l.belowCost()).map(Line::index).toList();
        if (!cost.isEmpty()) {
            authority.put("belowCostLines", cost);
        }
        if (!margin.isEmpty()) {
            authority.put("belowMarginLines", margin);
        }
    }

    /**
     * {@link #find}, refused unless {@code input} carries a reason ({@code belowCostReason}) and a manager's approval
     * ({@code overrideById} with the approval of this sale, or their PIN; or the approval kept with the order). A sale
     * an offline till already made is never refused.
     */
    public Finding check(List<Map<String, Object>> items, List<PreparedLine> prepared, Bill bill,
            Map<String, Object> input) {
        List<Line> lines = find(items, prepared, bill);
        if (lines.isEmpty()) {
            return Finding.NONE;
        }
        String reason = reason(input);
        String approver = PricingPolicy.approver(input, APPROVAL);
        boolean named = approver != null;
        if (OfflineReplay.active()) {
            PosSaleApprovals.Reported said = PosSaleApprovals.reported(input);
            String problem = null;
            if (!named) {
                problem = said != null && said.covers(APPROVAL) ? TILL_REPORTED : "no manager approval";
            } else {
                try {
                    pricing.verifySaleApproval(input, APPROVAL);
                } catch (RuntimeException e) {
                    problem = "manager approval not verified";
                }
            }
            String by = problem == null ? approver : null;
            return new Finding(lines, reason, by, problem == null && reason == null ? "no reason" : problem);
        }
        String what = lines.stream().allMatch(Line::belowCost) ? "below cost"
                : "below cost or below the smallest margin";
        if (!named) {
            throw ApiException.forbidden("Selling " + what + " requires manager approval and PIN: " + names(lines));
        }
        if (reason == null) {
            throw ApiException.badRequest("A reason for selling " + what + " is required: " + names(lines));
        }
        pricing.verifySaleApproval(input, APPROVAL);
        return new Finding(lines, reason, approver, null);
    }

    /** The record of such a sale, in the transaction of its invoice: the sale and its record stand or fall together. */
    public void record(Finding f, String invoiceId, String invoiceNumber, String orderId, String cashSessionId) {
        if (f.lines().isEmpty()) {
            return;
        }
        BigDecimal net = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal loss = BigDecimal.ZERO;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Line l : f.lines()) {
            net = net.add(l.net());
            cost = cost.add(l.cost());
            loss = loss.add(l.loss());
            lines.add(l.toMap());
        }
        Map<String, Object> row = Obj.of("kind", f.lines().stream().anyMatch(Line::belowCost) ? KIND : MARGIN_KIND,
                "invoiceNumber", invoiceNumber, "orderId", orderId, "cashSessionId", cashSessionId, "reason",
                f.reason(), "approved", f.problem() == null, "approvedById", f.approvedById());
        if (f.problem() != null) {
            row.put("problem", f.problem());
        }
        row.putAll(Obj.of("net", JsNumbers.dec(net), "cost", JsNumbers.dec(cost), "loss", JsNumbers.dec(loss), "lines",
                lines));
        audit.recordWithCommand(AuditInput.of("Invoice", invoiceId, f.problem() == null ? "approve" : "update", null, row));
    }

    private static String reason(Map<String, Object> input) {
        String r = PosSql.str(input, "belowCostReason");
        PosSaleApprovals.Kept kept = PosSaleApprovals.kept(input);
        PosSaleApprovals.Reported said = PosSaleApprovals.reported(input);
        if ((r == null || r.isBlank()) && kept != null && kept.covers(APPROVAL)) {
            r = kept.reason(); // given with the approval that is kept with the order (ADR-S113)
        } else if ((r == null || r.isBlank()) && said != null && said.names(APPROVAL)) {
            r = said.reason(); // given at the till with the approval it reports
        }
        if (r == null || r.isBlank()) {
            return null;
        }
        String t = r.trim();
        return t.length() > MAX_REASON ? t.substring(0, MAX_REASON) : t;
    }

    private static String names(List<Line> lines) {
        List<String> names = lines.stream().map(Line::description).distinct().toList();
        return names.size() <= 3 ? String.join(", ", names)
                : String.join(", ", names.subList(0, 3)) + " and " + (names.size() - 3) + " more";
    }

    /** What the line's stock costs now; zero when no cost is known. */
    private BigDecimal cost(Map<String, Object> it, PreparedLine p, String location) {
        BigDecimal cost = BigDecimal.ZERO;
        String productId = (String) it.get("productId");
        if (it.get("menuItemId") == null && it.get("comboId") == null && productId != null) {
            BigDecimal factor = p.uomFactor() != null ? p.uomFactor() : uom.tryFactorToBase(productId, p.uomId());
            if (factor == null) {
                return cost; // a unit that does not convert (offline replay): nothing to compare
            }
            cost = stock.currentCostOf(productId, p.variantId(), location, p.quantity().multiply(factor),
                    PosSql.strings(it.get("serialNumbers")), (String) it.get("lotId"));
        }
        for (Object[] m : PosStockSnapshot.moves(snapshots.entry(it, org()), p.quantity())) {
            String component = (String) m[0];
            BigDecimal factor = m[3] != null ? (BigDecimal) m[3] : uom.tryFactorToBase(component, (String) m[2]);
            if (component != null && factor != null) {
                cost = cost.add(stock.currentCostOf(component, (String) m[4], location,
                        ((BigDecimal) m[1]).multiply(factor), null, null));
            }
        }
        return cost;
    }

    /** The till's shift: its stock location (its own, else its register's) and its branch, null when it has none. */
    private Map<String, Object> shift(String cashSessionId) {
        Map<String, Object> s = cashSessionId == null ? null : SqlRows.one(jdbc.sql("SELECT"
                + " COALESCE(cs.\"registerLocationId\", cr.\"locationId\") AS \"locationId\", cs.\"branchId\""
                + " FROM \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\""
                + " WHERE cs.id = ? AND cs.\"organizationId\" = ?").params(cashSessionId, org()));
        return s == null ? Map.of() : s;
    }

    /** Cart lines as {@link #find} reads them. */
    static List<Map<String, Object>> cart(List<PosLines.Resolved> lines) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (PosLines.Resolved r : lines) {
            Map<String, Object> m = new LinkedHashMap<>(r.toMap());
            m.put("serialNumbers", r.extras().serialNumbers());
            m.put("lotId", r.extras().lotId());
            out.add(m);
        }
        return out;
    }
}
