package com.inventoryerp.kernel.settings;

import com.inventoryerp.shared.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * A company may change its time zone (ADR-S105), but not when that moves a posted journal entry into or out of a closed
 * period: the zone decides the accounting day (ADR-S070), so figures that were closed and reported would change. An
 * entry moves only when it was posted in the hours between the two midnights. Nor may it move the position an opening
 * entry describes to another day (ADR-S108): that position is 00:00 on the cut-off date.
 */
public final class TimeZoneLock {

    private TimeZoneLock() {}

    /** Refuse {@code newZone} when a posted entry would change sides of a closed period or of the books lock date. */
    public static void assertChangeable(JdbcClient jdbc, String organizationId, String newZone) {
        long moved = jdbc.sql("""
                SELECT count(*)
                  FROM "Organization" o
                  JOIN "JournalEntry" e ON e."organizationId" = o.id AND e.status::text <> 'draft'
                 CROSS JOIN LATERAL (SELECT journal_wall_clock(e."postingDate", o.timezone) AS before,
                                            journal_wall_clock(e."postingDate", :zone) AS after) w
                 WHERE o.id = :org AND o.timezone IS DISTINCT FROM :zone AND w.before <> w.after
                   AND ((w.before <= o."booksLockDate") IS DISTINCT FROM (w.after <= o."booksLockDate")
                        OR EXISTS (SELECT 1 FROM "FiscalPeriod" p
                                    WHERE p."organizationId" = o.id AND p.status::text IN ('closed', 'locked')
                                      AND (w.before BETWEEN p."startDate" AND p."endDate")
                                          <> (w.after BETWEEN p."startDate" AND p."endDate")))
                """).param("org", organizationId).param("zone", newZone).query(Long.class).single();
        if (moved > 0) {
            throw ApiException.conflict("The time zone cannot change to " + newZone + ": " + moved
                    + (moved == 1 ? " posted journal entry" : " posted journal entries")
                    + " would move into or out of a closed period. Reopen the period first.");
        }
        long openings = jdbc.sql("""
                SELECT count(*)
                  FROM "Organization" o
                  JOIN "JournalEntry" e ON e."organizationId" = o.id AND e."balanceDate" IS NOT NULL
                       AND e.status::text = 'posted' AND e."reversalOfId" IS NULL
                 WHERE o.id = :org AND o.timezone IS DISTINCT FROM :zone
                   AND journal_wall_clock(e."balanceDate", o.timezone)::date
                       IS DISTINCT FROM journal_wall_clock(e."balanceDate", :zone)::date
                """).param("org", organizationId).param("zone", newZone).query(Long.class).single();
        if (openings > 0) {
            throw ApiException.conflict("The time zone cannot change to " + newZone + ": the opening balances describe"
                    + " the position at the start of the cut-off date, which would move to another day. Reverse them"
                    + " first.");
        }
    }
}
