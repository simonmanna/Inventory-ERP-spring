package com.inventoryerp.sync.application;

import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.pos.application.PosSql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The cash of one shift as a branch node knows it, from the operations of its tills alone (ADR-S083 C3, completed in
 * ADR-S119): sales and tabs paid in cash, refunds, drawer movements, and the expenses paid in cash. The drawer of the
 * company's currency is {@code expectedCash}; drawers of other currencies stand by themselves and are never converted.
 */
final class SyncBranchShiftReport {

    private final JdbcClient jdbc;
    private final SyncBranchMirror mirror;
    private final String org;
    private final String home;

    private BigDecimal opening = BigDecimal.ZERO;
    private BigDecimal sales = BigDecimal.ZERO;
    private BigDecimal tabs = BigDecimal.ZERO;
    private BigDecimal refunds = BigDecimal.ZERO;
    private BigDecimal in = BigDecimal.ZERO;
    private BigDecimal out = BigDecimal.ZERO;
    private BigDecimal drawerExpenses = BigDecimal.ZERO;
    private int refundsEstimated;
    private int refundsUnknown;
    private final Map<String, BigDecimal> others = new TreeMap<>();
    /** Cash of a sale given back so far, by the sale's op id. */
    private final Map<String, BigDecimal> givenBack = new HashMap<>();

    SyncBranchShiftReport(JdbcClient jdbc, SyncBranchMirror mirror, String org) {
        this.jdbc = jdbc;
        this.mirror = mirror;
        this.org = org;
        this.home = mirror.meta("currency") instanceof Map<?, ?> c && c.get("code") instanceof String s ? s : null;
    }

    /** Inside the caller's tenant transaction. */
    Map<String, Object> of(String cashSessionId) {
        long pending = 0;
        long rejected = 0;
        int count = 0;
        String closedCounted = null;
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT \"opType\", payload::text AS payload, \"relayState\","
                + " \"hqResult\"::text AS result FROM \"SyncRelayOutbox\" WHERE \"organizationId\" = ? AND \"cashSessionId\""
                + " = ? AND \"holdCode\" IS NULL ORDER BY \"relaySeq\"").params(org, cashSessionId))) {
            count++;
            String state = (String) r.get("relayState");
            if ("hq_rejected".equals(state)) {
                rejected++;
                continue;
            }
            if (!"hq_posted".equals(state)) {
                pending++;
            }
            Map<String, Object> p = mirror.parse((String) r.get("payload"));
            switch ((String) r.get("opType")) {
                case "cash_session.open" -> {
                    opening = dec(p.get("openingFloat"));
                    for (Map<?, ?> f : maps(p.get("openingCurrencies"))) {
                        other(f.get("currency"), dec(f.get("amount")));
                    }
                }
                case "sale.checkout" -> sales = sales.add(takings(p));
                case "tab.settle" -> tabs = tabs.add(takings(p));
                case "sale.refund", "sale.void" -> refund(p, (String) r.get("result"));
                case "cash_session.movement" -> movement(p);
                case "cash_session.close" -> closedCounted = p.get("closingCounted") == null ? null
                        : String.valueOf(p.get("closingCounted"));
                default -> { }
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("cashSessionId", cashSessionId);
        report.put("operations", count);
        report.put("openingFloat", opening.toPlainString());
        report.put("cashSales", sales.toPlainString());
        report.put("cashTabs", tabs.toPlainString());
        report.put("cashRefunds", refunds.toPlainString());
        report.put("payIns", in.toPlainString());
        report.put("payOuts", out.toPlainString());
        report.put("drawerExpenses", drawerExpenses.toPlainString());
        report.put("otherCashExpenses", otherExpenses(cashSessionId).toPlainString());
        report.put("expectedCash", opening.add(sales).add(tabs).subtract(refunds).add(in).subtract(out).toPlainString());
        List<Map<String, Object>> drawers = new ArrayList<>();
        others.forEach((currency, amount) -> {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("currency", currency);
            d.put("expectedCash", amount.toPlainString());
            drawers.add(d);
        });
        report.put("otherCurrencies", drawers);
        report.put("refundsEstimated", refundsEstimated);
        report.put("refundsWithoutAmount", refundsUnknown);
        report.put("closingCounted", closedCounted);
        report.put("pendingHqPosting", pending);
        report.put("rejected", rejected);
        report.put("note", (pending == 0 ? "All operations posted at HQ"
                : "Includes " + pending + " operation(s) pending HQ posting")
                + (refundsEstimated == 0 ? "" : "; " + refundsEstimated + " refund(s) estimated until HQ posts them")
                + (refundsUnknown == 0 ? "" : "; " + refundsUnknown + " refund(s) of sales this server does not know are"
                        + " missing until HQ posts them"));
        return report;
    }

    private boolean foreign(Object currency) {
        return currency instanceof String s && !s.isBlank() && home != null && !s.equalsIgnoreCase(home);
    }

    private void other(Object currency, BigDecimal amount) {
        others.merge(String.valueOf(currency).toUpperCase(java.util.Locale.ROOT), amount, BigDecimal::add);
    }

    /** The cash a sale or a tab left in the company's drawer; what it left in the others is added to them. */
    private BigDecimal takings(Map<String, Object> p) {
        BigDecimal own = BigDecimal.ZERO;
        List<Map<?, ?>> change = maps(p.get("change"));
        for (Map<?, ?> t : maps(p.get("tenders"))) {
            if (!"cash".equals(t.get("method"))) {
                continue;
            }
            if (foreign(t.get("tenderCurrency"))) {
                other(t.get("tenderCurrency"), dec(t.get("tenderAmount")));
            } else {
                // `amount` is what counts for the bill; the notes handed over are more when change is stated apart
                own = own.add(dec(change.isEmpty() || t.get("tenderAmount") == null ? t.get("amount")
                        : t.get("tenderAmount")));
            }
        }
        for (Map<?, ?> c : change) {
            if (foreign(c.get("currency"))) {
                other(c.get("currency"), dec(c.get("amount")).negate());
            } else {
                own = own.subtract(dec(c.get("amount")));
            }
        }
        return own;
    }

    private void movement(Map<String, Object> p) {
        String type = String.valueOf(p.get("movementType"));
        BigDecimal amount = dec(p.get("amount"));
        if (foreign(p.get("currency"))) {
            other(p.get("currency"), "pay_out".equals(type) ? amount.negate() : amount);
            return;
        }
        switch (type) {
            case "pay_out" -> {
                out = out.add(amount);
                if (isExpense(p.get("counterpartAccountId"))) {
                    drawerExpenses = drawerExpenses.add(amount);
                }
            }
            case "pay_in", "adjustment" -> in = in.add(amount);
            default -> { }
        }
    }

    private boolean isExpense(Object accountId) {
        return accountId instanceof String id && jdbc.sql("SELECT count(*) FROM \"SyncBranchMirror\" WHERE"
                + " \"organizationId\" = ? AND scope = 'ledgerAccounts' AND \"rowId\" = ? AND \"row\"->>'classification' ="
                + " 'expense'").params(org, id).query(Long.class).single() > 0;
    }

    /**
     * A refund names lines, not money. HQ says what went out of the drawer once it has posted it; until then it is the
     * share of the bill that came back, on the part of the bill that was paid in cash (as HQ shares a refund out).
     */
    private void refund(Map<String, Object> p, String hqResult) {
        String invoice = String.valueOf(p.get("invoiceId"));
        Map<String, Object> sale = SqlRows.one(jdbc.sql("SELECT \"opId\", payload::text AS payload FROM \"SyncRelayOutbox\""
                + " WHERE \"organizationId\" = ? AND \"opType\" IN ('sale.checkout', 'tab.settle') AND (\"opId\" = ? OR"
                + " payload->>'clientId' = ? OR \"hqResult\"->'mapping'->>'invoiceId' = ?) LIMIT 1")
                .params(org, invoice, invoice, invoice));
        String saleId = sale == null ? invoice : (String) sale.get("opId");
        Object posted = hqResult == null ? null : mirror.parse(hqResult).get("cashRefund");
        BigDecimal cash;
        if (posted != null) {
            cash = dec(posted);
        } else if (sale == null) {
            refundsUnknown++;
            return;
        } else {
            cash = estimate(p, mirror.parse((String) sale.get("payload")), givenBack.getOrDefault(saleId, BigDecimal.ZERO));
            refundsEstimated++;
        }
        givenBack.merge(saleId, cash, BigDecimal::add);
        refunds = refunds.add(cash);
    }

    private static BigDecimal estimate(Map<String, Object> refund, Map<String, Object> sale, BigDecimal before) {
        BigDecimal paid = BigDecimal.ZERO;
        BigDecimal inCash = BigDecimal.ZERO;
        for (Map<?, ?> t : maps(sale.get("tenders"))) {
            BigDecimal amount = dec(t.get("amount"));
            paid = paid.add(amount);
            inCash = "cash".equals(t.get("method")) ? inCash.add(amount) : inCash;
        }
        BigDecimal left = inCash.subtract(before).max(BigDecimal.ZERO);
        List<Map<?, ?>> back = maps(refund.get("lines"));
        if (back.isEmpty() || paid.signum() == 0) {
            return left;
        }
        List<Map<?, ?>> lines = maps(sale.get("lines"));
        BigDecimal all = BigDecimal.ZERO;
        for (Map<?, ?> l : lines) {
            all = all.add(worth(l, dec(l.get("quantity"))));
        }
        BigDecimal returned = BigDecimal.ZERO;
        for (Map<?, ?> b : back) {
            int n = b.get("lineNumber") == null ? 0 : dec(b.get("lineNumber")).intValue();
            if (n >= 1 && n <= lines.size()) {
                returned = returned.add(worth(lines.get(n - 1), dec(b.get("quantity"))));
            }
        }
        if (all.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return inCash.multiply(returned).divide(all, 2, RoundingMode.HALF_UP).stripTrailingZeros().min(left);
    }

    private static BigDecimal worth(Map<?, ?> line, BigDecimal quantity) {
        BigDecimal percent = BigDecimal.valueOf(100).subtract(dec(line.get("discountPercent")));
        return dec(line.get("unitPrice")).multiply(quantity).multiply(percent).movePointLeft(2);
    }

    /**
     * Expenses the shift's devices paid in cash from another account (a safe) while it was open. They never touch the
     * drawer (the server refuses a drawer as the paying account), so they are named and not part of the expected cash.
     */
    private BigDecimal otherExpenses(String cashSessionId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (String text : jdbc.sql("WITH shift AS (SELECT min(\"relaySeq\") AS first, max(\"relaySeq\") FILTER (WHERE"
                + " \"opType\" = 'cash_session.close' AND \"relayState\" <> 'hq_rejected') AS last, array_agg(DISTINCT"
                + " \"deviceId\") AS devices FROM \"SyncRelayOutbox\" WHERE \"organizationId\" = ? AND \"cashSessionId\" = ?)"
                + " SELECT o.payload::text FROM \"SyncRelayOutbox\" o, shift WHERE o.\"organizationId\" = ? AND o.\"opType\" ="
                + " 'expense.create' AND o.\"deviceId\" = ANY (shift.devices) AND o.\"relaySeq\" > shift.first AND"
                + " (shift.last IS NULL OR o.\"relaySeq\" < shift.last) AND o.\"relayState\" <> 'hq_rejected' AND"
                + " o.\"holdCode\" IS NULL").params(org, cashSessionId, org).query(String.class).list()) {
            Map<String, Object> p = mirror.parse(text);
            if ("CASH".equals(p.get("paymentType")) && (p.get("paymentMethod") == null
                    || "cash".equals(p.get("paymentMethod")))) {
                sum = sum.add(dec(p.get("amount")));
            }
        }
        return sum;
    }

    private static List<Map<?, ?>> maps(Object v) {
        List<Map<?, ?>> out = new ArrayList<>();
        for (Object o : PosSql.list(v)) {
            if (o instanceof Map<?, ?> m) {
                out.add(m);
            }
        }
        return out;
    }

    private static BigDecimal dec(Object v) {
        return v == null ? BigDecimal.ZERO : v instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(v));
    }
}
