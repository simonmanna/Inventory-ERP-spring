package com.inventoryerp.pos.application;

import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * House-account (credit) standing of a customer at the till (port of {@code billing/credit-status.ts}). What the
 * customer owes, their limit and the extra room or hold waiver they were granted come from the central credit
 * management ({@link CreditService}, ADR-S022), so the till and the office stop at the same figure.
 *
 * @param creditLimit the limit that applies, a grant included; 0 = none set
 * @param outstanding everything the customer owes or has on order, not only what was sold at the till
 * @param available what is left of the limit, null without a limit
 * @param oldDebts owed from before the company moved to this ERP; not in {@code outstanding} until that move is finished
 */
public record CreditStatus(BigDecimal creditLimit, BigDecimal outstanding, BigDecimal available, boolean creditHold,
        BigDecimal oldDebts) {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    public Map<String, Object> toMap() {
        Map<String, Object> out = Obj.of("creditLimit", JsNumbers.js(creditLimit), "outstanding",
                JsNumbers.js(outstanding), "available", available == null ? null : JsNumbers.js(available), "creditHold",
                creditHold);
        if (oldDebts.signum() > 0) {
            out.put("oldDebts", JsNumbers.js(oldDebts));
        }
        return out;
    }

    /** False: no limit is set for this customer. */
    boolean limited() {
        return creditLimit.signum() > 0;
    }

    /** Nothing is left of the limit. */
    boolean used() {
        return limited() && outstanding.compareTo(creditLimit.subtract(TOLERANCE)) >= 0;
    }

    /** {@code amount} more would go over the limit. */
    boolean exceededBy(BigDecimal amount) {
        return limited() && outstanding.add(amount).compareTo(creditLimit.add(TOLERANCE)) > 0;
    }

    /**
     * The organisation lets a customer without a credit limit buy on account ({@code settings.credit.allowUnlimited}).
     * Off, such a customer cannot; the till says so before the sale is rung up instead of after three approvals.
     */
    static boolean unlimitedAllowed(JdbcClient db, String orgId) {
        return db.sql("SELECT coalesce(settings->'credit'->>'allowUnlimited', 'false') = 'true' FROM \"Organization\""
                + " WHERE id = ?").param(orgId).query(Boolean.class).optional().orElse(false);
    }

    /**
     * Resolve; {@code lock} takes FOR UPDATE on the Partner and CustomerTab rows (D3, settle path only).
     *
     * @param saleOrderId the till order being charged, which the check adds itself; null outside a saved order
     */
    static CreditStatus resolve(JdbcClient db, CreditService credit, String orgId, String partnerId, String branchId,
            String saleOrderId, boolean lock) {
        if (lock) {
            db.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND id = ? FOR UPDATE")
                    .params(orgId, partnerId).query().listOfRows();
            db.sql("SELECT id FROM \"CustomerTab\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? FOR UPDATE")
                    .params(orgId, partnerId).query().listOfRows();
        }
        boolean known = db.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(partnerId, orgId).query(Long.class).single() > 0;
        if (!known) {
            return new CreditStatus(BigDecimal.ZERO, BigDecimal.ZERO, null, false, BigDecimal.ZERO);
        }
        CreditService.Standing s = credit.standing(partnerId, branchId, saleOrderId);
        BigDecimal limit = s.effectiveLimit();
        if (limit.signum() <= 0) {
            Map<String, Object> tab = SqlRows.one(db.sql("SELECT \"creditLimit\" FROM \"CustomerTab\""
                    + " WHERE \"organizationId\" = ? AND \"partnerId\" = ? LIMIT 1").params(orgId, partnerId));
            limit = tab == null ? BigDecimal.ZERO : SqlRows.dec(tab, "creditLimit");
        }
        // More credits than debts: nothing is owed, and the whole limit is free.
        BigDecimal owed = s.exposure().max(BigDecimal.ZERO);
        return new CreditStatus(limit, owed, limit.signum() > 0 ? limit.subtract(owed).max(BigDecimal.ZERO) : null,
                s.blocked(), s.oldDebts());
    }
}
