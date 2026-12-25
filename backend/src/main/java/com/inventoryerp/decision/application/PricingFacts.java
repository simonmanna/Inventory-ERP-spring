package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.PricingModel.Inputs;
import com.inventoryerp.decision.application.PricingModel.PricePoint;
import com.inventoryerp.decision.application.PricingModel.ProductFacts;
import com.inventoryerp.sales.application.SalesReportFacts;
import com.inventoryerp.sales.application.SalesReportFacts.ProductMonth;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * The products' sales a pricing scenario starts from (DC-PRC-2): the sales module's report fact, so the simulator and
 * the sales reports always agree, over a window of complete months ending at the baseline, in the baseline's branch
 * scope. Read-only.
 */
@Component
public class PricingFacts {

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);

    private final SalesReportFacts sales;
    private final DcDb db;

    PricingFacts(SalesReportFacts sales, DcDb db) {
        this.sales = sales;
        this.db = db;
    }

    /** The window: {@code months} complete months ending with the last complete month of the baseline. */
    static LocalDate[] window(BusinessState s, int months) {
        List<String> complete = ScenarioEngine.completeMonths(s);
        YearMonth last = complete.isEmpty() ? YearMonth.from(s.asOf()).minusMonths(1) : YearMonth.parse(complete.getLast());
        YearMonth first = last.minusMonths(months - 1L);
        return new LocalDate[] {first.atDay(1), last.atEndOfMonth()};
    }

    /** Frozen inputs for the given products. */
    public Inputs inputs(BusinessState s, int months, Collection<String> productIds) {
        LocalDate[] w = window(s, months);
        Map<String, List<ProductMonth>> byProduct = new LinkedHashMap<>();
        for (ProductMonth m : sales.productMonths(w[0], w[1], scope(s), null)) {
            if (productIds.contains(m.productId())) {
                byProduct.computeIfAbsent(m.productId(), k -> new ArrayList<>()).add(m);
            }
        }
        List<ProductFacts> out = new ArrayList<>();
        for (Map<String, Object> p : products(productIds)) {
            String id = (String) p.get("id");
            out.add(facts(p, byProduct.getOrDefault(id, List.of())));
        }
        out.sort(java.util.Comparator.comparing(ProductFacts::code).thenComparing(ProductFacts::productId));
        return new Inputs(s.currency(), w[0].toString(), w[1].toString(), months, defaultFeePct(s), out);
    }

    /** DC-PRC-6: products to choose from, best sellers first, or those matching {@code search}. */
    public List<ProductFacts> catalogue(BusinessState s, int months, String search, String categoryId, int limit) {
        LocalDate[] w = window(s, months);
        Map<String, List<ProductMonth>> byProduct = new LinkedHashMap<>();
        for (ProductMonth m : sales.productMonths(w[0], w[1], scope(s), categoryId)) {
            byProduct.computeIfAbsent(m.productId(), k -> new ArrayList<>()).add(m);
        }
        List<Map<String, Object>> rows;
        if (search != null && !search.isBlank()) {
            String like = "%" + search.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            rows = db.rows("SELECT id, code, name, \"categoryId\", \"salesPrice\", \"costPrice\" FROM \"Product\""
                    + " WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL AND (name ILIKE ? OR code ILIKE ?"
                    + " OR sku ILIKE ?) AND (?::text IS NULL OR \"categoryId\" = ?) ORDER BY name, id LIMIT ?",
                    DcDb.org(), like, like, like, categoryId, categoryId, limit);
        } else {
            rows = products(byProduct.keySet());
        }
        List<ProductFacts> out = new ArrayList<>();
        for (Map<String, Object> p : rows) {
            out.add(facts(p, byProduct.getOrDefault((String) p.get("id"), List.of())));
        }
        if (search == null || search.isBlank()) {
            out.sort(java.util.Comparator.comparing(ProductFacts::revenue).reversed()
                    .thenComparing(ProductFacts::code));
            return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
        }
        return out;
    }

    /** History of one product for the elasticity estimate. */
    public List<PricePoint> history(BusinessState s, int months, String productId) {
        LocalDate[] w = window(s, months);
        List<PricePoint> out = new ArrayList<>();
        for (ProductMonth m : sales.productMonths(w[0], w[1], scope(s), null)) {
            if (m.productId().equals(productId)) {
                out.add(point(m));
            }
        }
        return out;
    }

    private static List<String> scope(BusinessState s) {
        return s.branchScope();
    }

    private List<Map<String, Object>> products(Collection<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return db.rows("SELECT id, code, name, \"categoryId\", \"salesPrice\", \"costPrice\" FROM \"Product\""
                + " WHERE \"organizationId\" = ? AND id = ANY(?)", DcDb.org(), ids);
    }

    private static ProductFacts facts(Map<String, Object> p, List<ProductMonth> months) {
        BigDecimal sold = BigDecimal.ZERO;
        BigDecimal rev = BigDecimal.ZERO;
        BigDecimal disc = BigDecimal.ZERO;
        BigDecimal tax = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal retQty = BigDecimal.ZERO;
        BigDecimal ret = BigDecimal.ZERO;
        long lines = 0;
        long actual = 0;
        List<PricePoint> history = new ArrayList<>();
        for (ProductMonth m : months) {
            sold = sold.add(m.soldQty());
            rev = rev.add(m.revenue());
            disc = disc.add(m.discount());
            tax = tax.add(m.tax());
            cost = cost.add(m.cost());
            retQty = retQty.add(m.returnQty());
            ret = ret.add(m.returns());
            lines += m.lines();
            actual += m.actualCostLines();
            history.add(point(m));
        }
        return new ProductFacts((String) p.get("id"), DcDb.str(p.get("code")), DcDb.str(p.get("name")),
                DcDb.str(p.get("categoryId")), q(sold), m(rev), m(disc), m(tax), m(cost), q(retQty), m(ret),
                p.get("salesPrice") == null ? null : DcDb.dec(p.get("salesPrice")).stripTrailingZeros(),
                p.get("costPrice") == null ? null : DcDb.dec(p.get("costPrice")).stripTrailingZeros(),
                lines > 0 && actual == lines, history);
    }

    private static PricePoint point(ProductMonth m) {
        BigDecimal price = m.soldQty().signum() <= 0 ? null : m.revenue().divide(m.soldQty(), MC)
                .setScale(4, RoundingMode.HALF_UP);
        return new PricePoint(m.month(), q(m.soldQty()), price);
    }

    /**
     * DC-PRC-7: costs that move with revenue (payment fees, commissions: {@code variable_revenue} cost accounts) in %
     * of net revenue over the baseline's last twelve complete months; 0 without revenue.
     */
    static BigDecimal defaultFeePct(BusinessState s) {
        List<String> complete = ScenarioEngine.completeMonths(s);
        List<String> base = complete.subList(Math.max(0, complete.size() - 12), complete.size());
        BigDecimal fees = BigDecimal.ZERO;
        for (AccountLine l : s.accounts()) {
            if ("variable_revenue".equals(l.behaviour()) && !l.section().equals("contra_revenue")
                    && CostClasses.COST_SECTIONS.contains(l.section())) {
                for (String mth : base) {
                    fees = fees.add(l.monthly().getOrDefault(mth, BigDecimal.ZERO));
                }
            }
        }
        BigDecimal net = BigDecimal.ZERO;
        for (String mth : base) {
            BusinessState.Pnl p = s.pnl().get(mth);
            if (p != null) {
                net = net.add(p.netRevenue());
            }
        }
        if (net.signum() <= 0 || fees.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2);
        }
        return fees.multiply(BigDecimal.valueOf(100)).divide(net, 2, RoundingMode.HALF_UP).min(new BigDecimal("99"));
    }

    private static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal q(BigDecimal v) {
        return v.setScale(3, RoundingMode.HALF_UP);
    }
}
