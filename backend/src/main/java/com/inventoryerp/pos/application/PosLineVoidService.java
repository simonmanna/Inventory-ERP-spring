package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OccurredAt;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * R-series (docs/spec/pos-retail.md, audit P0-5): lines a cashier removed from a cart before they were billed.
 *
 * <p>The retail till scans into a local cart; a line removed before the cart was saved on a server order never reached
 * the server, so a scan-then-void left no trace. Each removal is recorded here: on the cart's open order it becomes a
 * cancelled {@code OrderItem} (reason, who, approver), which loss prevention already projects as a void
 * ({@code pos.order.item_voided}); without an order (an offline cart) it is an audit row on the cash session.
 */
@Service
public class PosLineVoidService {

    /** One removed line. */
    public record Line(String productId, String variantId, String menuItemId, String description, BigDecimal quantity,
            BigDecimal unitPrice) {}

    /** The request (also the {@code pos.line_void} sync op payload). */
    public record Input(String orderId, String cashSessionId, String reason, List<Line> lines, String approvedById,
            String occurredAt) {}

    private final PosDb db;
    private final AuditService audit;
    private final EventBus events;
    private final TransactionTemplate tx;

    public PosLineVoidService(PosDb db, AuditService audit, EventBus events, PlatformTransactionManager txm) {
        this.db = db;
        this.audit = audit;
        this.events = events;
        this.tx = new TransactionTemplate(txm);
    }

    /** Records the removals; answers {@code {recorded: n}}. */
    public Map<String, Object> record(Input in) {
        if (in.reason() == null || in.reason().isBlank()) {
            throw ApiException.badRequest("A void reason is required");
        }
        if (in.lines() == null || in.lines().isEmpty()) {
            throw ApiException.badRequest("Nothing to record");
        }
        for (Line l : in.lines()) {
            if (l.description() == null || l.description().isBlank() || l.quantity() == null
                    || l.quantity().signum() <= 0) {
                throw ApiException.badRequest("Each voided line needs a description and a positive quantity");
            }
        }
        String orgId = PosSql.org();
        String userId = TenantContext.userId();
        String reason = in.reason().trim();
        Instant resolved = OccurredAt.resolveRecorded(in.occurredAt(), "pos.line_void");
        Instant at = resolved != null ? resolved : Instant.now();
        return tx.execute(st -> {
            Map<String, Object> order = in.orderId() == null ? null : SqlRows.one(db.jdbc().sql("SELECT id, status::text"
                    + " AS status, \"cashSessionId\" FROM \"Order\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                    .params(in.orderId(), orgId));
            if (in.orderId() != null && order == null) {
                throw ApiException.notFound("Order not found");
            }
            int n = 0;
            if (order != null) {
                int next = db.jdbc().sql("SELECT coalesce(max(\"lineNumber\"), 0) FROM \"OrderItem\" WHERE \"orderId\" = ?")
                        .param(in.orderId()).query(Integer.class).single();
                for (Line l : in.lines()) {
                    Map<String, Object> row = db.insert(OrderItem.class, Obj.of("organizationId", orgId,
                            "orderId", in.orderId(), "productId", l.productId(), "menuItemId", l.menuItemId(),
                            "variantId", l.variantId(), "description", l.description().trim(), "quantity", l.quantity(),
                            "unitPrice", l.unitPrice() == null ? BigDecimal.ZERO : l.unitPrice(),
                            "discountPercent", BigDecimal.ZERO, "discountType", "percentage",
                            "discountAmount", BigDecimal.ZERO, "taxInclusive", false, "kitchenStatus", "pending",
                            "cancelled", true, "cancelledAt", at, "cancelReason", reason, "voidedBy", userId,
                            "voidApprovedBy", in.approvedById(), "voidedQty", l.quantity(), "lineNumber", ++next,
                            "kitchenPrintCount", 0, "kotPrintedQty", BigDecimal.ZERO, "billPrintedQty", BigDecimal.ZERO,
                            "cancelPrintCount", 0));
                    events.publishOnCommit(DomainEvents.POS_ORDER_ITEM_VOIDED, Obj.of("organizationId", orgId,
                            "orderId", in.orderId(), "orderItemId", row.get("id"), "description", l.description().trim(),
                            "quantity", PosSql.js(l.quantity()), "whole", true, "reason", reason,
                            "approvedById", in.approvedById()));
                    n++;
                }
            } else {
                for (Line l : in.lines()) {
                    audit.recordInTx(AuditInput.of("CashSession", in.cashSessionId() == null ? userId : in.cashSessionId(),
                            "update", null, Obj.of("kind", "pos_line_void", "reason", reason, "productId", l.productId(),
                                    "variantId", l.variantId(), "menuItemId", l.menuItemId(), "description",
                                    l.description().trim(), "quantity", PosSql.js(l.quantity()), "unitPrice",
                                    PosSql.js(l.unitPrice()), "approvedById", in.approvedById(), "occurredAt",
                                    at.toString())));
                    n++;
                }
            }
            return Obj.of("recorded", n);
        });
    }
}
