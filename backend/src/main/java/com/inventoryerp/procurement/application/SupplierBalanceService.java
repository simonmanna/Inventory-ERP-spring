package com.inventoryerp.procurement.application;

import static com.inventoryerp.procurement.application.ProcurementSql.org;

import com.inventoryerp.accounting.application.ApOpenItemsSql;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What the suppliers list and the supplier page show about money and activity (suppliers readiness SUPP-1, no Nest
 * counterpart). Payables use the one AP measure ({@link ApOpenItemsSql}: open vendor bills at their carrying rate plus
 * open receipt-voucher payables and unpaid credit expenses, less unapplied supplier payments), so a supplier's payable
 * equals its row in the AP aging report, and "overdue" is everything the aging puts outside its {@code current} bucket.
 */
@Service
@Transactional(readOnly = true)
public class SupplierBalanceService {

    /** Statuses of a purchase order still waiting for goods. */
    private static final String OPEN_PO = "('submitted', 'approved', 'sent', 'acknowledged', 'partially_received',"
            + " 'active')";

    /**
     * Per partner: open (gross open items: bills, receipts not billed yet and, accounting Wave D1, unpaid credit
     * expenses), overdue (due before the company's today, as the aging's buckets), dueSoon (due today or within 7
     * days), unapplied (unapplied payments). Five organisation parameters.
     */
    private static final String AP_BY_PARTNER = "WITH items AS (SELECT b.\"partnerId\", b.base AS amt,"
            + " b.due FROM (" + ApOpenItemsSql.OPEN_BILLS + ") b UNION ALL"
            + " SELECT v.\"partnerId\", round(v.\"amountResidual\" * v.rate, 2), v.\"dueDate\" FROM ("
            + ApOpenItemsSql.RECEIPT_VOUCHER_PAYABLES + ") v UNION ALL SELECT x.\"partnerId\", x.base,"
            + " coalesce(x.\"dueDate\", x.\"issueDate\") FROM (" + ApOpenItemsSql.OPEN_EXPENSE_PAYABLES + ") x), open AS"
            + " (SELECT \"partnerId\", sum(amt) AS open,"
            + " coalesce(sum(amt) FILTER (WHERE company_day(due) < company_today()), 0) AS overdue, coalesce(sum(amt)"
            + " FILTER (WHERE company_day(due) BETWEEN company_today() AND company_today() + 7), 0) AS \"dueSoon\""
            + " FROM items GROUP BY 1), un AS (SELECT u.\"partnerId\", sum(u.base) AS unapplied FROM ("
            + ApOpenItemsSql.UNAPPLIED_SUPPLIER_PAYMENTS + ") u GROUP BY 1), ap AS (SELECT coalesce(o.\"partnerId\","
            + " un.\"partnerId\") AS \"partnerId\", coalesce(o.open, 0) - coalesce(un.unapplied, 0) AS payable,"
            + " coalesce(o.overdue, 0) AS overdue, coalesce(o.\"dueSoon\", 0) AS \"dueSoon\", coalesce(un.unapplied, 0)"
            + " AS unapplied FROM open o FULL JOIN un ON un.\"partnerId\" = o.\"partnerId\")";

    private final JdbcClient jdbc;

    public SupplierBalanceService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Payable, overdue, unapplied credit, last bill / purchase dates, open purchase orders and qualification for the
     * suppliers on one list page (at most 200 ids). Unknown or other-org ids are left out.
     */
    public List<Map<String, Object>> balances(String idsCsv) {
        List<String> ids = idsCsv == null ? List.of() : Arrays.stream(idsCsv.split(",")).map(String::trim)
                .filter(x -> !x.isEmpty()).distinct().toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        if (ids.size() > 200) {
            throw ApiException.badRequest("ids must contain at most 200 elements");
        }
        String org = org();
        String csv = String.join(",", ids);
        return SqlRows.list(jdbc.sql(AP_BY_PARTNER + " SELECT p.id AS \"partnerId\", coalesce(ap.payable, 0) AS payable,"
                + " coalesce(ap.overdue, 0) AS overdue, coalesce(ap.\"dueSoon\", 0) AS \"dueSoon\","
                + " coalesce(ap.unapplied, 0) AS unapplied, (SELECT max(d.\"issueDate\") FROM \"Document\" d WHERE"
                + " d.\"organizationId\" = p.\"organizationId\" AND d.\"partnerId\" = p.id AND d.\"documentType\"::text ="
                + " 'vendor_bill' AND d.status::text IN ('posted', 'paid') AND " + OpeningDocument.not("d")
                + ") AS \"lastBillDate\", (SELECT"
                + " max(po.\"orderDate\") FROM \"PurchaseOrder\" po WHERE po.\"organizationId\" = p.\"organizationId\" AND"
                + " po.\"partnerId\" = p.id AND po.status::text <> 'cancelled') AS \"lastOrderDate\", (SELECT count(*)"
                + " FROM \"PurchaseOrder\" po WHERE po.\"organizationId\" = p.\"organizationId\" AND po.\"partnerId\" ="
                + " p.id AND po.status::text IN " + OPEN_PO + ") AS \"openOrders\", s.\"lifecycleStatus\","
                + " s.\"riskClass\", (SELECT count(*) FROM \"SupplierCertificate\" c WHERE c.\"organizationId\" ="
                + " p.\"organizationId\" AND c.\"partnerId\" = p.id AND c.\"deletedAt\" IS NULL AND c.\"validTo\" <"
                + " company_today() + 30) AS \"certificatesExpiring\" FROM \"Partner\" p LEFT JOIN ap ON ap.\"partnerId\" ="
                + " p.id LEFT JOIN \"SupplierProfile\" s ON s.\"partnerId\" = p.id AND s.\"organizationId\" ="
                + " p.\"organizationId\" WHERE p.\"organizationId\" = ? AND p.\"deletedAt\" IS NULL AND p.id ="
                + " ANY(string_to_array(?, ','))").params(org, org, org, org, org, org, csv));
    }

    /** Header figures for the suppliers list: counts by state and qualification, the payable book, open orders. */
    public Map<String, Object> stats() {
        String org = org();
        Map<String, Object> out = new LinkedHashMap<>(SqlRows.one(jdbc.sql("SELECT count(*) AS total, count(*) FILTER"
                + " (WHERE p.status::text = 'active') AS active, count(*) FILTER (WHERE p.status::text <> 'active') AS"
                + " inactive, count(*) FILTER (WHERE p.\"createdAt\" >="
                + " company_day_start(date_trunc('month', company_today())::date)) AS \"newThisMonth\","
                + " count(*) FILTER (WHERE s.\"lifecycleStatus\" = 'approved') AS approved, count(*) FILTER (WHERE"
                + " s.\"lifecycleStatus\" IN ('suspended', 'blacklisted')) AS blocked, count(*) FILTER (WHERE s.id IS NULL"
                + " OR s.\"lifecycleStatus\" IN ('prospect', 'provisional')) AS unqualified FROM \"Partner\" p LEFT JOIN"
                + " \"SupplierProfile\" s ON s.\"partnerId\" = p.id AND s.\"organizationId\" = p.\"organizationId\" WHERE"
                + " p.\"organizationId\" = ? AND p.\"deletedAt\" IS NULL AND p.\"isSupplier\" = true").param(org)));
        out.putAll(SqlRows.one(jdbc.sql(AP_BY_PARTNER + " SELECT coalesce(sum(ap.payable), 0) AS payable,"
                + " coalesce(sum(ap.overdue), 0) AS overdue, coalesce(sum(ap.\"dueSoon\"), 0) AS \"dueSoon\","
                + " coalesce(sum(ap.unapplied), 0) AS unapplied, count(*) FILTER (WHERE ap.payable > 0.005) AS"
                + " \"withBalance\", count(*) FILTER (WHERE ap.overdue > 0.005) AS \"withOverdue\" FROM ap")
                .params(org, org, org, org, org)));
        out.putAll(SqlRows.one(jdbc.sql("SELECT count(*) AS \"openOrders\", coalesce(sum(po.\"totalAmount\" * CASE WHEN"
                + " po.\"exchangeRate\" > 0 THEN po.\"exchangeRate\" ELSE 1 END), 0) AS \"openOrdersValue\" FROM"
                + " \"PurchaseOrder\" po WHERE po.\"organizationId\" = ? AND po.status::text IN " + OPEN_PO).param(org)));
        out.put("certificatesExpiring", jdbc.sql("SELECT count(DISTINCT c.\"partnerId\") FROM \"SupplierCertificate\" c"
                + " WHERE c.\"organizationId\" = ? AND c.\"deletedAt\" IS NULL AND c.\"validTo\" < company_today() + 30")
                .param(org).query(Long.class).single());
        return out;
    }
}
