package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S108: where the other side of an opening entry goes, in one place. Every service that opens balances asks here
 * (opening balances, opening counts, the opening stock import, the fixed asset import) and posts through
 * {@link #post(Target, PostingRequest)}.
 *
 * <ul>
 * <li>No cut-off date set: the {@code retained_earnings} mapping, the caller's own journal and an ordinary posting,
 * exactly as before (owner decision D5).
 * <li>An open migration: Opening Balance Equity, the opening journal, and an entry that keeps its balance date
 * ({@link PostingService#postOpening}). The first one locks the books through the day before the cut-off date.
 * </ul>
 *
 * <p>Deliberately not {@code @Transactional}: StockPostingService asks for the target while it only checks whether a
 * count could be posted, and an exception thrown out of a transactional bean marks the caller's whole transaction
 * rollback-only.
 */
@Component
public class OpeningEntries {

    /** Where an opening entry goes; {@code migration} is null when no cut-off date is set. */
    public record Target(String equityAccountId, String journalCode, OpeningMigration migration) {}

    /**
     * SQL condition on journal entry {@code e}: it opened a balance before a cut-off date was set, against retained
     * earnings (the opening balances page, the stock and asset imports, an opening count). Never null: a journal
     * written by hand names no source, and it opened nothing.
     */
    static final String OPENED_WITHOUT_CUT_OFF = """
            coalesce(e."sourceType" IN ('opening_balance', 'opening_stock_import', 'asset_import')
             OR (e."sourceType" IN ('invoice', 'vendor_bill') AND EXISTS (SELECT 1 FROM "Document" od
                  WHERE od.id = e."sourceId" AND od."organizationId" = e."organizationId"
                    AND od."sourceType" = 'opening_balance'))
             OR (e."sourceType" = 'stock_adjustment' AND EXISTS (SELECT 1 FROM "StockAdjustment" oa
                  JOIN "InventoryCountSession" oc ON oc."adjustmentId" = oa.id AND oc."countType" = 'opening'
                  WHERE oa."adjCode" = e."sourceId" AND oa."organizationId" = e."organizationId")), false)""";

    /** SQL condition on journal entry {@code e}: an opening entry that stands, posted and not reversed. */
    static final String STANDING =
            "e.\"balanceDate\" IS NOT NULL AND e.status::text = 'posted' AND e.\"reversalOfId\" IS NULL";

    /**
     * SQL condition on journal entry {@code e}: an ordinary entry dated before {@code :start} that counts there. Not
     * counted: balances opened before a cut-off date was set; and an entry with its reversal, if that lies before
     * {@code :start} too, because the two leave nothing behind. A reversal can be reversed in turn, which restores the
     * entry; what happens to it from {@code :start} on changes nothing before.
     */
    static final String ORDINARY_BEFORE_START = """
            e."organizationId" = :org AND e."postingDate" < :start AND e."balanceDate" IS NULL
            AND e."reversalOfId" IS NULL
            AND (WITH RECURSIVE undone (id) AS (
                   SELECT r.id FROM "JournalEntry" r WHERE r."reversalOfId" = e.id AND r."postingDate" < :start
                   UNION ALL
                   SELECT r.id FROM undone u JOIN "JournalEntry" r ON r."reversalOfId" = u.id
                    WHERE r."postingDate" < :start)
                 SELECT count(*) % 2 = 0 FROM undone)
            AND NOT """ + " " + OPENED_WITHOUT_CUT_OFF;

    private static final String SELECT = "SELECT m.id, m.\"cutOffDate\", m.status, m.round, m.\"equityAccountId\","
            + " j.code AS \"journalCode\" FROM \"OpeningBalanceMigration\" m JOIN \"Journal\" j ON j.id ="
            + " m.\"journalId\" WHERE m.\"organizationId\" = ?";

    private final JdbcClient jdbc;
    private final AccountDeterminationService determination;
    private final PostingService posting;
    private final PeriodControlsService periods;

    public OpeningEntries(JdbcClient jdbc, AccountDeterminationService determination, PostingService posting,
            PeriodControlsService periods) {
        this.jdbc = jdbc;
        this.determination = determination;
        this.posting = posting;
        this.periods = periods;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /** The company's migration, or empty when no cut-off date is set. */
    public Optional<OpeningMigration> migration() {
        return read("");
    }

    /**
     * As {@link #migration()}, holding the row until the transaction ends: nobody changes the cut-off date meanwhile.
     */
    Optional<OpeningMigration> hold(boolean toChange) {
        return read(toChange ? " FOR UPDATE OF m" : " FOR SHARE OF m");
    }

    private Optional<OpeningMigration> read(String lock) {
        return jdbc.sql(SELECT + lock).param(org()).query((rs, n) -> new OpeningMigration(rs.getString("id"),
                rs.getObject("cutOffDate", LocalDate.class), rs.getString("status"), rs.getInt("round"),
                rs.getString("equityAccountId"), rs.getString("journalCode"))).optional();
    }

    /**
     * Where an opening entry goes now. Without a cut-off date: the {@code retained_earnings} mapping (400 when it is
     * not configured) and {@code usualJournal}. Refused while a migration cannot take entries.
     */
    public Target target(String usualJournal) {
        OpeningMigration m = migration().orElse(null);
        return m == null ? new Target(determination.mapped("retained_earnings"), usualJournal, null) : target(m);
    }

    /** As {@link #target(String)}; the account is {@code null} when {@code retained_earnings} is not configured. */
    public Target targetOrNone(String usualJournal) {
        OpeningMigration m = migration().orElse(null);
        return m == null ? new Target(determination.mappedOptional("retained_earnings"), usualJournal, null)
                : target(m);
    }

    private Target target(OpeningMigration m) {
        assertTakesEntries(m);
        return new Target(m.equityAccountId(), m.journalCode(), m);
    }

    /** Post an opening entry built for {@code target}; joins the caller's transaction like every posting. */
    public Map<String, Object> post(Target target, PostingRequest request) {
        if (target.migration() == null) {
            return posting.post(request);
        }
        prepare(target.migration());
        return posting.postOpening(request, target.migration().balanceDate(AccountingDay.zone(jdbc)));
    }

    /**
     * The first step of a caller that writes something before it posts (records an approval, creates documents). From
     * now on neither the cut-off date nor the books lock can change.
     *
     * <p>Before the first balance it looks that nothing ordinary lies before the cut-off date. Something may have come
     * in after the date was set, also when somebody locked the books by hand since. The company's row is held to change
     * it, so two first balances wait for each other, and so does an ordinary entry of the old time at the end of its
     * transaction (V878, {@code journal_entry_opening_lock}). As long as a balance stands the books stay locked, see
     * {@link PeriodControlsService#update}, so no later look is needed. Changes nothing itself.
     */
    public void reserve(OpeningMigration m) {
        if (!hold(false).filter(m::equals).isPresent()) {
            throw ApiException.conflict("The cut-off date was changed meanwhile: check the entry and try again");
        }
        if (!balanceStands() || !oldBooksLocked(m, "")) {
            periods.holdLocks();
            assertNothingBefore(m.cutOffDate());
        } else if (!oldBooksLocked(m, " FOR SHARE")) {
            throw ApiException.conflict("The books were opened again meanwhile: check the books lock and try again");
        }
    }

    private boolean balanceStands() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ? AND " + STANDING
                + ")").param(org()).query(Boolean.class).single();
    }

    /**
     * What must be true before an opening entry is written: the migration is still the one the entry was built for and
     * takes entries, and the books are locked through the day before the cut-off date. {@link #post} calls this; a
     * caller that creates documents first calls it before them.
     */
    public void prepare(OpeningMigration m) {
        reserve(m);
        assertTakesEntries(m);
        lockOldBooks(m);
    }

    private void assertTakesEntries(OpeningMigration m) {
        if (!m.isOpen()) {
            throw ApiException.badRequest("The move from the old books is finished: no opening balance can be posted");
        }
        ZoneId zone = AccountingDay.zone(jdbc);
        PostingService.assertReached(m.balanceDate(zone), zone);
    }

    /**
     * No sale, bill, payment or stock move can be dated before the cut-off date once a balance is posted: the books are
     * locked through the day before. A lock that already reaches that day stays as it is.
     */
    private void lockOldBooks(OpeningMigration m) {
        if (!oldBooksLocked(m, "")) {
            periods.lockThrough(lastOldDay(m));
        }
    }

    private static LocalDate lastOldDay(OpeningMigration m) {
        return m.cutOffDate().minusDays(1);
    }

    private boolean oldBooksLocked(OpeningMigration m, String rowLock) {
        Timestamp lock = jdbc.sql("SELECT \"booksLockDate\" FROM \"Organization\" WHERE id = ?" + rowLock).param(org())
                .query((rs, n) -> Optional.ofNullable(rs.getTimestamp(1))).single().orElse(null);
        return lock != null && !com.inventoryerp.kernel.common.WallClockDays.endTs(lastOldDay(m)).after(lock);
    }

    /** Refuse a cut-off date while ordinary entries exist before it. */
    void assertNothingBefore(LocalDate cutOffDate) {
        Instant start = AccountingDay.start(cutOffDate, AccountingDay.zone(jdbc));
        record Found(long count, String first) {}
        Found f = jdbc.sql("SELECT count(*) AS n, (array_agg(e.\"entryNumber\" ORDER BY e.\"postingDate\", e.id))[1] AS"
                        + " first FROM \"JournalEntry\" e WHERE " + ORDINARY_BEFORE_START)
                .param("org", org()).param("start", FiscalPeriodControl.ts(start))
                .query((rs, n) -> new Found(rs.getLong("n"), rs.getString("first"))).single();
        if (f.count() > 0) {
            throw ApiException.conflict(f.count() + (f.count() == 1 ? " entry is" : " entries are") + " dated before "
                    + cutOffDate + " (first: " + f.first() + "). Everything before the cut-off date belongs to the old"
                    + " system. Choose an earlier cut-off date, or take out what was only a trial: delete drafts, and"
                    + " reverse entries on their own day, with the books open for it.");
        }
    }
}
