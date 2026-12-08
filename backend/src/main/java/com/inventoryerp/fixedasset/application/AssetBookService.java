package com.inventoryerp.fixedasset.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetCategory;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * The fixed-asset ledger (ADR-S103): one {@code AssetBookEntry} row per movement of an asset's book value, written in
 * the same transaction as the movement's journal entry. An asset's balances are the sums of its rows: gross carrying
 * amount, accumulated depreciation, accumulated impairment (book value = gross − both), the revaluation surplus, the
 * losses recognised in profit or loss that a later increase gives back through profit or loss, the months and units of
 * useful life consumed, and the month depreciation is recorded through. Rows are never changed: a correction is a
 * reversal row. {@code Asset.currentValue} mirrors the book value of a capitalised asset after every movement.
 *
 * <p>Every money operation on an asset starts with {@link #lock}: the asset row is locked and re-read, so two
 * operations on one asset run one after the other and each sees the other's result.
 */
@Service
public class AssetBookService {

    /** An asset's balances (all amounts in base currency). */
    public record Balances(BigDecimal gross, BigDecimal depreciation, BigDecimal impairment, BigDecimal surplus,
            BigDecimal lossInProfit, int months, BigDecimal units, YearMonth coveredThrough, int rows) {

        static final Balances NONE = new Balances(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, 0, BigDecimal.ZERO, null, 0);

        /** Gross carrying amount less accumulated depreciation and impairment. */
        public BigDecimal bookValue() {
            return gross.subtract(depreciation).subtract(impairment);
        }

        /** Accumulated depreciation and impairment. */
        public BigDecimal accumulated() {
            return depreciation.add(impairment);
        }
    }

    /** The accounts an asset posts to: its category's, else the organization's mappings. */
    public record Accounts(String cost, String accumulated, String expense) {}

    /** One balance of an asset on one account ({@code type}: cost, depreciation or impairment). */
    public record AccountBalance(String type, String accountId, BigDecimal amount) {}

    /**
     * One row to write. Amounts are deltas (positive increases the balance); {@code months} and {@code units} are the
     * useful life consumed.
     */
    public record Movement(String kind, LocalDate date, String period, BigDecimal gross, BigDecimal depreciation,
            BigDecimal impairment, BigDecimal surplus, BigDecimal lossInProfit, int months, BigDecimal units,
            String costAccountId, String depreciationAccountId, String impairmentAccountId, String sourceType,
            String sourceId, String journalEntryId, String notes) {

        /** A row of {@code kind} with no amounts yet. */
        public static Movement of(String kind, LocalDate date, String sourceType, String sourceId,
                String journalEntryId) {
            return new Movement(kind, date, null, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, 0, BigDecimal.ZERO, null, null, null, sourceType, sourceId, journalEntryId, null);
        }

        public Movement period(String p) {
            return new Movement(kind, date, p, gross, depreciation, impairment, surplus, lossInProfit, months, units,
                    costAccountId, depreciationAccountId, impairmentAccountId, sourceType, sourceId, journalEntryId,
                    notes);
        }

        public Movement gross(BigDecimal v, String account) {
            return new Movement(kind, date, period, v, depreciation, impairment, surplus, lossInProfit, months, units,
                    account, depreciationAccountId, impairmentAccountId, sourceType, sourceId, journalEntryId, notes);
        }

        public Movement depreciation(BigDecimal v, String account) {
            return new Movement(kind, date, period, gross, v, impairment, surplus, lossInProfit, months, units,
                    costAccountId, account, impairmentAccountId, sourceType, sourceId, journalEntryId, notes);
        }

        public Movement impairment(BigDecimal v, String account) {
            return new Movement(kind, date, period, gross, depreciation, v, surplus, lossInProfit, months, units,
                    costAccountId, depreciationAccountId, account, sourceType, sourceId, journalEntryId, notes);
        }

        public Movement surplus(BigDecimal v) {
            return new Movement(kind, date, period, gross, depreciation, impairment, v, lossInProfit, months, units,
                    costAccountId, depreciationAccountId, impairmentAccountId, sourceType, sourceId, journalEntryId,
                    notes);
        }

        public Movement lossInProfit(BigDecimal v) {
            return new Movement(kind, date, period, gross, depreciation, impairment, surplus, v, months, units,
                    costAccountId, depreciationAccountId, impairmentAccountId, sourceType, sourceId, journalEntryId,
                    notes);
        }

        public Movement life(int m, BigDecimal u) {
            return new Movement(kind, date, period, gross, depreciation, impairment, surplus, lossInProfit, m,
                    u == null ? BigDecimal.ZERO : u, costAccountId, depreciationAccountId, impairmentAccountId,
                    sourceType, sourceId, journalEntryId, notes);
        }

        public Movement notes(String n) {
            return new Movement(kind, date, period, gross, depreciation, impairment, surplus, lossInProfit, months,
                    units, costAccountId, depreciationAccountId, impairmentAccountId, sourceType, sourceId,
                    journalEntryId, n);
        }
    }

    private static final String LIVE = " AND \"reversedAt\" IS NULL AND kind <> 'reversal'";
    private static final String CLOCK = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final AccountDeterminationService determination;
    private final AccountResolverService accounts;
    private final com.inventoryerp.accounting.application.PostingService posting;

    public AssetBookService(EntityManager em, JdbcClient jdbc, AccountDeterminationService determination,
            AccountResolverService accounts, com.inventoryerp.accounting.application.PostingService posting) {
        this.em = em;
        this.jdbc = jdbc;
        this.determination = determination;
        this.accounts = accounts;
        this.posting = posting;
    }

    /** Decimal places of the base currency (UGX 0, USD 2); 2 while the company has no functional currency yet. */
    public int scale() {
        try {
            return posting.baseScale();
        } catch (ApiException e) {
            return 2;
        }
    }

    /** {@code v} rounded (HALF_UP) to the base currency's decimals. */
    public BigDecimal round(BigDecimal v) {
        return (v == null ? BigDecimal.ZERO : v).setScale(scale(), RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ locking and dates

    /**
     * The asset, locked for the rest of the transaction and re-read (404 {@code Asset <id> not found} when it is not
     * a live asset of the organization).
     */
    public Asset lock(String assetId) {
        List<Asset> rows = em.createQuery("select a from Asset a where a.id = :id", Asset.class)
                .setParameter("id", assetId).getResultList();
        if (rows.isEmpty() || !TenantContext.organizationId().equals(rows.getFirst().getOrganizationId())) {
            throw ApiException.notFound("Asset " + assetId + " not found");
        }
        Asset asset = rows.getFirst();
        em.flush();
        em.refresh(asset, LockModeType.PESSIMISTIC_WRITE);
        return asset;
    }

    /** The organization's accounting zone. */
    public ZoneId zone() {
        return AccountingDay.zone(jdbc);
    }

    /** Today in the organization's zone. */
    public LocalDate today() {
        return LocalDate.now(zone());
    }

    /** The posting instant of a local business date (its first instant in the organization's zone). */
    public Instant at(LocalDate date) {
        return AccountingDay.start(date, zone());
    }

    /** The local business date of a posting instant. */
    public LocalDate dateOf(Instant at) {
        return AccountingDay.of(at, zone());
    }

    /**
     * The business date of a stored date field: a date given without a time (stored at UTC midnight, as Nest's
     * {@code new Date('YYYY-MM-DD')}) is that date; a full timestamp is read in the organization's zone.
     */
    public LocalDate storedDate(Instant at) {
        if (at == null) {
            return today();
        }
        java.time.LocalDateTime utc = java.time.LocalDateTime.ofInstant(at, java.time.ZoneOffset.UTC);
        return utc.toLocalTime().equals(java.time.LocalTime.MIDNIGHT) ? utc.toLocalDate() : dateOf(at);
    }

    /** The business date of a request date ({@code YYYY-MM-DD} or ISO timestamp; today when absent). */
    public LocalDate requestDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return today();
        }
        String v = raw.trim();
        return AccountingDay.isDateOnly(v) ? LocalDate.parse(v) : storedDate(com.inventoryerp.kernel.crud.EntityPatch
                .toInstant(v));
    }

    /** Whether {@code currencyId} is the organization's base currency (null counts as base). */
    public boolean isBaseCurrency(String currencyId) {
        if (currencyId == null) {
            return true;
        }
        String code = jdbc.sql("SELECT code FROM \"Currency\" WHERE id = ?").param(currencyId).query(String.class)
                .optional().orElseThrow(() -> ApiException.badRequest("Currency " + currencyId + " not found"));
        return code.equals(posting.baseCurrency());
    }

    /** The business date of a posted journal entry (today when it is unknown). */
    public LocalDate entryDate(String journalEntryId) {
        if (journalEntryId == null) {
            return today();
        }
        java.sql.Timestamp ts = jdbc.sql("SELECT \"postingDate\" FROM \"JournalEntry\" WHERE id = ?")
                .param(journalEntryId).query(java.sql.Timestamp.class).optional().orElse(null);
        return ts == null ? today() : dateOf(ts.toLocalDateTime().toInstant(java.time.ZoneOffset.UTC));
    }

    // ------------------------------------------------------------------ balances

    /** An asset's balances over all its rows. */
    public Balances balances(String assetId) {
        return balances(assetId, null);
    }

    /** An asset's balances over its rows dated on or before {@code asOf} (all rows when null). */
    public Balances balances(String assetId, LocalDate asOf) {
        Map<String, Object> r = SqlRows.one(jdbc.sql("SELECT coalesce(sum(gross), 0) AS gross,"
                + " coalesce(sum(depreciation), 0) AS depreciation, coalesce(sum(impairment), 0) AS impairment,"
                + " coalesce(sum(surplus), 0) AS surplus, coalesce(sum(\"lossInProfit\"), 0) AS loss,"
                + " coalesce(sum(months), 0) AS months, coalesce(sum(units), 0) AS units, count(*) AS rows,"
                + " max(left(period, 7)) FILTER (WHERE kind IN ('depreciation', 'opening', 'revaluation') AND \"reversedAt\" IS NULL"
                + " AND period ~ '^\\d{4}-\\d{2}') AS covered FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND"
                + " \"assetId\" = ?" + (asOf == null ? "" : " AND \"entryDate\" <= ?"))
                .params(asOf == null ? new Object[] {TenantContext.organizationId(), assetId}
                        : new Object[] {TenantContext.organizationId(), assetId, Date.valueOf(asOf)}));
        if (r == null) {
            return Balances.NONE;
        }
        String covered = (String) r.get("covered");
        return new Balances(SqlRows.dec(r, "gross"), SqlRows.dec(r, "depreciation"), SqlRows.dec(r, "impairment"),
                SqlRows.dec(r, "surplus"), SqlRows.dec(r, "loss"), ((Number) r.get("months")).intValue(),
                SqlRows.dec(r, "units"), covered == null ? null : YearMonth.parse(covered),
                ((Number) r.get("rows")).intValue());
    }

    /** The asset's non-zero balances per account, largest first within each type. */
    public List<AccountBalance> byAccount(String assetId) {
        List<AccountBalance> out = new ArrayList<>();
        for (String[] t : new String[][] {{"cost", "gross", "costAccountId"},
                {"depreciation", "depreciation", "depreciationAccountId"},
                {"impairment", "impairment", "impairmentAccountId"}}) {
            for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT \"" + t[2] + "\" AS account, sum(" + t[1]
                    + ") AS amount FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ? GROUP BY \""
                    + t[2] + "\" HAVING sum(" + t[1] + ") <> 0 ORDER BY abs(sum(" + t[1] + ")) DESC")
                    .params(TenantContext.organizationId(), assetId))) {
                out.add(new AccountBalance(t[0], (String) r.get("account"), SqlRows.dec(r, "amount")));
            }
        }
        return out;
    }

    /** Whether the asset has a live row of one of {@code kinds}. */
    public boolean has(String assetId, String... kinds) {
        return jdbc.sql("SELECT count(*) FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ? AND"
                + " kind = ANY(?::text[])" + LIVE).params(TenantContext.organizationId(), assetId, kinds)
                .query(Long.class).single() > 0;
    }

    /** Live rows of {@code sourceType} / {@code sourceId}, oldest first. */
    public List<Map<String, Object>> live(String assetId, String sourceType, String sourceId) {
        return SqlRows.list(jdbc.sql("SELECT * FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ?"
                + " AND \"sourceType\" = ? AND (?::text IS NULL OR \"sourceId\" = ?)" + LIVE
                + " ORDER BY \"createdAt\", seq").params(TenantContext.organizationId(), assetId, sourceType, sourceId,
                sourceId));
    }

    /** The latest live row of the asset (by creation), or null. */
    public Map<String, Object> latest(String assetId) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND \"assetId\" = ?"
                + LIVE + " ORDER BY \"createdAt\" DESC, seq DESC LIMIT 1")
                .params(TenantContext.organizationId(), assetId));
    }

    /** Every row of the asset, oldest first, with the journal entry number. */
    public List<Map<String, Object>> entries(String assetId) {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT b.id, b.kind, b.\"entryDate\", b.period, b.gross,"
                + " b.depreciation, b.impairment, b.surplus, b.\"lossInProfit\", b.months, b.units, b.\"costAccountId\","
                + " b.\"depreciationAccountId\", b.\"impairmentAccountId\", b.\"sourceType\", b.\"sourceId\","
                + " b.\"journalEntryId\", e.\"entryNumber\", b.\"reversalOfId\", b.\"reversedAt\", b.notes, b.\"createdAt\""
                + " FROM \"AssetBookEntry\" b LEFT JOIN \"JournalEntry\" e ON e.id = b.\"journalEntryId\" WHERE"
                + " b.\"organizationId\" = ? AND b.\"assetId\" = ? ORDER BY b.\"entryDate\", b.\"createdAt\", b.seq")
                .params(TenantContext.organizationId(), assetId));
        for (Map<String, Object> r : rows) {
            for (String k : List.of("gross", "depreciation", "impairment", "surplus", "lossInProfit", "units")) {
                r.put(k, com.inventoryerp.accounting.application.PostingService.plain(SqlRows.dec(r, k)));
            }
        }
        return rows;
    }

    // ------------------------------------------------------------------ writes

    /** Write one row; returns its id. */
    public String write(String assetId, Movement m) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"AssetBookEntry\" (id, \"organizationId\", \"assetId\", kind, \"entryDate\", period, gross,"
                        + " depreciation, impairment, surplus, \"lossInProfit\", months, units, \"costAccountId\","
                        + " \"depreciationAccountId\", \"impairmentAccountId\", \"sourceType\", \"sourceId\","
                        + " \"journalEntryId\", notes, \"createdBy\", \"createdAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, " + CLOCK + ")")
                .params(id, TenantContext.organizationId(), assetId, m.kind(), Date.valueOf(m.date()), m.period(),
                        cents(m.gross()), cents(m.depreciation()), cents(m.impairment()), cents(m.surplus()),
                        cents(m.lossInProfit()), m.months(), m.units() == null ? BigDecimal.ZERO : m.units(),
                        m.costAccountId(), m.depreciationAccountId(), m.impairmentAccountId(), m.sourceType(),
                        m.sourceId(), m.journalEntryId(), m.notes(), TenantContext.userId())
                .update();
        return id;
    }

    /** Reverse a live row: a reversal row negating it (dated {@code date}, entry {@code journalEntryId}). */
    public String reverse(String entryId, LocalDate date, String journalEntryId, String notes) {
        Map<String, Object> r = SqlRows.one(jdbc.sql("SELECT * FROM \"AssetBookEntry\" WHERE id = ? AND"
                + " \"organizationId\" = ?").params(entryId, TenantContext.organizationId()));
        if (r == null || r.get("reversedAt") != null || "reversal".equals(r.get("kind"))) {
            throw ApiException.badRequest("Asset ledger entry " + entryId + " is not a live entry");
        }
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"AssetBookEntry\" (id, \"organizationId\", \"assetId\", kind, \"entryDate\", period, gross,"
                        + " depreciation, impairment, surplus, \"lossInProfit\", months, units, \"costAccountId\","
                        + " \"depreciationAccountId\", \"impairmentAccountId\", \"sourceType\", \"sourceId\","
                        + " \"journalEntryId\", \"reversalOfId\", notes, \"createdBy\", \"createdAt\") SELECT ?,"
                        + " \"organizationId\","
                        + " \"assetId\", 'reversal', ?, period, -gross, -depreciation, -impairment, -surplus,"
                        + " -\"lossInProfit\", -months, -units, \"costAccountId\", \"depreciationAccountId\","
                        + " \"impairmentAccountId\", \"sourceType\", \"sourceId\", ?, id, ?, ?, " + CLOCK
                        + " FROM \"AssetBookEntry\" WHERE id = ?")
                .params(id, Date.valueOf(date), journalEntryId, notes, TenantContext.userId(), entryId).update();
        jdbc.sql("UPDATE \"AssetBookEntry\" SET \"reversedAt\" = now() WHERE id = ?").param(entryId).update();
        return id;
    }

    /**
     * {@code Asset.currentValue} after a movement: the ledger book value of a capitalised asset, 0 once disposed. A
     * register-only asset keeps the value it was given.
     */
    public void sync(Asset asset) {
        if (asset.getStatus() == AssetStatus.DISPOSED) {
            asset.setCurrentValue(BigDecimal.ZERO);
        } else if (Boolean.TRUE.equals(asset.getCapitalised())) {
            asset.setCurrentValue(balances(asset.getId()).bookValue());
        }
        em.flush();
    }

    // ------------------------------------------------------------------ accounts

    /** The asset's accounts: the category's own, else the account mappings. */
    public Accounts accounts(Asset asset) {
        AssetCategory c = asset.getCategoryId() == null ? null : em.find(AssetCategory.class, asset.getCategoryId());
        return accounts(c);
    }

    /** A category's accounts (the mappings where it names none; null category: the mappings). */
    public Accounts accounts(AssetCategory c) {
        String cost = c != null && c.getAssetAccountId() != null ? c.getAssetAccountId()
                : determination.mapped("fixed_asset_valuation");
        String accumulated = c != null && c.getAccumulatedDepreciationAccountId() != null
                ? c.getAccumulatedDepreciationAccountId() : determination.mapped("accumulated_depreciation");
        String expense = c != null && c.getDepreciationExpenseAccountId() != null ? c.getDepreciationExpenseAccountId()
                : determination.mapped("depreciation_expense");
        return new Accounts(cost, accumulated, expense);
    }

    /**
     * The accounts a category resolves to, for comparisons: unmapped fallbacks are null instead of a 400 (a category
     * can be edited before the account mappings are configured).
     */
    public Accounts accountsForComparison(AssetCategory c) {
        String cost = c != null && c.getAssetAccountId() != null ? c.getAssetAccountId()
                : determination.mappedOptional("fixed_asset_valuation");
        String accumulated = c != null && c.getAccumulatedDepreciationAccountId() != null
                ? c.getAccumulatedDepreciationAccountId() : determination.mappedOptional("accumulated_depreciation");
        String expense = c != null && c.getDepreciationExpenseAccountId() != null ? c.getDepreciationExpenseAccountId()
                : determination.mappedOptional("depreciation_expense");
        return new Accounts(cost, accumulated, expense);
    }

    /** The accumulated impairment account (created on first use, as ADR-S073). */
    public String impairmentAccount() {
        return accounts.ensureByCode("ACCUM-IMPAIRMENT", "Accumulated Impairment", "contra_asset",
                "accumulated_impairment");
    }

    /** The impairment loss account (created on first use, as ADR-S073). */
    public String impairmentLossAccount() {
        return accounts.ensureByCode("IMPAIRMENT-LOSS", "Asset Impairment Loss", "other_expense",
                "asset_impairment_loss");
    }

    /** Owner decision D3: the clearing account a credit-sale disposal debits and the buyer's invoice credits. */
    public String disposalClearingAccount() {
        return accounts.ensureByCode("ASSET-DISPOSAL-CLEARING", "Asset Disposal Clearing", "current_asset",
                "asset_disposal_clearing");
    }

    /** Whether {@code accountId} is a postable bank / cash account of the organization. */
    public boolean isCashAccount(String accountId) {
        return accountId != null && accounts.cashEquivalentIds().contains(accountId);
    }

    /** Mapped account (400 naming the mapping when it is not configured). */
    public String mapped(String key) {
        return determination.mapped(key);
    }

    // ------------------------------------------------------------------ helpers

    /** Rounded to cents (HALF_UP), the scale of every ledger amount. */
    public static BigDecimal cents(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    /** The month of a date. */
    public static YearMonth month(LocalDate d) {
        return YearMonth.from(d);
    }

    /** A plain map of the balances, for responses. */
    public static Map<String, Object> json(Balances b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("gross", com.inventoryerp.accounting.application.PostingService.plain(b.gross()));
        m.put("accumulatedDepreciation", com.inventoryerp.accounting.application.PostingService.plain(b.depreciation()));
        m.put("accumulatedImpairment", com.inventoryerp.accounting.application.PostingService.plain(b.impairment()));
        m.put("bookValue", com.inventoryerp.accounting.application.PostingService.plain(b.bookValue()));
        m.put("revaluationSurplus", com.inventoryerp.accounting.application.PostingService.plain(b.surplus()));
        m.put("monthsDepreciated", b.months());
        m.put("unitsUsed", com.inventoryerp.accounting.application.PostingService.plain(b.units()));
        m.put("depreciatedThrough", b.coveredThrough() == null ? null : b.coveredThrough().toString());
        return m;
    }
}
