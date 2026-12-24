package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Period control (port of {@code posting/fiscal-period.service.ts}). A posting date is rejected when it is
 * on/before the org's {@code booksLockDate}, inside a closed/locked fiscal period, or — with
 * {@code requireFiscalPeriod} — not covered by any period. The covering period row is held FOR SHARE so a
 * concurrent close cannot flip it between the check and the write. Since finance readiness audit B1 (P2-2) a date more
 * than {@value #FUTURE_LIMIT_SETTING} days after today is refused too (a mistyped year; 0 = no limit).
 */
@Service
public class FiscalPeriodControl {

    /** Setting: the furthest posting date ahead, in days after today (0 = no limit). */
    public static final String FUTURE_LIMIT_SETTING = "accounting.futurePostingLimitDays";

    private final JdbcClient jdbc;
    private final SettingResolverService settings;

    public FiscalPeriodControl(JdbcClient jdbc, SettingResolverService settings) {
        this.jdbc = jdbc;
        this.settings = settings;
    }

    /** The organisation's furthest posting date ahead, in days after today; 0 = no limit. */
    public int futurePostingLimitDays() {
        Object value = settings.resolve(FUTURE_LIMIT_SETTING, SettingContext.EMPTY);
        if (value instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        try {
            return value == null ? 0 : Math.max(0, Integer.parseInt(String.valueOf(value).trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** UTC {@code YYYY-MM-DD} like {@code toISOString().slice(0, 10)}. */
    static String day(Instant i) {
        return i.atOffset(ZoneOffset.UTC).toLocalDate().toString();
    }

    /** The accounting (org-local) {@code YYYY-MM-DD} of {@code i}; {@link #day(Instant)} for a UTC organisation. */
    static String day(Instant i, ZoneId zone) {
        return AccountingDay.of(i, zone).toString();
    }

    static Timestamp ts(Instant i) {
        return Timestamp.valueOf(i.atOffset(ZoneOffset.UTC).toLocalDateTime());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    /** Whether {@link #assertOpen} would accept {@code date} (books lock, period status, required period). */
    public boolean isOpen(Instant date) {
        try {
            assertOpen(date);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    /**
     * Refuse {@code date} when it is closed for posting. Decided on the accounting (org-local) day, ADR-S070: the
     * period bounds and the books lock are org-local wall-clock values, so the posting instant is compared as the
     * org-local wall clock (for a UTC organisation, exactly the instant).
     */
    public void assertOpen(Instant date) {
        String orgId = TenantContext.organizationId();
        ZoneId zone = AccountingDay.zone(jdbc, orgId);
        Instant local = AccountingDay.toWallClock(date, zone);
        record Org(Timestamp booksLockDate, boolean requireFiscalPeriod) {}
        Org org = jdbc.sql("SELECT \"booksLockDate\", \"requireFiscalPeriod\" FROM \"Organization\" WHERE id = ?")
                .param(orgId)
                .query((rs, n) -> new Org(rs.getTimestamp("booksLockDate"), rs.getBoolean("requireFiscalPeriod")))
                .optional().orElse(null);
        if (org != null && org.booksLockDate() != null) {
            Instant lock = org.booksLockDate().toLocalDateTime().toInstant(ZoneOffset.UTC);
            if (!local.isAfter(lock)) {
                throw ApiException.badRequest("Books are locked through " + day(lock) + "; cannot post on " + day(local));
            }
        }
        int ahead = futurePostingLimitDays();
        if (ahead > 0) {
            LocalDate day = local.atOffset(ZoneOffset.UTC).toLocalDate();
            LocalDate today = AccountingDay.of(Instant.now(), zone);
            if (day.isAfter(today.plusDays(ahead))) {
                throw ApiException.badRequest("Posting date " + day + " is more than " + ahead + " days after today ("
                        + today + "); check the date");
            }
        }
        // A preview writes nothing, so it has nothing to protect; the database refuses a row lock in its transaction.
        if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            jdbc.sql("SELECT id FROM \"FiscalPeriod\" WHERE \"organizationId\" = ? AND \"startDate\" <= ? AND"
                    + " \"endDate\" >= ? FOR SHARE")
                    .params(orgId, ts(local), ts(local)).query(String.class).list();
        }
        record Period(String name, String status) {}
        // The most restrictive covering period decides (overlaps are refused since V512, but may predate it). A closed
        // or locked period keeps its dates closed even when soft-deleted: deleting one is refused since V512, so such a
        // row predates the control and must not reopen its range.
        Period period = jdbc.sql("SELECT name, status::text AS status FROM \"FiscalPeriod\" WHERE \"organizationId\" = ?"
                        + " AND \"startDate\" <= ? AND \"endDate\" >= ?"
                        + " AND (\"deletedAt\" IS NULL OR status::text <> 'open')"
                        + " ORDER BY CASE status::text WHEN 'locked' THEN 0 WHEN 'closed' THEN 1 ELSE 2 END,"
                        + " \"startDate\" LIMIT 1")
                .params(orgId, ts(local), ts(local))
                .query((rs, n) -> new Period(rs.getString("name"), rs.getString("status")))
                .optional().orElse(null);
        if (period == null) {
            if (org != null && org.requireFiscalPeriod()) {
                throw ApiException.badRequest("No fiscal period is defined for " + day(local)
                        + "; posting requires an open period");
            }
            return;
        }
        if ("locked".equals(period.status())) {
            throw ApiException.badRequest("Fiscal period '" + period.name() + "' is locked; cannot post on " + day(local));
        }
        if ("closed".equals(period.status())) {
            throw ApiException.badRequest("Fiscal period '" + period.name()
                    + "' is closed; reopen or post to a different period");
        }
    }
}
