package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.accounting.application.TillCurrencyTakings;
import com.inventoryerp.inventory.application.CostVisibility;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.pos.application.PosReportsService.Filters;
import com.inventoryerp.pos.application.PosReportsService.Range;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * R-series (docs/spec/pos-retail.md, Spring-only): what a manager answers for at the tills — the sales below cost and
 * the price lists they approved, and the shift handovers they witnessed. These are read from the append-only audit
 * trail, so a row says what was recorded when it happened, whatever changed since. Also the money the tills take in
 * other currencies.
 */
@Service
public class PosControlReportsService {

    private final JdbcClient jdbc;
    private final TillCurrencyTakings takings;

    public PosControlReportsService(JdbcClient jdbc, TillCurrencyTakings takings) {
        this.jdbc = jdbc;
        this.takings = takings;
    }

    /**
     * ADR-S106 section 17: the money the tills took in other currencies on these days, per day, till and currency, and
     * whether it is what the ledger has ({@link TillCurrencyTakings}).
     */
    public Map<String, Object> currencyTakings(String fromDate, String toDate, String registerId) {
        Range r = PosReportsService.parseRange(fromDate, toDate);
        return takings.report(BusinessZone.day(r.start()), BusinessZone.day(r.end()), registerId);
    }

    /**
     * The lines sold below cost, one row each, newest sale first: the sale, the till and its cashier, what the line
     * brought in without tax, the reason and who approved it ({@code approved} false = a sale an offline till had made
     * without a valid approval; {@code problem} says what was missing). Cost and loss only for who may see costs.
     * ADR-S113: with them the lines that only earned less than the smallest margin ({@code belowMargin}): no loss, and
     * the margin for who may see costs.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> belowCostSales(String fromDate, String toDate, String cashierId, String search) {
        Range r = PosReportsService.parseRange(fromDate, toDate);
        List<Object> params = new ArrayList<>(List.of(PosBelowCost.KIND, PosBelowCost.MARGIN_KIND));
        String where = PosReportsService.saleWhere(org(), r, Filters.of(null, null, null, search), params);
        if (cashierId != null) {
            where += " AND a.\"actorId\" = ?";
            params.add(cashierId);
        }
        List<Map<String, Object>> sales = SqlRows.list(jdbc.sql("SELECT i.id, i.\"invoiceNumber\", i.status::text AS status,"
                + " COALESCE(i.\"issueDate\", i.\"createdAt\") AS \"saleDate\", i.\"cashSessionId\", a.\"actorId\","
                + " a.\"newValues\" AS record, " + REGISTER + " FROM \"Invoice\" i JOIN \"AuditLog\" a ON"
                + " a.\"organizationId\" = i.\"organizationId\" AND a.entity = 'Invoice' AND a.\"entityId\" = i.id"
                + " AND a.\"newValues\"->>'kind' IN (?, ?) LEFT JOIN \"CashSession\" s ON s.id = i.\"cashSessionId\""
                + " LEFT JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE " + where
                + " ORDER BY COALESCE(i.\"issueDate\", i.\"createdAt\") DESC, a.\"createdAt\" DESC, a.id").params(params));
        Set<String> people = new LinkedHashSet<>();
        for (Map<String, Object> s : sales) {
            people.add((String) s.get("actorId"));
            people.add(PosSql.str(json(s.get("record")), "approvedById"));
        }
        Map<String, String> names = names(people);
        boolean costs = CostVisibility.seesCost();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : sales) {
            Map<String, Object> rec = json(s.get("record"));
            for (Object o : PosSql.list(rec.get("lines"))) {
                Map<String, Object> l = PosSql.map(o);
                Object margin = l.get("minMarginPercent");
                out.add(Obj.of("invoiceId", s.get("id"), "invoiceNumber", s.get("invoiceNumber"),
                        "saleDate", iso(s.get("saleDate")), "status", s.get("status"),
                        "registerName", s.get("registerName"), "cashierName", names.get((String) s.get("actorId")),
                        "productId", l.get("productId"), "description", l.get("description"),
                        "quantity", PosSql.js(l.get("quantity")), "net", fx(l.get("net")),
                        "cost", costs ? fx(l.get("cost")) : null, "loss", costs ? fx(l.get("loss")) : null,
                        "belowMargin", margin != null, "minMarginPercent", costs ? PosSql.js(margin) : null,
                        "reason", rec.get("reason"), "approved", Boolean.TRUE.equals(rec.get("approved")),
                        "approvedByName", names.get(PosSql.str(rec, "approvedById")), "problem", rec.get("problem")));
            }
        }
        return out;
    }

    /**
     * ADR-S113: the sales that were priced with a price list, newest first: the till and its cashier, the customer, the
     * list and whether it was {@code chosen} by hand, the amount with tax, what was given back since, and who approved
     * the list ({@code approval}; null = nobody had to). An approval is {@code server_checked}, or
     * {@code till_reported} when only an offline till says so; one that is not {@code approved} names the
     * {@code problem}. {@code lists} adds up the same sales by list, the largest first.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> priceListSales(String fromDate, String toDate, String cashierId, String registerId,
            String search) {
        Range r = PosReportsService.parseRange(fromDate, toDate);
        List<Object> params = new ArrayList<>(List.of(PosSaleApprovals.ON_BILL));
        String where = PosReportsService.saleWhere(org(), r, Filters.of(null, null, null, search), params);
        if (cashierId != null) {
            where += " AND i.\"createdBy\" = ?";
            params.add(cashierId);
        }
        if (registerId != null) {
            where += " AND s.\"cashRegisterId\" = ?";
            params.add(registerId);
        }
        List<Map<String, Object>> sales = SqlRows.list(jdbc.sql("SELECT i.id, i.\"invoiceNumber\","
                + " i.status::text AS status, COALESCE(i.\"issueDate\", i.\"createdAt\") AS \"saleDate\","
                + " i.\"totalAmount\", i.\"amountRefunded\", i.\"pricelistId\", l.name AS \"pricelistName\","
                + " o.\"pricelistId\" IS NOT NULL AS chosen, p.name AS \"customerName\", i.\"createdBy\", a.record, "
                + REGISTER + " FROM \"Invoice\" i"
                + " LEFT JOIN \"Pricelist\" l ON l.id = i.\"pricelistId\" AND l.\"organizationId\" ="
                + " i.\"organizationId\""
                + " LEFT JOIN \"Order\" o ON o.id = i.\"orderId\" AND o.\"organizationId\" = i.\"organizationId\""
                + " LEFT JOIN \"Partner\" p ON p.id = i.\"partnerId\" AND p.\"organizationId\" = i.\"organizationId\""
                // only a list chosen by hand can have needed anybody
                + " LEFT JOIN LATERAL (SELECT x.\"newValues\" AS record FROM \"AuditLog\" x"
                + " WHERE o.\"pricelistId\" IS NOT NULL AND x.\"organizationId\" = i.\"organizationId\""
                + " AND x.entity = 'Invoice' AND x.\"entityId\" = i.id AND x.\"newValues\"->>'kind' = ?"
                + " ORDER BY x.\"createdAt\" DESC LIMIT 1) a ON true"
                + " LEFT JOIN \"CashSession\" s ON s.id = i.\"cashSessionId\""
                + " LEFT JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                + " WHERE i.\"pricelistId\" IS NOT NULL AND " + where
                + " ORDER BY COALESCE(i.\"issueDate\", i.\"createdAt\") DESC, i.id").params(params));
        Set<String> people = new LinkedHashSet<>();
        for (Map<String, Object> s : sales) {
            people.add((String) s.get("createdBy"));
            people.add(PosSql.str(json(s.get("record")), "approvedById"));
        }
        Map<String, String> names = names(people);
        Map<String, ListTotal> lists = new HashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> s : sales) {
            Map<String, Object> rec = json(s.get("record"));
            boolean approved = Boolean.TRUE.equals(rec.get("approved"));
            BigDecimal amount = PosSql.dec(s.get("totalAmount"));
            BigDecimal refunded = PosSql.dec(s.get("amountRefunded"));
            String name = (String) s.get("pricelistName");
            lists.computeIfAbsent((String) s.get("pricelistId"), id -> new ListTotal(id, name))
                    .add(amount, refunded, !rec.isEmpty() && !approved);
            rows.add(Obj.of("invoiceId", s.get("id"), "invoiceNumber", s.get("invoiceNumber"),
                    "saleDate", iso(s.get("saleDate")), "status", s.get("status"),
                    "registerName", s.get("registerName"),
                    "cashierName", names.get((String) s.get("createdBy")), "customerName", s.get("customerName"),
                    "pricelistId", s.get("pricelistId"), "pricelistName", name,
                    "chosen", s.get("chosen"), "amount", PosReportsService.fx(amount),
                    "refunded", PosReportsService.fx(refunded), "net", PosReportsService.fx(amount.subtract(refunded)),
                    "approval", rec.isEmpty() ? null : Obj.of("approved", approved, "approvedByName",
                            names.get(PosSql.str(rec, "approvedById")), "source", rec.get("source"),
                            "problem", rec.get("problem"))));
        }
        return Obj.of("lists", lists.values().stream().sorted(Comparator.comparing(ListTotal::net).reversed()
                .thenComparing(l -> String.valueOf(l.name))).map(ListTotal::toMap).toList(), "rows", rows);
    }

    /** What was sold with one price list, and how many of these sales lack an approval that they needed. */
    private static final class ListTotal {

        private final String id;
        private final String name;
        private int sales;
        private int unapproved;
        private BigDecimal amount = BigDecimal.ZERO;
        private BigDecimal refunded = BigDecimal.ZERO;

        ListTotal(String id, String name) {
            this.id = id;
            this.name = name;
        }

        void add(BigDecimal sold, BigDecimal back, boolean open) {
            sales++;
            unapproved += open ? 1 : 0;
            amount = amount.add(sold);
            refunded = refunded.add(back);
        }

        BigDecimal net() {
            return amount.subtract(refunded);
        }

        Map<String, Object> toMap() {
            return Obj.of("pricelistId", id, "pricelistName", name, "sales", sales, "amount",
                    PosReportsService.fx(amount), "refunded", PosReportsService.fx(refunded), "net",
                    PosReportsService.fx(net()), "unapproved", unapproved);
        }
    }

    /**
     * The shift handovers, newest first: the till, who handed over to whom and who approved it, the cash the system
     * expected, the cash counted and carried into the new shift (per currency too), the difference with its reason,
     * and the open orders that went along.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> shiftHandovers(String fromDate, String toDate, String registerId) {
        // a handover after midnight belongs to the evening it was made on, like the sales of both shifts
        Range r = PosReportsService.tradingRange(PosReportsService.parseRange(fromDate, toDate));
        List<Object> params = new ArrayList<>(List.of(org(), Timestamp.from(r.start()), Timestamp.from(r.end())));
        if (registerId != null) {
            params.add(registerId);
        }
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT a.\"createdAt\" AS \"handedOverAt\", a.\"actorId\","
                + " a.\"newValues\" AS record, gone.\"newValues\" AS closing, s.id AS \"incomingSessionId\","
                + " s.\"openingFloat\" AS \"carriedCash\", s.notes, s.\"cashRegisterId\", o.id AS \"outgoingSessionId\","
                + " o.\"userId\" AS \"outgoingUserId\", o.\"openedAt\" AS \"shiftOpenedAt\", o.\"openingFloat\","
                + " o.\"closingExpected\", o.\"closingCounted\", o.\"closingDifference\", o.\"varianceReason\", " + REGISTER
                + " FROM \"AuditLog\" a JOIN \"CashSession\" s ON s.id = a.\"entityId\" AND s.\"organizationId\" ="
                + " a.\"organizationId\" LEFT JOIN \"CashSession\" o ON o.id = a.\"newValues\"->>'handoverFromSessionId'"
                + " AND o.\"organizationId\" = a.\"organizationId\" LEFT JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\""
                // what was recorded of the outgoing shift at that moment (a shift may be reopened and closed again later)
                + " LEFT JOIN LATERAL (SELECT x.\"newValues\" FROM \"AuditLog\" x WHERE x.\"organizationId\" ="
                + " a.\"organizationId\" AND x.entity = 'CashSession' AND x.\"entityId\" = o.id AND x.\"newValues\"->>'kind' ="
                + " 'handover_out' AND x.\"createdAt\" <= a.\"createdAt\" + interval '5 seconds' ORDER BY x.\"createdAt\" DESC"
                + " LIMIT 1) gone ON true WHERE a.\"organizationId\" = ? AND a.entity = 'CashSession'"
                + " AND a.\"newValues\"->>'kind' = 'handover_in' AND a.\"createdAt\" >= ? AND a.\"createdAt\" <= ?"
                + (registerId == null ? "" : " AND s.\"cashRegisterId\" = ?")
                + " ORDER BY a.\"createdAt\" DESC, a.id").params(params));
        Set<String> people = new LinkedHashSet<>();
        for (Map<String, Object> h : rows) {
            Map<String, Object> rec = json(h.get("record"));
            people.add((String) h.get("actorId"));
            people.add((String) h.get("outgoingUserId"));
            people.add(PosSql.str(rec, "userId"));
            people.add(PosSql.str(rec, "approvedById"));
        }
        Map<String, String> names = names(people);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> h : rows) {
            Map<String, Object> rec = json(h.get("record"));
            Map<String, Object> closing = json(h.get("closing"));
            Map<String, Object> row = Obj.of("handedOverAt", iso(h.get("handedOverAt")), "registerId",
                    h.get("cashRegisterId"), "registerName", h.get("registerName"),
                    "outgoingSessionId", h.get("outgoingSessionId"),
                    "outgoingCashierName", names.get((String) h.get("outgoingUserId")),
                    "incomingSessionId", h.get("incomingSessionId"),
                    "incomingCashierName", names.get(PosSql.str(rec, "userId")),
                    "approvedByName", names.get(PosSql.str(rec, "approvedById")),
                    "recordedByName", names.get((String) h.get("actorId")),
                    "shiftOpenedAt", iso(h.get("shiftOpenedAt")), "openingFloat", fx(h.get("openingFloat")),
                    "expected", fx(first(closing.get("expected"), h.get("closingExpected"))),
                    "counted", fx(first(closing.get("counted"), h.get("closingCounted"))),
                    "difference", fx(first(closing.get("closingDifference"), h.get("closingDifference"))),
                    "varianceReason", first(closing.get("varianceReason"), h.get("varianceReason")),
                    "carriedCash", fx(h.get("carriedCash")),
                    "carriedOpenOrders", PosSql.js(rec.get("carriedOpenOrders")));
            if (!PosSql.list(closing.get("currencies")).isEmpty()) {
                row.put("currencies", closing.get("currencies")); // ADR-S106: the drawers of other currencies
            }
            out.add(row);
        }
        return out;
    }

    private static final String REGISTER = "CASE WHEN r.id IS NULL THEN NULL ELSE r.code || ' - ' || r.name END AS"
            + " \"registerName\"";

    private static Object first(Object a, Object b) {
        return a != null ? a : b;
    }

    private static String fx(Object v) {
        return v == null ? null : PosReportsService.fx(new BigDecimal(v.toString()));
    }

    private static String iso(Object v) {
        return v == null ? null : JsonConfig.toJsIso(v instanceof Timestamp t ? t.toInstant() : (Instant) v);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(Object tree) {
        Object v = PosSql.java(tree);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** Names of the people a record mentions, those who left since included. */
    private Map<String, String> names(Set<String> ids) {
        List<Object> known = new ArrayList<>();
        ids.stream().filter(java.util.Objects::nonNull).forEach(known::add);
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < known.size(); i += 1000) {
            List<Object> p = new ArrayList<>(known.subList(i, Math.min(i + 1000, known.size())));
            int n = p.size();
            p.add(org());
            for (Map<String, Object> u : jdbc.sql("SELECT id, \"firstName\", \"lastName\" FROM \"User\" WHERE id IN ("
                    + PosSql.marks(n) + ") AND \"organizationId\" = ?").params(p).query().listOfRows()) {
                String last = (String) u.get("lastName");
                out.put((String) u.get("id"), (u.get("firstName") + (last == null ? "" : " " + last)).trim());
            }
        }
        return out;
    }
}
