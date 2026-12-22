package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * ADR-S106 rule 9: the movements of a shift's drawer of another currency ({@code CashCurrencyMovement}). The
 * functional drawer keeps {@code CashMovement} with its present meaning, so no existing total can add two currencies.
 * Rows are added in the transaction that posts their journal entry and are never edited (V873 guard).
 */
public final class CashCurrencyMovements {

    private CashCurrencyMovements() {}

    /** Movement types that add to a drawer; every other type takes out (an adjustment is signed). */
    static final List<String> INFLOWS = List.of("sale", "pay_in", "adjustment");

    /** One movement to record. {@code amount} is in {@code currency}; {@code baseAmount} is what the ledger moved. */
    public record Movement(String cashSessionId, String currency, String accountId, String movementType,
            BigDecimal amount, BigDecimal baseAmount, String paymentId, String journalEntryId, String reason,
            String counterpartAccountId) {}

    /** Add a movement; returns its id. */
    public static String record(JdbcClient jdbc, Movement m) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"CashCurrencyMovement\" (id, \"organizationId\", \"cashSessionId\", \"currencyCode\","
                        + " \"accountId\", \"movementType\", amount, \"baseAmount\", \"paymentId\", \"journalEntryId\","
                        + " reason, \"counterpartAccountId\", \"performedBy\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?)")
                .params(id, TenantContext.organizationId(), m.cashSessionId(), m.currency(), m.accountId(),
                        m.movementType(), m.amount(), m.baseAmount(), m.paymentId(), m.journalEntryId(), m.reason(),
                        m.counterpartAccountId(), TenantContext.userId())
                .update();
        return id;
    }

    /** Net movement of each currency in a shift (inflows less outflows), by currency code. */
    public static Map<String, BigDecimal> netByCurrency(JdbcClient jdbc, String organizationId, String cashSessionId) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        jdbc.sql("SELECT \"currencyCode\", sum(CASE WHEN \"movementType\" IN ('sale', 'pay_in', 'adjustment') THEN"
                        + " amount ELSE -amount END) AS net FROM \"CashCurrencyMovement\" WHERE \"organizationId\" = ? AND"
                        + " \"cashSessionId\" = ? GROUP BY \"currencyCode\" ORDER BY \"currencyCode\"")
                .params(organizationId, cashSessionId)
                .query((rs, n) -> out.put(rs.getString(1), rs.getBigDecimal(2))).list();
        return out;
    }
}
