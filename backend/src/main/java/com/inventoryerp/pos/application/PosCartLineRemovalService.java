package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OccurredAt;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Cart lines removed or reduced at a till before they were sent to the kitchen (AI-0, ADR-S102). An Android till keeps
 * its cart on the device until checkout, so such a removal used to leave no record. Each line is one append-only
 * {@code PosCartLineRemoval} row; loss prevention projects it as a {@code sale.line_removed} ledger event. A removal
 * alone opens no case. Lines already sent to the kitchen are voided through {@code kitchen.void}, as before.
 */
@Service
public class PosCartLineRemovalService {

    /** What happened to a line: taken off, its quantity lowered, or dropped with the whole cart. */
    public static final Set<String> ACTIONS = Set.of("removed", "reduced", "cleared");

    /** One removed or reduced line. */
    public record Line(String productId, String menuItemId, String description, String action,
            BigDecimal previousQuantity, BigDecimal newQuantity, BigDecimal unitPrice) {}

    /**
     * Lines removed in one step at a till. {@code clientOpId} (the device op id) makes a resend record nothing new;
     * {@code sessionId} and {@code cashRegisterId} are optional (see {@link #record}).
     */
    public record RemovalInput(String sessionId, String cashRegisterId, String cartRef, boolean billPrinted,
            List<Line> lines, String occurredAt, String deviceId, String clientOpId) {}

    private final JdbcClient jdbc;
    private final EventBus events;
    private final TransactionTemplate tx;

    public PosCartLineRemovalService(PosDb db, EventBus events, PlatformTransactionManager txm) {
        this.jdbc = db.jdbc();
        this.events = events;
        this.tx = new TransactionTemplate(txm);
    }

    /**
     * Records the lines for the caller. The till is the session's register (a shift closed since is still linked:
     * the op may arrive after the shift ended), else {@code cashRegisterId} with the shift open on it, else the
     * caller's one open shift. A line already recorded for the same device op is skipped.
     */
    public Map<String, Object> record(RemovalInput in) {
        String organizationId = PosSql.org();
        String userId = TenantContext.userId();
        if (in.lines() == null || in.lines().isEmpty()) {
            throw ApiException.badRequest("sale.line_removed requires lines");
        }
        if (in.lines().size() > 200) {
            throw ApiException.badRequest("sale.line_removed takes at most 200 lines");
        }
        for (Line l : in.lines()) {
            validate(l);
        }
        if (in.cartRef() != null && in.cartRef().length() > 100) {
            throw ApiException.badRequest("cartRef must be 100 characters or fewer");
        }
        Instant resolved = OccurredAt.resolveRecorded(in.occurredAt(), "sale.line_removed");
        Instant occurredAt = resolved != null ? resolved : Instant.now();
        return tx.execute(st -> {
            Map<String, Object> session = session(organizationId, userId, in);
            String registerId = session != null ? (String) session.get("cashRegisterId") : in.cashRegisterId();
            Map<String, Object> register = SqlRows.one(jdbc.sql("SELECT id, \"branchId\" FROM \"CashRegister\" WHERE"
                    + " id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(registerId, organizationId));
            if (register == null) {
                throw ApiException.notFound("Cash register not found");
            }
            String branchId = session != null && session.get("branchId") != null ? (String) session.get("branchId")
                    : (String) register.get("branchId");
            String sessionId = session == null ? null : (String) session.get("id");
            List<String> ids = new ArrayList<>();
            int lineNo = 0;
            for (Line l : in.lines()) {
                lineNo++;
                String id = UUID.randomUUID().toString();
                BigDecimal amount = l.unitPrice() == null ? null : l.previousQuantity().subtract(l.newQuantity())
                        .multiply(l.unitPrice()).setScale(6, RoundingMode.HALF_UP);
                int inserted = jdbc.sql("INSERT INTO \"PosCartLineRemoval\" (id, \"organizationId\", \"branchId\","
                        + " \"cashSessionId\", \"cashRegisterId\", \"userId\", \"deviceId\", \"clientOpId\", \"lineNo\","
                        + " \"cartRef\", \"productId\", \"menuItemId\", description, action, \"billPrinted\","
                        + " \"previousQuantity\", \"newQuantity\", \"unitPrice\", amount, \"occurredAt\") VALUES (?, ?,"
                        + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")
                        .params(java.util.Arrays.asList(id, organizationId, branchId, sessionId, registerId, userId,
                                in.deviceId(), in.clientOpId(), lineNo, blank(in.cartRef()), blank(l.productId()),
                                blank(l.menuItemId()), description(l.description()), l.action(), in.billPrinted(),
                                l.previousQuantity(), l.newQuantity(), l.unitPrice(), amount, SqlRows.ts(occurredAt)))
                        .update();
                if (inserted > 0) {
                    ids.add(id);
                }
            }
            if (!ids.isEmpty()) {
                events.publishOnCommit(DomainEvents.POS_CART_LINE_REMOVED, Obj.of("organizationId", organizationId,
                        "removalIds", ids, "cashSessionId", sessionId, "cashRegisterId", registerId, "userId", userId));
            }
            return Obj.of("recorded", ids.size(), "duplicates", in.lines().size() - ids.size(), "ids", ids,
                    "cashSessionId", sessionId, "cashRegisterId", registerId);
        });
    }

    private static void validate(Line l) {
        if (l == null || l.action() == null || !ACTIONS.contains(l.action())) {
            throw ApiException.badRequest("Each line's action must be removed, reduced or cleared");
        }
        if (l.previousQuantity() == null || l.previousQuantity().signum() <= 0) {
            throw ApiException.badRequest("Each line needs a positive previousQuantity");
        }
        BigDecimal next = l.newQuantity() == null ? BigDecimal.ZERO : l.newQuantity();
        if (next.signum() < 0 || next.compareTo(l.previousQuantity()) >= 0) {
            throw ApiException.badRequest("newQuantity must be at least 0 and below previousQuantity");
        }
        if ("reduced".equals(l.action()) != (next.signum() > 0)) {
            throw ApiException.badRequest("A reduced line keeps a quantity above 0; a removed or cleared line keeps 0");
        }
        if (l.unitPrice() != null && l.unitPrice().signum() < 0) {
            throw ApiException.badRequest("unitPrice must not be negative");
        }
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static String description(String v) {
        String d = blank(v);
        return d == null ? null : d.length() > 200 ? d.substring(0, 200) : d;
    }

    /** The shift the removal belongs to; null when the till is named and has no shift open. */
    private Map<String, Object> session(String organizationId, String userId, RemovalInput in) {
        if (in.sessionId() != null) {
            Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT id, \"cashRegisterId\", \"branchId\" FROM"
                    + " \"CashSession\" WHERE id = ? AND \"organizationId\" = ?").params(in.sessionId(),
                            organizationId));
            if (s == null) {
                throw ApiException.notFound("Cash session not found");
            }
            if (in.cashRegisterId() != null && !in.cashRegisterId().equals(s.get("cashRegisterId"))) {
                throw ApiException.badRequest("This cash session is on a different register");
            }
            return s;
        }
        String base = "SELECT id, \"cashRegisterId\", \"branchId\" FROM \"CashSession\" WHERE \"organizationId\" = ?"
                + " AND status = 'open'";
        if (in.cashRegisterId() != null) {
            List<Map<String, Object>> open = SqlRows.list(jdbc.sql(base + " AND \"cashRegisterId\" = ?"
                    + " ORDER BY \"openedAt\" LIMIT 1").params(organizationId, in.cashRegisterId()));
            return open.isEmpty() ? null : open.getFirst();
        }
        List<Map<String, Object>> mine = SqlRows.list(jdbc.sql(base + " AND \"userId\" = ? ORDER BY \"openedAt\""
                + " LIMIT 2").params(organizationId, userId));
        if (mine.isEmpty()) {
            throw ApiException.notFound("No open cash session");
        }
        if (mine.size() > 1) {
            throw ApiException.badRequest("You have shifts open on more than one register; choose the shift");
        }
        return mine.getFirst();
    }
}
