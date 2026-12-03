package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A line's output tax by GL account: a plain tax to its account (or {@code tax_payable}); a group tax over its ordered
 * children in proportion to what each charges (compound children on the running total), the rounding remainder on the
 * last. Withholding and reverse-charge taxes post nothing here, as on back-office invoices. Shared by the POS sale, its
 * refunds and the no-receipt return (Wave C: a return reverses tax on the same accounts the sale credited).
 */
final class PosTaxSplit {

    private PosTaxSplit() {
    }

    /** {@code scale}: decimal places of each child's share (the money scale; the last child takes the remainder). */
    static Map<String, BigDecimal> split(JdbcClient jdbc, AccountDeterminationService determination, String org,
            String taxId, BigDecimal tax, int scale) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        if (taxId == null || tax == null || tax.signum() == 0) {
            return out;
        }
        Map<String, Object> t = SqlRows.one(jdbc.sql("SELECT \"accountId\", type::text AS type, \"isGroup\" FROM \"Tax\""
                + " WHERE id = ? AND \"organizationId\" = ?").params(taxId, org));
        if (t == null || "withholding".equals(t.get("type"))) {
            return out;
        }
        if (!Boolean.TRUE.equals(t.get("isGroup"))) {
            out.put(determination.taxAccount((String) t.get("accountId"), "tax_payable"), tax);
            return out;
        }
        List<String> accounts = new ArrayList<>();
        List<BigDecimal> weights = new ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT t.rate, t.\"accountId\", t.\"isCompound\" FROM"
                + " \"TaxGroupMember\" m JOIN \"Tax\" t ON t.id = m.\"childTaxId\" WHERE m.\"groupTaxId\" = ? AND"
                + " m.\"organizationId\" = ? AND t.\"deletedAt\" IS NULL AND t.type::text <> 'withholding' AND NOT"
                + " t.\"reverseCharge\" ORDER BY m.sequence").params(taxId, org))) {
            BigDecimal base = Boolean.TRUE.equals(c.get("isCompound")) ? BigDecimal.ONE.add(running) : BigDecimal.ONE;
            BigDecimal w = base.multiply(SqlRows.dec(c, "rate")).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            running = running.add(w);
            accounts.add(determination.taxAccount((String) c.get("accountId"), "tax_payable"));
            weights.add(w);
        }
        if (running.signum() == 0) {
            out.put(determination.taxAccount((String) t.get("accountId"), "tax_payable"), tax);
            return out;
        }
        BigDecimal left = tax;
        for (int i = 0; i < accounts.size(); i++) {
            BigDecimal part = i == accounts.size() - 1 ? left
                    : tax.multiply(weights.get(i)).divide(running, scale, RoundingMode.HALF_UP);
            left = left.subtract(part);
            if (part.signum() != 0) {
                out.merge(accounts.get(i), part, BigDecimal::add);
            }
        }
        return out;
    }
}
