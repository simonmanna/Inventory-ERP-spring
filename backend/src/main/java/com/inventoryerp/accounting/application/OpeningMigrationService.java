package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.settings.TimeZoneLock;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S108: the cut-off date of a company's move from its old books. The boundary is 00:00 at the start of that day in
 * the company's time zone: everything before it belongs to the old system, everything from then on to the ERP.
 *
 * <p>Setting it changes nothing in the ledger. It decides where opening entries go from then on
 * ({@link OpeningEntries}) and creates what they need: the account Opening Balance Equity (mapping
 * {@value #EQUITY_MAPPING}, closed to manual posting) and a journal of type {@code opening}. It is refused while
 * ordinary entries exist before it, and can change only while no opening entry stands.
 */
@Service
public class OpeningMigrationService {

    /** The account mapping of Opening Balance Equity. */
    public static final String EQUITY_MAPPING = "opening_balance_equity";

    static final String EQUITY_CODE = "3900";
    static final String EQUITY_NAME = "Opening Balance Equity";
    static final String JOURNAL_CODE = "OPENING";

    /** Most entries before a cut-off date the page lists; their number is given in full. */
    static final int LISTED = 50;

    private static final String AUDIT_ENTITY = "OpeningBalanceMigration";

    private final JdbcClient jdbc;
    private final OpeningEntries entries;
    private final OpeningMigrationSwitches switches;
    private final AccountResolverService accounts;
    private final AuditService audit;
    private final SegregationOfDutiesService sod;

    public OpeningMigrationService(JdbcClient jdbc, OpeningEntries entries, OpeningMigrationSwitches switches,
            AccountResolverService accounts, AuditService audit, SegregationOfDutiesService sod) {
        this.jdbc = jdbc;
        this.entries = entries;
        this.switches = switches;
        this.accounts = accounts;
        this.audit = audit;
        this.sod = sod;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * The migration, and the ordinary entries dated before {@code candidate} (else before the cut-off date that is
     * set): a cut-off date can only be set where there are none. Everybody learns how many there are; which ones, only
     * whoever sets the date or may read journal entries.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> view(LocalDate candidate) {
        OpeningMigration m = entries.migration().orElse(null);
        ZoneId zone = AccountingDay.zone(jdbc);
        LocalDate cutOff = m == null ? null : m.cutOffDate();
        LocalDate asked = candidate != null ? candidate : cutOff;
        Standing standing = standing();
        String fixedBy = m == null ? null : fixedBy(m, standing);
        Map<String, Object> out = Obj.of("enabled", switches.migration(), "declaredVatEnabled", switches.declaredVat(),
                "cutOffDate", cutOff == null ? null : cutOff.toString(), "status", m == null ? null : m.status(),
                "round", m == null ? null : m.round(), "timezone", zone.getId(),
                "boundary", asked == null ? null : AccountingDay.start(asked, zone),
                "booksLockedThrough", jdbc.sql("SELECT to_char(\"booksLockDate\", 'YYYY-MM-DD') AS d FROM"
                        + " \"Organization\" WHERE id = ?").param(org()).query().singleRow().get("d"),
                "postedEntries", standing.entries(), "canChange", fixedBy == null);
        out.put("fixedBy", fixedBy);
        out.put("fixedBecause", fixedBy == null ? null : fixedBecause(fixedBy, m, standing));
        out.put("equityAccount", m == null ? null : account(m.equityAccountId()));
        out.put("journalCode", m == null ? null : m.journalCode());
        // whoever enters a balance may approve it too, unless the company has switched this rule on
        out.put("twoPersonRule", sod.enforced(SegregationOfDutiesService.OPENING_BALANCE));
        out.put("entriesBefore", asked == null ? 0 : countBefore(asked, zone));
        List<String> held = TenantContext.permissions();
        boolean mayList = held.contains(Permissions.OPENING_BALANCE__CLOSE)
                || held.contains(Permissions.JOURNAL_ENTRY__READ);
        out.put("firstEntriesBefore", asked == null || !mayList ? List.of() : listBefore(asked, zone));
        return out;
    }

    /** Set the cut-off date, or change it while no opening entry stands. */
    @Transactional
    public Map<String, Object> setCutOffDate(LocalDate cutOffDate) {
        switches.requireMigration();
        assertPlausible(cutOffDate);
        // Two people setting it at the same time: the second waits here and then changes what the first has set.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(? || '|opening-migration', 0))").param(org())
                .query().listOfRows();
        OpeningMigration before = entries.hold(true).orElse(null);
        if (before != null && before.cutOffDate().equals(cutOffDate)) {
            return view(null);
        }
        assertEfrisTested();
        assertZoneKnown();
        if (before != null) {
            assertChangeable(before);
        }
        entries.assertNothingBefore(cutOffDate);
        if (before == null) {
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"OpeningBalanceMigration\" (id, \"organizationId\", \"cutOffDate\","
                            + " \"equityAccountId\", \"journalId\", \"createdById\", \"updatedById\") VALUES (?, ?, ?,"
                            + " ?, ?, ?, ?)")
                    .params(id, org(), cutOffDate, equityAccount(), openingJournal(), TenantContext.userId(),
                            TenantContext.userId()).update();
            audit.recordInTx(AuditInput.of(AUDIT_ENTITY, id, "create", null, Obj.of("cutOffDate",
                    cutOffDate.toString())));
        } else {
            jdbc.sql("UPDATE \"OpeningBalanceMigration\" SET \"cutOffDate\" = ?, \"updatedById\" = ?, \"updatedAt\" ="
                            + " now() WHERE id = ? AND \"organizationId\" = ?")
                    .params(cutOffDate, TenantContext.userId(), before.id(), org()).update();
            audit.recordInTx(AuditInput.of(AUDIT_ENTITY, before.id(), "update", Obj.of("cutOffDate",
                    before.cutOffDate().toString()), Obj.of("cutOffDate", cutOffDate.toString())));
        }
        return view(null);
    }

    /**
     * Refuse the direct way to open balances once a cut-off date is set: from then on they are entered, approved and
     * posted as opening balance entries, so nobody can pass by the approval.
     */
    public void refuseDirectPosting() {
        entries.migration().ifPresent(m -> {
            throw ApiException.conflict("This company moves its old balances with the cut-off date " + m.cutOffDate()
                    + ": enter them as an opening balance entry, which is approved before it is posted");
        });
    }

    // ------------------------------------------------------------------ rules

    /** A mistyped year is refused; an old date is fine as long as nothing ordinary lies before it. */
    private void assertPlausible(LocalDate cutOffDate) {
        LocalDate today = AccountingDay.of(Instant.now(), AccountingDay.zone(jdbc));
        if (cutOffDate.isAfter(today.plusYears(1)) || cutOffDate.getYear() < 2000) {
            throw ApiException.badRequest("The cut-off date " + cutOffDate + " cannot be right: check the year");
        }
    }

    private void assertChangeable(OpeningMigration m) {
        Standing standing = standing();
        String fixedBy = fixedBy(m, standing);
        if (fixedBy != null) {
            throw ApiException.conflict(fixedBecause(fixedBy, m, standing));
        }
    }

    /**
     * What keeps the cut-off date from changing now, or null while it can. Old invoices, advances and an asset import
     * can be reversed first; opening stock cannot, neither a submitted opening count nor an opening stock import.
     */
    private static String fixedBy(OpeningMigration m, Standing standing) {
        return !m.isOpen() ? "finished" : standing.stock() > 0 ? "stock" : standing.entries() > 0 ? "entries" : null;
    }

    private static String fixedBecause(String fixedBy, OpeningMigration m, Standing standing) {
        if ("finished".equals(fixedBy)) {
            return "The move from the old books is finished: its cut-off date cannot change";
        }
        if ("stock".equals(fixedBy)) {
            return "The cut-off date is " + m.cutOffDate() + " and opening stock is posted for it. Opening stock cannot"
                    + " be reversed, so this date is final.";
        }
        boolean one = standing.entries() == 1;
        return "The cut-off date is " + m.cutOffDate() + " and " + standing.entries()
                + (one ? " opening entry is" : " opening entries are") + " posted for it. Reverse "
                + (one ? "it" : "them") + " before changing the date.";
    }

    /** The old invoices of a company on EFRIS must not reach the tax authority as new ones; that is not tested yet. */
    private void assertEfrisTested() {
        if (switches.efrisTested()) {
            return;
        }
        boolean efris = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"SalesSettings\" WHERE \"organizationId\" = ? AND"
                + " \"fiscalProvider\" = 'efris')").param(org()).query(Boolean.class).single();
        if (efris) {
            throw ApiException.conflict("This company sends its invoices to EFRIS. Moving old balances with EFRIS is"
                    + " not switched on for this installation: it has to pass the test with the tax authority first.");
        }
    }

    /**
     * The boundary is 00:00 in the company's time zone, and the database holds the entries before it against the books
     * lock (V878), so it has to know that zone. {@link TimeZoneLock} sees to it that it stays so.
     */
    private void assertZoneKnown() {
        String zone = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(org()).query(String.class)
                .single();
        if (!TimeZoneLock.known(jdbc, zone)) {
            throw ApiException.conflict("The time zone of this company is set to \"" + zone + "\". A cut-off date needs"
                    + " a name with region and city, for example Africa/Kampala: choose it in the company settings"
                    + " first.");
        }
    }

    /** Opening entries that stand, and how many of them brought stock. */
    private record Standing(long entries, long stock) {}

    private Standing standing() {
        return jdbc.sql("SELECT count(*) AS entries, count(*) FILTER (WHERE e.\"sourceType\" IN ('stock_adjustment',"
                        + " 'opening_stock_import')) AS stock FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ?"
                        + " AND " + OpeningEntries.STANDING).param(org())
                .query((rs, n) -> new Standing(rs.getLong("entries"), rs.getLong("stock"))).single();
    }

    // ------------------------------------------------------------------ account and journal

    /**
     * The account of the company's {@value #EQUITY_MAPPING} mapping, else account 3900, created here and closed to
     * manual posting. An account 3900 that exists already belongs to something else: it is not taken over silently.
     */
    private String equityAccount() {
        String mapped = accounts.byMappingOptional(EQUITY_MAPPING);
        if (mapped != null) {
            assertUsable(mapped);
            return mapped;
        }
        String taken = jdbc.sql("SELECT name FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?")
                .params(org(), EQUITY_CODE).query(String.class).optional().orElse(null);
        if (taken != null) {
            throw ApiException.conflict("Account " + EQUITY_CODE + " (" + taken + ") exists already. Choose the account"
                    + " for the opening balances under Accounting > Account mappings (" + EQUITY_NAME + "): an equity"
                    + " account that is used for nothing else.");
        }
        String id = accounts.ensureByCode(EQUITY_CODE, EQUITY_NAME, "equity", EQUITY_MAPPING);
        jdbc.sql("UPDATE \"Account\" SET \"allowManualPosting\" = false, \"updatedAt\" = now() WHERE id = ? AND"
                + " \"organizationId\" = ?").params(id, org()).update();
        accounts.invalidate(org());
        return id;
    }

    /** An account the company chose itself: equity, in use for nothing else, and not Retained Earnings. */
    private void assertUsable(String accountId) {
        AccountMeta a = accounts.metaById(accountId);
        String wrong = !"equity".equals(a.classification()) ? "is not an equity account"
                : !a.isPostable() || !a.isActive() || a.deprecatedAt() != null ? "cannot be posted to"
                : Objects.equals(accountId, accounts.byMappingOptional("retained_earnings"))
                        ? "is Retained Earnings; the opening balances need an account of their own"
                : used(accountId) ? "has postings already; the opening balances need an account of their own" : null;
        if (wrong != null) {
            throw ApiException.conflict("Account " + a.code() + " " + a.name() + " " + wrong + ". Choose another one"
                    + " under Accounting > Account mappings (" + EQUITY_NAME + ").");
        }
    }

    private boolean used(String accountId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"JournalLine\" WHERE \"organizationId\" = ? AND \"accountId\" ="
                + " ?)").params(org(), accountId).query(Boolean.class).single();
    }

    private String openingJournal() {
        record Row(String id, String type, boolean usable) {}
        Row row = jdbc.sql("SELECT id, \"journalType\"::text AS type, \"isActive\" AND \"deletedAt\" IS NULL AS usable"
                        + " FROM \"Journal\" WHERE \"organizationId\" = ? AND code = ?").params(org(), JOURNAL_CODE)
                .query((rs, n) -> new Row(rs.getString("id"), rs.getString("type"), rs.getBoolean("usable"))).optional()
                .orElse(null);
        if (row == null) {
            String id = UUID.randomUUID().toString();
            jdbc.sql("INSERT INTO \"Journal\" (id, \"organizationId\", code, name, \"journalType\", \"updatedAt\")"
                    + " VALUES (?, ?, ?, 'Opening Balances', 'opening', now())").params(id, org(), JOURNAL_CODE)
                    .update();
            return id;
        }
        if (!"opening".equals(row.type()) || !row.usable()) {
            throw ApiException.conflict("The journal " + JOURNAL_CODE + " exists already and is not an active journal"
                    + " of type opening. Give it another code first.");
        }
        return row.id();
    }

    // ------------------------------------------------------------------ what lies before a date

    private long countBefore(LocalDate day, ZoneId zone) {
        return jdbc.sql("SELECT count(*) FROM \"JournalEntry\" e WHERE " + OpeningEntries.ORDINARY_BEFORE_START)
                .param("org", org()).param("start", FiscalPeriodControl.ts(AccountingDay.start(day, zone)))
                .query(Long.class).single();
    }

    private List<Map<String, Object>> listBefore(LocalDate day, ZoneId zone) {
        return SqlRows.list(jdbc.sql("SELECT e.id, e.\"entryNumber\", e.\"postingDate\", e.description,"
                + " e.\"sourceType\", e.status::text AS status FROM \"JournalEntry\" e WHERE "
                + OpeningEntries.ORDINARY_BEFORE_START + " ORDER BY e.\"postingDate\", e.id LIMIT " + LISTED)
                .param("org", org()).param("start", FiscalPeriodControl.ts(AccountingDay.start(day, zone))));
    }

    private Map<String, Object> account(String id) {
        return SqlRows.one(jdbc.sql("SELECT id, code, name FROM \"Account\" WHERE id = ? AND \"organizationId\" = ?")
                .params(id, org()));
    }
}
