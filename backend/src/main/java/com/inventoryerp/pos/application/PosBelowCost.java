package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.PreparedLine;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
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
 * <p>The till is told which lines are concerned, never what they cost: costs stay with those who may see them.
 */
@Component
public class PosBelowCost {

    /** The kind of the audit row a below-cost sale leaves on its invoice. */
    public static final String KIND = "below_cost_sale";
    /** The override kind its manager approves ({@link PosOverridesService#APPROVER_PERMISSION}). */
    public static final String APPROVAL = "below_cost";

    /** Differences up to this share of the cost are rounding of prices and averages, not a sale below cost. */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.001");
    private static final int MAX_REASON = 500;

    /** A line below cost: what it brings in without tax and what it costs, in the organisation's currency. */
    public record Line(int index, String productId, String menuItemId, String comboId, String variantId,
            String description, BigDecimal quantity, BigDecimal net, BigDecimal cost) {

        Map<String, Object> toMap() {
            return PosSql.defined("line", index + 1, "productId", productId, "menuItemId", menuItemId, "comboId", comboId,
                    "variantId", variantId, "description", description, "quantity", JsNumbers.dec(quantity),
                    "net", JsNumbers.dec(net), "cost", JsNumbers.dec(cost), "loss", JsNumbers.dec(cost.subtract(net)));
        }
    }

    /**
     * The lines of a bill below cost, why, and who approved them. {@code problem}: what was missing on a sale an
     * offline till had already made; such a sale is kept and recorded as not approved.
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

    public PosBelowCost(JdbcClient jdbc, PosSettingsService settings, PricingPolicy pricing, StockService stock,
            PosStockSnapshot snapshots, PosStockLocation locations, UomConversionService uom,
            DocumentBuilderService builder, AuditService audit) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.pricing = pricing;
        this.stock = stock;
        this.snapshots = snapshots;
        this.locations = locations;
        this.uom = uom;
        this.builder = builder;
        this.audit = audit;
    }

    /** The organisation asks for an approval and a reason below cost. */
    public boolean active() {
        return settings.retail().belowCostRequiresApproval();
    }

    /**
     * The lines of {@code items} (cart lines or order lines, each with its {@code modifiers}) that are below cost;
     * empty when the organisation does not ask. {@code prepared}: the same lines priced and discounted, in order (any
     * further ones, a service charge or a rounding line, are not goods).
     */
    public List<Line> find(List<Map<String, Object>> items, List<PreparedLine> prepared, String cashSessionId) {
        if (items.isEmpty() || !active()) {
            return List.of();
        }
        String location = locations.resolve(org(), sessionLocation(cashSessionId));
        BigDecimal smallest = BigDecimal.ONE.movePointLeft(builder.moneyScale());
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < items.size() && i < prepared.size(); i++) {
            Map<String, Object> it = items.get(i);
            PreparedLine p = prepared.get(i);
            if (PosInvoiceService.noStockLine(it) || p.quantity() == null || p.quantity().signum() <= 0) {
                continue;
            }
            BigDecimal cost = cost(it, p, location);
            BigDecimal tolerance = cost.multiply(TOLERANCE).max(smallest);
            if (cost.signum() > 0 && cost.subtract(p.subtotal()).compareTo(tolerance) >= 0) {
                out.add(new Line(i, (String) it.get("productId"), (String) it.get("menuItemId"),
                        (String) it.get("comboId"), (String) it.get("variantId"), (String) it.get("description"),
                        p.quantity(), p.subtotal(), cost.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros()));
            }
        }
        return out;
    }

    /**
     * {@link #find}, refused unless {@code input} carries a reason ({@code belowCostReason}) and a manager's approval
     * ({@code overrideById} with the approval of this sale, or their PIN; or the approval kept with the order). A sale
     * an offline till already made is never refused.
     */
    public Finding check(List<Map<String, Object>> items, List<PreparedLine> prepared, String cashSessionId,
            Map<String, Object> input) {
        List<Line> lines = find(items, prepared, cashSessionId);
        if (lines.isEmpty()) {
            return Finding.NONE;
        }
        String reason = reason(input);
        String approver = PricingPolicy.approver(input, APPROVAL);
        boolean named = approver != null;
        if (OfflineReplay.active()) {
            String problem = null;
            if (!named) {
                problem = "no manager approval";
            } else {
                try {
                    pricing.verifySaleApproval(input, APPROVAL);
                } catch (RuntimeException e) {
                    problem = "manager approval not verified";
                }
            }
            if (problem == null && reason == null) {
                problem = "no reason";
            }
            return new Finding(lines, reason, "no manager approval".equals(problem)
                    || "manager approval not verified".equals(problem) ? null : approver, problem);
        }
        if (!named) {
            throw ApiException.forbidden("Selling below cost requires manager approval and PIN: " + names(lines));
        }
        if (reason == null) {
            throw ApiException.badRequest("A reason for selling below cost is required: " + names(lines));
        }
        pricing.verifySaleApproval(input, APPROVAL);
        return new Finding(lines, reason, approver, null);
    }

    /** The record of a below-cost sale, in the transaction of its invoice: the sale and its record stand or fall together. */
    public void record(Finding f, String invoiceId, String invoiceNumber, String orderId, String cashSessionId) {
        if (f.lines().isEmpty()) {
            return;
        }
        BigDecimal net = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Line l : f.lines()) {
            net = net.add(l.net());
            cost = cost.add(l.cost());
            lines.add(l.toMap());
        }
        Map<String, Object> row = Obj.of("kind", KIND, "invoiceNumber", invoiceNumber, "orderId", orderId,
                "cashSessionId", cashSessionId, "reason", f.reason(), "approved", f.problem() == null,
                "approvedById", f.approvedById());
        if (f.problem() != null) {
            row.put("problem", f.problem());
        }
        row.putAll(Obj.of("net", JsNumbers.dec(net), "cost", JsNumbers.dec(cost), "loss",
                JsNumbers.dec(cost.subtract(net)), "lines", lines));
        audit.recordWithCommand(AuditInput.of("Invoice", invoiceId, f.problem() == null ? "approve" : "update", null, row));
    }

    private static String reason(Map<String, Object> input) {
        String r = PosSql.str(input, "belowCostReason");
        PosSaleApprovals.Kept kept = PosSaleApprovals.kept(input);
        if ((r == null || r.isBlank()) && kept != null && kept.covers(APPROVAL)) {
            r = kept.reason(); // given with the approval that is kept with the order (ADR-S113)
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

    /** The stock location of the till's shift (its own, else its register's), or null. */
    private String sessionLocation(String cashSessionId) {
        Map<String, Object> s = cashSessionId == null ? null : SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\","
                + " cr.\"locationId\" FROM \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\""
                + " WHERE cs.id = ? AND cs.\"organizationId\" = ?").params(cashSessionId, org()));
        return s == null ? null : (String) (s.get("registerLocationId") != null ? s.get("registerLocationId")
                : s.get("locationId"));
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
