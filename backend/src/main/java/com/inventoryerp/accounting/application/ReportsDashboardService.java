package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.web.JsonConfig;
import com.inventoryerp.shared.persistence.OpeningDocument;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Home dashboard KPIs and recent activity (port of {@code reports-dashboard.controller.ts}, which queries Prisma
 * inline). Figures are JavaScript numbers on the wire, computed in double arithmetic exactly as Nest does.
 */
@Service
public class ReportsDashboardService {

    private static final String OPEN_SALES_INVOICE = " FROM \"Document\" WHERE \"organizationId\" = :org"
            + " AND \"documentType\"::text = 'sales_invoice' AND status::text = 'posted' AND \"amountResidual\" > 0";

    private static final String DAYS_OVERDUE = "company_today() - company_day(\"dueDate\")";

    private final JdbcClient jdbc;

    public ReportsDashboardService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Number js(double v) {
        return v == Math.rint(v) && !Double.isInfinite(v) && Math.abs(v) < 1e15 ? (Number) (long) v : (Number) v;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> kpi() {
        String org = TenantContext.organizationId();
        LocalDate today = BusinessZone.today();
        Instant startOfMonth = BusinessZone.start(today.withDayOfMonth(1));

        long openInvoices = jdbc.sql("SELECT count(*)" + OPEN_SALES_INVOICE).param("org", org).query(Long.class).single();
        // ADR-S105: an invoice is overdue from the day after its due date; Nest compared the date with the clock
        long overdueInvoices = jdbc.sql("SELECT count(*)" + OPEN_SALES_INVOICE + " AND " + DAYS_OVERDUE + " > 0")
                .param("org", org).query(Long.class).single();
        // Cash position = posted lines on cash-equivalent accounts, as flagged by their category.
        String cash = jdbc.sql("SELECT COALESCE(SUM(\"baseDebit\" - \"baseCredit\"), 0)::text AS total FROM \"JournalLine\" jl"
                + " JOIN \"Account\" a ON a.id = jl.\"accountId\" JOIN \"AccountCategory\" ac ON ac.id = a.\"categoryId\""
                + " JOIN \"JournalEntry\" je ON je.id = jl.\"journalEntryId\" WHERE jl.\"organizationId\" = ?"
                + " AND je.status IN ('posted', 'reversed') AND ac.\"isCashEquivalent\" = true").param(org).query(String.class).single();
        double revenue = Double.parseDouble(sectionSince(org, List.of("revenue", "other_income"), startOfMonth));
        double cogs = Double.parseDouble(sectionSince(org, List.of("cogs"), startOfMonth));
        double exp = Double.parseDouble(sectionSince(org, List.of("operating_expense", "other_expense"), startOfMonth));
        return body("openInvoices", openInvoices, "overdueInvoices", overdueInvoices,
                "cashPosition", js(Double.parseDouble(cash)), "revenueMonth", js(revenue),
                "netIncomeMonth", js(revenue - cogs - exp),
                "arAging", body("current", arBucket(org, " AND (\"dueDate\" IS NULL OR " + DAYS_OVERDUE + " <= 0)"),
                        "b30", arBucket(org, " AND " + DAYS_OVERDUE + " BETWEEN 1 AND 30"),
                        "b60", arBucket(org, " AND " + DAYS_OVERDUE + " BETWEEN 31 AND 60"),
                        "b90", arBucket(org, " AND " + DAYS_OVERDUE + " BETWEEN 61 AND 90"),
                        "over90", arBucket(org, " AND " + DAYS_OVERDUE + " > 90")));
    }

    /** Posted movement on every account in the given report sections, signed by each account's normal balance. */
    private String sectionSince(String org, List<String> sections, Instant since) {
        return jdbc.sql("SELECT COALESCE(SUM(CASE WHEN ac.\"normalBalance\" = 'credit' THEN jl.\"baseCredit\" - jl.\"baseDebit\""
                        + " ELSE jl.\"baseDebit\" - jl.\"baseCredit\" END), 0)::text AS total FROM \"JournalLine\" jl"
                        + " JOIN \"Account\" a ON a.id = jl.\"accountId\" JOIN \"AccountCategory\" ac ON ac.id = a.\"categoryId\""
                        + " JOIN \"JournalEntry\" e ON e.id = jl.\"journalEntryId\" WHERE jl.\"organizationId\" = :org"
                        + " AND e.status IN ('posted', 'reversed') AND e.\"postingDate\" >= :since" + LedgerQueries.CLOSING_FILTER
                        + " AND ac.\"reportSection\"::text IN (:sections)")
                .param("org", org).param("since", FiscalPeriodControl.ts(since)).param("sections", sections)
                .query(String.class).single();
    }

    private Number arBucket(String org, String where) {
        return js(Double.parseDouble(jdbc.sql("SELECT COALESCE(SUM(\"amountResidual\"), 0)::text" + OPEN_SALES_INVOICE
                + where).param("org", org).query(String.class).single()));
    }

    /** Recent invoices, payments and journal entries, newest first. An old balance is only a journal entry here. */
    @Transactional(readOnly = true)
    public Map<String, Object> activity(int limit) {
        String org = TenantContext.organizationId();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT d.id, d.\"documentType\"::text AS type, d.\"documentNumber\","
                + " d.\"totalAmount\", d.\"createdAt\", p.name AS partner FROM \"Document\" d LEFT JOIN \"Partner\" p ON p.id = d.\"partnerId\""
                + " WHERE d.\"organizationId\" = :org AND d.\"documentType\"::text IN ('sales_invoice', 'vendor_bill', 'credit_note')"
                + " AND " + OpeningDocument.not("d") + " ORDER BY d.\"createdAt\" DESC LIMIT :lim").param("org", org)
                .param("lim", limit))) {
            String type = (String) d.get("type");
            items.add(body("id", d.get("id"), "type", type,
                    "description", d.get("documentNumber") + " · " + (d.get("partner") != null ? d.get("partner") : ""),
                    "amount", js(SqlRows.dec(d, "totalAmount").doubleValue()), "at", JsonConfig.toJsIso((Instant) d.get("createdAt")),
                    "href", "sales_invoice".equals(type) ? "/invoices/" + d.get("id")
                            : "credit_note".equals(type) ? "/credit-notes/" + d.get("id") : "/expenses/" + d.get("id")));
        }
        for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT pm.id, pm.\"paymentNumber\", pm.amount, pm.\"createdAt\","
                + " pt.name AS partner FROM \"Payment\" pm LEFT JOIN \"Partner\" pt ON pt.id = pm.\"partnerId\""
                + " WHERE pm.\"organizationId\" = :org AND " + OpeningDocument.paid("pm")
                + " ORDER BY pm.\"createdAt\" DESC LIMIT :lim").param("org", org).param("lim", limit))) {
            items.add(body("id", p.get("id"), "type", "payment",
                    "description", p.get("paymentNumber") + " · " + (p.get("partner") != null ? p.get("partner") : ""),
                    "amount", js(SqlRows.dec(p, "amount").doubleValue()), "at", JsonConfig.toJsIso((Instant) p.get("createdAt")),
                    "href", "/payments/" + p.get("id")));
        }
        for (Map<String, Object> j : SqlRows.list(jdbc.sql("SELECT id, \"entryNumber\", description, \"createdAt\" FROM \"JournalEntry\""
                + " WHERE \"organizationId\" = :org ORDER BY \"createdAt\" DESC LIMIT :lim").param("org", org).param("lim", limit))) {
            String description = (String) j.get("description");
            items.add(body("id", j.get("id"), "type", "journal_entry",
                    "description", j.get("entryNumber") + (description != null && !description.isEmpty() ? " · " + description : ""),
                    "at", JsonConfig.toJsIso((Instant) j.get("createdAt")), "href", "/journal-entries/" + j.get("id")));
        }
        items.sort(Comparator.comparing((Map<String, Object> i) -> (String) i.get("at")).reversed());
        return body("data", items.subList(0, Math.min(limit, items.size())));
    }
}
