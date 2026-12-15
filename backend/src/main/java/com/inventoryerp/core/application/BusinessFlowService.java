package com.inventoryerp.core.application;

import com.inventoryerp.core.application.BranchScopeService.DataScope;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The business flow page (QuickBooks-style home flow, owner request 2026-12-15): how many records wait at each step of
 * buying, selling, payroll and banking. A step is counted only for a caller who may open its list, and documents that
 * carry a branch are limited to the caller's branch scope, as their lists are. Read-only.
 */
@Service
public class BusinessFlowService {

    /** One counted step: the key on the wire, the list permission, the FROM … WHERE clause and its branch column. */
    private record Step(String key, String permission, String sql, String branchColumn) {}

    /** Open = still waiting for somebody in the flow (approval, receipt, posting, payment, delivery …). */
    private static final List<Step> STEPS = List.of(
            new Step("purchaseOrders", Permissions.PROCUREMENT__PURCHASE_ORDER__READ, "FROM \"PurchaseOrder\" t WHERE"
                    + " t.status::text IN ('submitted', 'approved', 'sent', 'acknowledged', 'partially_received')"
                    + " AND t.\"deletedAt\" IS NULL", "t.\"branchId\""),
            new Step("goodsReceipts", Permissions.PROCUREMENT__GOODS_RECEIPT__READ, "FROM \"GoodsReceiptNote\" t WHERE"
                    + " t.status::text = 'draft' AND t.\"deletedAt\" IS NULL", "t.\"branchId\""),
            new Step("vendorBills", Permissions.EXPENSE__READ, "FROM \"Document\" t WHERE t.\"documentType\"::text ="
                    + " 'vendor_bill' AND t.status::text IN ('draft', 'submitted', 'approved')", "t.\"branchId\""),
            new Step("billsToPay", Permissions.PAYMENT__READ, "FROM \"Document\" t WHERE t.\"documentType\"::text ="
                    + " 'vendor_bill' AND t.status::text = 'posted' AND t.\"amountResidual\" > 0", "t.\"branchId\""),
            new Step("quotations", Permissions.SALES__QUOTATION_READ, "FROM \"SalesQuotation\" t WHERE t.status IN"
                    + " ('draft', 'pending_approval', 'approved', 'sent', 'accepted') AND t.\"deletedAt\" IS NULL",
                    "t.\"branchId\""),
            new Step("salesOrders", Permissions.SALES__ORDER_READ, "FROM \"SalesOrder\" t WHERE t.\"saleType\" = 'order'"
                    + " AND t.status = 'confirmed' AND t.\"deletedAt\" IS NULL", "t.\"branchId\""),
            new Step("directSales", Permissions.SALES__ORDER_READ, "FROM \"SalesOrder\" t WHERE t.\"saleType\" = 'direct'"
                    + " AND t.status IN ('draft', 'confirmed') AND t.\"deletedAt\" IS NULL", "t.\"branchId\""),
            new Step("deliveries", Permissions.SALES__DELIVERY_READ, "FROM \"FleetLoad\" t JOIN \"FleetDeliveryOrder\" d"
                    + " ON d.id = t.\"deliveryOrderId\" WHERE d.\"sourceType\" = 'sales_order' AND t.status IN ('planned',"
                    + " 'loading', 'weighed', 'dispatched', 'in_transit')", "d.\"branchId\""),
            new Step("invoices", Permissions.INVOICE__READ, "FROM \"Document\" t WHERE t.\"documentType\"::text ="
                    + " 'sales_invoice' AND t.status::text = 'draft'", "t.\"branchId\""),
            new Step("invoicesToCollect", Permissions.PAYMENT__READ, "FROM \"Document\" t WHERE t.\"documentType\"::text"
                    + " = 'sales_invoice' AND t.status::text = 'posted' AND t.\"amountResidual\" > 0", "t.\"branchId\""),
            new Step("creditNotes", Permissions.SALES__RETURN_READ, "FROM \"Document\" t WHERE t.\"documentType\"::text ="
                    + " 'credit_note' AND t.status::text = 'draft'", "t.\"branchId\""),
            new Step("timesheets", Permissions.HR__TIMESHEET, "FROM \"HrTimesheet\" t WHERE t.status::text = 'SUBMITTED'"
                    + " AND t.\"deletedAt\" IS NULL", null),
            new Step("payrollRuns", Permissions.HR__PAYROLL, "FROM \"HrPayrollRun\" t WHERE t.status::text IN ('DRAFT',"
                    + " 'CALCULATED', 'APPROVED') AND t.\"deletedAt\" IS NULL", null),
            new Step("payslipsToPay", Permissions.HR__PAYSLIP, "FROM \"HrPayslip\" t WHERE t.status::text = 'ISSUED'"
                    + " AND t.\"deletedAt\" IS NULL", null),
            new Step("expenseClaims", Permissions.EXPENSE__READ, "FROM \"ExpenseClaim\" t WHERE t.status = 'submitted'",
                    null),
            new Step("stockCounts", Permissions.INVENTORY_COUNT__READ, "FROM \"InventoryCountSession\" t WHERE"
                    + " t.status::text = 'draft' AND t.\"deletedAt\" IS NULL", null),
            new Step("bankLines", Permissions.BANK_ACCOUNT__READ, "FROM \"BankStatementLine\" t WHERE"
                    + " t.status = 'unmatched'", null));

    private final JdbcClient jdbc;
    private final BranchScopeService scopes;

    public BusinessFlowService(JdbcClient jdbc, BranchScopeService scopes) {
        this.jdbc = jdbc;
        this.scopes = scopes;
    }

    /**
     * {@code counts}: open records per step the caller may see (a missing key = no access). {@code receiptsToday}
     * (with {@code payment:read}): customer receipts dated today in the organization's time zone, count and base amount.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> summary() {
        String org = TenantContext.organizationId();
        DataScope scope = scopes.scope();
        Map<String, Object> counts = new LinkedHashMap<>();
        for (Step s : STEPS) {
            if (TenantContext.has(s.permission())) {
                counts.put(s.key(), count("SELECT count(*) " + s.sql(), s.branchColumn(), org, scope));
            }
        }
        Map<String, Object> out = Obj.of("counts", counts);
        if (TenantContext.has(Permissions.PAYMENT__READ)) {
            List<Object> params = new ArrayList<>(List.of(org, today(org).toString()));
            String sql = "SELECT count(*) AS n, COALESCE(SUM(t.amount * COALESCE(NULLIF(t.\"exchangeRate\", 0), 1)), 0)"
                    + " AS amount FROM \"Payment\" t WHERE t.\"organizationId\" = ? AND t.direction::text = 'inbound'"
                    + " AND t.status::text = 'posted' AND t.\"paymentDate\"::date = ?::date" + branch("t.\"branchId\"",
                            scope, params);
            Map<String, Object> r = jdbc.sql(sql).params(params).query().singleRow();
            out.put("receiptsToday", Obj.of("count", ((Number) r.get("n")).longValue(), "amount",
                    JsNumbers.dec((BigDecimal) r.get("amount"))));
        }
        return out;
    }

    private long count(String sql, String branchColumn, String org, DataScope scope) {
        List<Object> params = new ArrayList<>(List.of(org));
        String full = sql + " AND t.\"organizationId\" = ?" + (branchColumn == null ? "" : branch(branchColumn, scope,
                params));
        return jdbc.sql(full).params(params).query(Long.class).single();
    }

    /** The branch condition of a branch-limited caller (none for everyone else); an empty scope matches nothing. */
    private static String branch(String column, DataScope scope, List<Object> params) {
        if (!scope.restricted()) {
            return "";
        }
        params.add(scope.branchArray());
        return " AND " + column + " = ANY(?::text[])";
    }

    /** Today in the organization's zone (stored dates are the UTC wall time of their calendar day). */
    private LocalDate today(String org) {
        String tz = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(org).query(String.class)
                .optional().orElse(null);
        ZoneId zone;
        try {
            zone = tz == null || tz.isBlank() ? ZoneOffset.UTC : ZoneId.of(tz.trim());
        } catch (DateTimeException e) {
            zone = ZoneOffset.UTC;
        }
        return LocalDate.now(zone);
    }
}
