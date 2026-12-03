package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SF-19: one timeline of a sale — every audited change of the order and of the documents it produced (invoices,
 * credit notes, deposits, returns), plus the projections the order received from invoicing and fleet events (and
 * whether they applied or failed), newest first.
 */
@Service
public class SalesTimelineService {

    private static final int LIMIT = 500;

    private final SalesDb db;
    private final SalesOrderService orders;

    public SalesTimelineService(SalesDb db, SalesOrderService orders) {
        this.db = db;
        this.orders = orders;
    }

    /** The order's timeline; 404 when the caller cannot see the order. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> timeline(String orderId) {
        orders.require(orderId); // visibility (own orders, branch access) is the order's
        return db.rows("""
                SELECT t.* FROM (
                  SELECT a."createdAt" AS at, 'audit' AS source, a.entity, a."entityId", a.action::text AS action,
                         a."actorId",
                         COALESCE(NULLIF(trim(concat_ws(' ', u."firstName", u."lastName")), ''), u.email) AS "actorName",
                         a."newValues" AS detail, NULL::text AS status, NULL::text AS error
                    FROM "AuditLog" a LEFT JOIN "User" u ON u.id = a."actorId"
                   WHERE a."organizationId" = ? AND (
                         (a.entity = 'SalesOrder' AND a."entityId" = ?)
                      OR (lower(a.entity) IN ('document', 'invoice') AND a."entityId" IN (SELECT k."documentId"
                            FROM "SalesInvoiceLink" k WHERE k."orderId" = ?))
                      OR (lower(a.entity) = 'payment' AND a."entityId" IN (SELECT pa."paymentId" FROM "PaymentAllocation" pa
                            WHERE COALESCE(pa."documentId", pa."invoiceId") IN (SELECT k."documentId" FROM
                            "SalesInvoiceLink" k WHERE k."orderId" = ?) AND pa."organizationId" = a."organizationId"))
                      OR (a.entity = 'SalesReturn' AND a."entityId" IN (SELECT r.id FROM "SalesReturn" r
                            WHERE r."orderId" = ? AND r."organizationId" = a."organizationId"))
                      OR (a.entity = 'CustomerDeposit' AND a."entityId" IN (SELECT d.id FROM "CustomerDeposit" d
                            WHERE d."salesOrderId" = ? AND d."organizationId" = a."organizationId")))
                  UNION ALL
                  SELECT e."processedAt", 'event', e."sourceType", e."sourceId", e."eventName", NULL, NULL, NULL,
                         e.status, e.error
                    FROM "SalesProcessedEvent" e
                   WHERE e."organizationId" = ? AND e."orderId" = ?
                ) t ORDER BY t.at DESC LIMIT ?""", org(), orderId, orderId, orderId, orderId, orderId, org(), orderId, LIMIT);
    }
}
