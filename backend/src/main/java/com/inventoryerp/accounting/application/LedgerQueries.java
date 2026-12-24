package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Shared ledger aggregations over balance-affecting entries ({@code posted} + {@code reversed}, Nest
 * {@code BALANCE_AFFECTING_STATUSES}) for the financial reports.
 */
@Component
public class LedgerQueries {

    private final JdbcClient jdbc;

    public LedgerQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** JS {@code new Date(value)}: ISO date or date-time; invalid input is an unhandled error (Prisma 500). */
    public static Instant date(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        Instant d = OrgDates.parse(value.trim());
        if (d == null) {
            throw new IllegalArgumentException("Invalid Date: " + value);
        }
        return d;
    }

    /**
     * As {@link #date(String)}, a bare {@code YYYY-MM-DD} being the first instant of that day in the organisation's
     * zone (ADR-S070: the accounting day is the org-local day; identical to {@link #date(String)} for UTC).
     */
    public static Instant date(String value, ZoneId zone) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        Instant d = AccountingDay.parse(value, zone);
        if (d == null) {
            throw new IllegalArgumentException("Invalid Date: " + value);
        }
        return d;
    }

    /**
     * An inclusive range END ({@code to} / {@code asOf}): a bare {@code YYYY-MM-DD} is the LAST instant of that local
     * day, so {@code postingDate <= end} keeps the whole day; a full ISO timestamp is taken as-is. A bare date used to
     * become the first instant of the day, which dropped every posting made on the end date (review 2026-11-15, R-1).
     */
    public static Instant dateEnd(String value, ZoneId zone) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (AccountingDay.isDateOnly(value)) {
            try {
                return AccountingDay.endInclusive(java.time.LocalDate.parse(value.trim()), zone);
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException("Invalid Date: " + value);
            }
        }
        return date(value, zone);
    }

    /**
     * Source types of the period / fiscal-year closing entries (and their reversals on reopen). Excluded from profit
     * and loss and from the pre-closing trial balance (ACC-1, B1); kept in the balance sheet and post-closing views.
     */
    public static final String CLOSING_FILTER =
            " AND coalesce(e.\"sourceType\", '') NOT IN ('period_close', 'fiscal_year_close')"
            + " AND NOT (coalesce(e.\"sourceType\", '') = 'reversal' AND EXISTS (SELECT 1 FROM \"JournalEntry\" ce"
            + " WHERE ce.id = e.\"reversalOfId\" AND ce.\"sourceType\" IN ('period_close', 'fiscal_year_close')))";

    /**
     * The rule of the two dates (ADR-S108), for journal entry {@code e} in a figure over a period. An opening entry has
     * a balance date: it says where a company started and was only posted in this period. So it is never a movement, no
     * receipt, no sale, no VAT of the month. It counts in the opening figure ({@link #OLD_BALANCES}), and opening plus
     * movement is still the ledger by posting date. A balance at a day takes every entry and needs neither.
     */
    public static final String MOVEMENTS = movements("e");

    /** {@link #MOVEMENTS} for a journal entry with another alias. */
    public static String movements(String entry) {
        return " AND " + entry + ".\"balanceDate\" IS NULL";
    }

    /**
     * The other half of {@link #MOVEMENTS}, for entry {@code e} of line {@code l}: the old balances posted in the
     * period, shown apart in its opening figure. They are few and have an index of their own, which starts with the
     * organization.
     */
    public static final String OLD_BALANCES = " AND e.\"balanceDate\" IS NOT NULL"
            + " AND e.\"organizationId\" = l.\"organizationId\"";

    /**
     * accountId → [Σ baseDebit, Σ baseCredit] with optional {@code postingDate >= from} / {@code <= to} /
     * {@code < before}. With {@code from} it is what happened in a period, so without old balances ({@link
     * #MOVEMENTS}).
     */
    public Map<String, BigDecimal[]> balances(String organizationId, Instant from, Instant to, Instant before) {
        return balances(organizationId, from, to, before, false);
    }

    /** As {@link #balances(String, Instant, Instant, Instant)}; {@code excludeClosing} drops the closing entries. */
    public Map<String, BigDecimal[]> balances(String organizationId, Instant from, Instant to, Instant before,
            boolean excludeClosing) {
        return balances(organizationId, from, to, before, (excludeClosing ? CLOSING_FILTER : "")
                + (from == null ? "" : MOVEMENTS));
    }

    /**
     * accountId → [Σ baseDebit, Σ baseCredit] of the old balances posted from {@code from} to {@code to}, both
     * optional: only accounts where they add up to something.
     */
    public Map<String, BigDecimal[]> oldBalances(String organizationId, Instant from, Instant to) {
        Map<String, BigDecimal[]> out = balances(organizationId, from, to, null, OLD_BALANCES);
        out.values().removeIf(v -> v[0].compareTo(v[1]) == 0);
        return out;
    }

    private Map<String, BigDecimal[]> balances(String organizationId, Instant from, Instant to, Instant before,
            String entries) {
        StringBuilder sql = new StringBuilder("SELECT l.\"accountId\", sum(l.\"baseDebit\") AS d, sum(l.\"baseCredit\") AS c"
                + " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = :org"
                + " AND e.status::text IN ('posted', 'reversed')" + entries);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", organizationId);
        if (from != null) {
            sql.append(" AND e.\"postingDate\" >= :from");
            params.put("from", FiscalPeriodControl.ts(from));
        }
        if (to != null) {
            sql.append(" AND e.\"postingDate\" <= :to");
            params.put("to", FiscalPeriodControl.ts(to));
        }
        if (before != null) {
            sql.append(" AND e.\"postingDate\" < :before");
            params.put("before", FiscalPeriodControl.ts(before));
        }
        sql.append(" GROUP BY l.\"accountId\" ORDER BY min(l.\"createdAt\")");
        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString());
        for (Map.Entry<String, Object> p : params.entrySet()) {
            spec = spec.param(p.getKey(), p.getValue());
        }
        Map<String, BigDecimal[]> out = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(spec)) {
            out.put((String) r.get("accountId"), new BigDecimal[] {SqlRows.dec(r, "d"), SqlRows.dec(r, "c")});
        }
        return out;
    }

    /**
     * Count of balance-affecting lines up to {@code upTo} that a snapshot taken at {@code after} cannot contain: dated
     * after it, or posted after it with an earlier date (snapshot staleness).
     */
    public long linesBetween(String organizationId, Instant after, Instant upTo) {
        return jdbc.sql("SELECT count(*) FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\""
                        + " WHERE l.\"organizationId\" = ? AND e.status::text IN ('posted', 'reversed')"
                        + " AND e.\"postingDate\" <= ? AND (e.\"postingDate\" > ?"
                        // a back-dated posting (or a reversal kept on the original's date) made after the snapshot
                        + " OR coalesce(e.\"postedAt\", e.\"createdAt\") > ?)")
                .params(organizationId, FiscalPeriodControl.ts(upTo), FiscalPeriodControl.ts(after),
                        FiscalPeriodControl.ts(after)).query(Long.class).single();
    }
}
