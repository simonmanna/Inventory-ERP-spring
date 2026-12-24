package com.inventoryerp.fixedasset.application;

import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.fixedasset.application.AssetBookService.Accounts;
import com.inventoryerp.fixedasset.application.AssetBookService.Movement;
import com.inventoryerp.fixedasset.domain.AcquisitionMethod;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetCategory;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S103: go-live import of fixed assets a legacy system already depreciated. Each row brings an asset with its cost,
 * the depreciation accumulated through {@code depreciatedThrough} and the months (or units) of useful life used. The
 * import creates the assets (capitalised, in service), writes each one's {@code opening} ledger row and posts one
 * opening journal (Dr each cost account / Cr each accumulated depreciation account / Cr opening equity for the net
 * book value), unless {@code costAlreadyPosted}: the opening trial balance already carries those balances, so only the
 * register is written (the fixed-asset reconciliation then shows whether the two agree).
 *
 * <p>Preview first. The import must present the preview's token (a hash of the file and of every input it resolved),
 * and approve it explicitly, so what is posted is exactly what was previewed; the {@code asset_acquisition} approval
 * gate then applies to the whole file. A file is imported once. An import is reversed as a whole while none of its
 * assets has moved since.
 */
@Service
public class AssetImportService {

    /** Rows per file. */
    public static final int MAX_ROWS = 500;

    static final String SOURCE = "asset_import";

    /** One asset of the file; amounts in base currency; {@code usefulLife} in months. */
    public record Row(String assetCode, String name, String category, BigDecimal cost,
            BigDecimal accumulatedDepreciation, String inServiceDate, Integer usefulLife, BigDecimal salvageValue,
            Integer monthsUsed, BigDecimal totalUnits, BigDecimal unitsUsed, String serialNumber, String location,
            String branchId, String description) {}

    /**
     * The file: the balance date ({@code openingDate}), the last month the accumulated depreciation covers ({@code
     * YYYY-MM}; by default the opening date's month when it is the month's last day, else the month before) and
     * whether the general ledger already holds the balances.
     */
    public record ImportInput(String openingDate, String depreciatedThrough, Boolean costAlreadyPosted,
            List<Row> rows) {}

    /** A row after validation. */
    private record Checked(int line, Row row, String code, AssetCategory category, Accounts accounts,
            BigDecimal cost, BigDecimal accumulated, LocalDate inService, int life, BigDecimal residual,
            int monthsUsed, BigDecimal totalUnits, BigDecimal unitsUsed, List<String> errors) {

        BigDecimal bookValue() {
            return cost == null || accumulated == null ? null : cost.subtract(accumulated);
        }
    }

    /** The validated file. */
    private record Checks(LocalDate openingDate, YearMonth through, boolean costAlreadyPosted,
            OpeningEntries.Target opening, List<Checked> rows, List<String> errors) {

        String equity() {
            return opening == null ? null : opening.equityAccountId();
        }

        boolean valid() {
            return errors.isEmpty() && rows.stream().allMatch(r -> r.errors().isEmpty());
        }
    }

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final EventBus events;
    private final SequenceService sequence;
    private final AssetService assets;
    private final AssetBookService book;
    private final PostingService posting;
    private final OpeningEntries openings;
    private final AuditService audit;

    public AssetImportService(EntityManager em, JdbcClient jdbc, EventBus events, SequenceService sequence,
            AssetService assets, AssetBookService book, PostingService posting, OpeningEntries openings,
            AuditService audit) {
        this.em = em;
        this.jdbc = jdbc;
        this.events = events;
        this.sequence = sequence;
        this.assets = assets;
        this.book = book;
        this.posting = posting;
        this.openings = openings;
        this.audit = audit;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ------------------------------------------------------------------ preview

    /** Validate the file and show what the import would post; writes nothing. */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(ImportInput in) {
        Checks c = check(in);
        return view(c);
    }

    private Map<String, Object> view(Checks c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", c.valid());
        out.put("errors", c.errors());
        out.put("openingDate", c.openingDate() == null ? null : c.openingDate().toString());
        out.put("depreciatedThrough", c.through() == null ? null : c.through().toString());
        out.put("costAlreadyPosted", c.costAlreadyPosted());
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal accumulated = BigDecimal.ZERO;
        for (Checked r : c.rows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("line", r.line());
            m.put("assetCode", r.code());
            m.put("name", r.row() == null ? null : r.row().name());
            m.put("categoryId", r.category() == null ? null : r.category().getId());
            m.put("categoryName", r.category() == null ? null : r.category().getName());
            m.put("cost", plain(r.cost()));
            m.put("accumulatedDepreciation", plain(r.accumulated()));
            m.put("bookValue", plain(r.bookValue()));
            m.put("inServiceDate", r.inService() == null ? null : r.inService().toString());
            m.put("usefulLife", r.life());
            m.put("monthsUsed", r.monthsUsed());
            m.put("salvageValue", plain(r.residual()));
            m.put("errors", r.errors());
            rows.add(m);
            if (r.cost() != null) {
                cost = cost.add(r.cost());
            }
            if (r.accumulated() != null) {
                accumulated = accumulated.add(r.accumulated());
            }
        }
        out.put("rows", rows);
        out.put("totals", Obj.of("assets", c.rows().size(), "cost", plain(cost), "accumulatedDepreciation",
                plain(accumulated), "bookValue", plain(cost.subtract(accumulated))));
        List<Map<String, Object>> journal = new ArrayList<>();
        if (c.valid() && !c.costAlreadyPosted()) {
            for (Line l : lines(c)) {
                Map<String, Object> a = SqlRows.one(jdbc.sql("SELECT code, name FROM \"Account\" WHERE id = ?")
                        .param(l.accountId()));
                journal.add(Obj.of("accountId", l.accountId(), "accountCode", a == null ? null : a.get("code"),
                        "accountName", a == null ? null : a.get("name"), "branchId", l.branchId(), "debit",
                        l.debit(), "credit", l.credit()));
            }
        }
        out.put("journal", journal);
        out.put("previewToken", c.valid() ? token(c) : null);
        return out;
    }

    // ------------------------------------------------------------------ import

    /**
     * Import the previewed file: {@code previewToken} must be the preview's, and {@code approve} true. Creates the
     * assets, writes their opening rows and posts the opening journal (none when {@code costAlreadyPosted}).
     */
    @Transactional
    public Map<String, Object> importRun(ImportInput in, String previewToken, Boolean approve) {
        if (!Boolean.TRUE.equals(approve)) {
            throw ApiException.badRequest("approve must be true to import the file");
        }
        if (previewToken == null || previewToken.isBlank()) {
            throw ApiException.badRequest("previewToken should not be empty");
        }
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param(SOURCE + ":" + org() + ":" + previewToken)
                .query().listOfRows();
        if (imported(previewToken)) {
            throw ApiException.badRequest("This file was already imported");
        }
        Checks c = check(in);
        if (!c.valid()) {
            throw ApiException.badRequest("The file has errors: preview it again and correct them");
        }
        String token = token(c);
        if (!token.equals(previewToken)) {
            throw ApiException.conflict("The file, or a category or account it uses, changed since the preview:"
                    + " preview it again");
        }
        BigDecimal cost = c.rows().stream().map(Checked::cost).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal accumulated = c.rows().stream().map(Checked::accumulated).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> gate = assets.gate("asset_acquisition", "import:" + token, Obj.of(
                "assets", c.rows().size(),
                "cost", JsNumbers.dec(cost),
                "accumulatedDepreciation", JsNumbers.dec(accumulated),
                "bookValue", JsNumbers.dec(cost.subtract(accumulated)),
                "openingDate", c.openingDate().toString(),
                "costAlreadyPosted", c.costAlreadyPosted()));
        if (AssetService.needsApproval(gate)) {
            throw ApiException.forbidden("Asset import requires approval. Request ID: " + gate.get("requestId") + ".");
        }
        String je = null;
        String entryNumber = null;
        if (!c.costAlreadyPosted()) {
            Map<String, Object> entry = openings.post(c.opening(), new PostingRequest(c.opening().journalCode(),
                    book.at(c.openingDate()), "Fixed asset opening balances (" + c.rows().size() + " assets)", null,
                    null, SOURCE, token, null, SOURCE + ":" + token, null, null, null, lines(c)));
            je = entry == null ? null : (String) entry.get("id");
            entryNumber = entry == null ? null : java.util.Objects.toString(entry.get("entryNumber"), null);
        }
        List<Map<String, Object>> created = new ArrayList<>();
        for (Checked r : c.rows()) {
            Asset a = create(r, c);
            book.write(a.getId(), Movement.of("opening", c.openingDate(), SOURCE, token, je)
                    .period(c.through().toString())
                    .gross(r.cost(), r.accounts().cost())
                    .depreciation(r.accumulated(), r.accounts().accumulated())
                    .life(r.monthsUsed(), r.unitsUsed())
                    .notes(c.costAlreadyPosted() ? "Opening balance (already in the general ledger)"
                            : "Opening balance"));
            em.flush();
            book.sync(a);
            events.publish("fixed_asset.created", Obj.of("id", a.getId(), "organizationId", org()));
            created.add(Obj.of("id", a.getId(), "assetCode", a.getAssetCode(), "name", a.getName()));
        }
        audit.recordInTx(AuditInput.of("AssetImport", token, "create", null, Obj.of("assets", created.size(),
                "cost", JsNumbers.dec(cost), "accumulatedDepreciation", JsNumbers.dec(accumulated), "openingDate",
                c.openingDate().toString(), "journalEntryId", je)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", token);
        out.put("openingDate", c.openingDate().toString());
        out.put("depreciatedThrough", c.through().toString());
        out.put("journalEntryId", je);
        out.put("entryNumber", entryNumber);
        out.put("assets", created);
        out.put("totals", Obj.of("assets", created.size(), "cost", plain(cost), "accumulatedDepreciation",
                plain(accumulated), "bookValue", plain(cost.subtract(accumulated))));
        return out;
    }

    private Asset create(Checked r, Checks c) {
        Row row = r.row();
        Asset a = new Asset();
        a.setOrganizationId(org());
        a.setAssetCode(r.code() != null ? r.code() : sequence.next("asset", "AST-", null));
        a.setName(row.name().trim());
        a.setDescription(blank(row.description()));
        a.setCategoryId(r.category().getId());
        a.setBranchId(blank(row.branchId()));
        a.setLocation(blank(row.location()));
        a.setSerialNumber(blank(row.serialNumber()));
        a.setPurchaseDate(r.inService().atStartOfDay(ZoneOffset.UTC).toInstant());
        a.setPurchaseCost(r.cost());
        a.setCapitalizedCost(r.cost());
        a.setCurrentValue(r.bookValue());
        a.setSalvageValue(r.residual());
        a.setUsefulLife(r.life());
        a.setUsefulLifeUnit("months");
        a.setTotalUnits(r.totalUnits());
        a.setAcquisitionMethod(AcquisitionMethod.PURCHASED);
        a.setStatus(AssetStatus.ACTIVE);
        a.setInServiceDate(r.inService());
        a.setCapitalised(true);
        a.setNotes("Opening balance import as at " + c.openingDate());
        a.setCreatedBy(TenantContext.userId());
        em.persist(a);
        em.flush();
        return a;
    }

    /** Dr cost / Cr accumulated depreciation per account and branch; Cr opening equity for the book value. */
    private List<Line> lines(Checks c) {
        Map<String, BigDecimal[]> by = new LinkedHashMap<>();
        BigDecimal net = BigDecimal.ZERO;
        for (Checked r : c.rows()) {
            String branch = blank(r.row().branchId());
            String suffix = "|" + (branch == null ? "" : branch);
            by.computeIfAbsent("D|" + r.accounts().cost() + suffix, k -> new BigDecimal[] {BigDecimal.ZERO})[0] =
                    by.get("D|" + r.accounts().cost() + suffix)[0].add(r.cost());
            if (r.accumulated().signum() > 0) {
                by.computeIfAbsent("C|" + r.accounts().accumulated() + suffix, k -> new BigDecimal[] {BigDecimal.ZERO})[0]
                        = by.get("C|" + r.accounts().accumulated() + suffix)[0].add(r.accumulated());
            }
            net = net.add(r.bookValue());
        }
        List<Line> lines = new ArrayList<>();
        String label = "Fixed asset opening balances as at " + c.openingDate();
        for (Map.Entry<String, BigDecimal[]> e : by.entrySet()) {
            String[] k = e.getKey().split("\\|", -1);
            String branch = k[2].isEmpty() ? null : k[2];
            String amount = JsNumbers.dec(e.getValue()[0]);
            lines.add("D".equals(k[0]) ? new Line(k[1], amount, null, null, label, branch, null, null)
                    : new Line(k[1], null, amount, null, label, branch, null, null));
        }
        if (net.signum() > 0) {
            lines.add(new Line(c.equity(), null, JsNumbers.dec(net), null, label + " · opening equity", null, null,
                    null));
        }
        return lines;
    }

    // ------------------------------------------------------------------ imports and their reversal

    /** The imports of the organization, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> imports() {
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT b.\"sourceId\" AS id, min(b.\"entryDate\") AS"
                + " \"openingDate\", max(b.period) AS \"depreciatedThrough\", count(*) AS assets, sum(b.gross) AS cost,"
                + " sum(b.depreciation) AS \"accumulatedDepreciation\", max(b.\"journalEntryId\") AS \"journalEntryId\","
                + " max(e.\"entryNumber\") AS \"entryNumber\", min(b.\"createdAt\") AS \"createdAt\","
                + " bool_and(b.\"reversedAt\" IS NOT NULL) AS reversed FROM \"AssetBookEntry\" b LEFT JOIN"
                + " \"JournalEntry\" e ON e.id = b.\"journalEntryId\" WHERE b.\"organizationId\" = ? AND b.kind ="
                + " 'opening' AND b.\"sourceType\" = ? GROUP BY b.\"sourceId\" ORDER BY min(b.\"createdAt\") DESC")
                .params(org(), SOURCE));
        for (Map<String, Object> r : rows) {
            r.put("cost", plain(SqlRows.dec(r, "cost")));
            r.put("accumulatedDepreciation", plain(SqlRows.dec(r, "accumulatedDepreciation")));
        }
        return rows;
    }

    /**
     * Reverse an import: its journal entry is reversed, its opening rows are reversed and its assets are deleted.
     * Refused once one of its assets has moved since (depreciation, revaluation, impairment, disposal ...).
     */
    @Transactional
    public Map<String, Object> reverse(String importId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param(SOURCE + ":" + org() + ":" + importId)
                .query().listOfRows();
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT id, \"assetId\", \"journalEntryId\" FROM"
                + " \"AssetBookEntry\" WHERE \"organizationId\" = ? AND kind = 'opening' AND \"sourceType\" = ? AND"
                + " \"sourceId\" = ? AND \"reversedAt\" IS NULL ORDER BY \"createdAt\", seq")
                .params(org(), SOURCE, importId));
        if (rows.isEmpty()) {
            throw ApiException.notFound("Import " + importId + " not found or already reversed");
        }
        List<Asset> locked = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Asset a = book.lock((String) r.get("assetId"));
            long others = jdbc.sql("SELECT count(*) FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND"
                    + " \"assetId\" = ? AND id <> ? AND \"reversedAt\" IS NULL AND kind <> 'reversal'")
                    .params(org(), a.getId(), r.get("id")).query(Long.class).single();
            if (others > 0 || a.getStatus() == AssetStatus.DISPOSED) {
                throw ApiException.badRequest("Asset " + a.getAssetCode() + " has moved since the import (depreciation,"
                        + " revaluation, impairment or disposal); the import cannot be reversed");
            }
            locked.add(a);
        }
        String je = (String) rows.getFirst().get("journalEntryId");
        String reversal = null;
        LocalDate date = book.today();
        if (je != null) {
            Map<String, Object> entry = posting.reverse(je, null, "Reversal of fixed asset opening balances");
            reversal = entry == null ? null : (String) entry.get("id");
            date = book.entryDate(reversal);
        }
        for (int i = 0; i < rows.size(); i++) {
            Asset a = locked.get(i);
            book.reverse((String) rows.get(i).get("id"), date, reversal, "Import reversed");
            a.setCapitalised(false);
            em.flush();
            em.createQuery("delete from AssetDepreciation d where d.assetId = :id").setParameter("id", a.getId())
                    .executeUpdate();
            em.createNativeQuery("UPDATE \"Asset\" SET \"deletedAt\" = " + AssetService.NOW + ", \"updatedAt\" = "
                            + AssetService.NOW + " WHERE id = ?1 AND \"organizationId\" = ?2")
                    .setParameter(1, a.getId()).setParameter(2, org()).executeUpdate();
            events.publish("fixed_asset.deleted", Obj.of("id", a.getId(), "organizationId", org()));
        }
        audit.recordInTx(AuditInput.of("AssetImport", importId, "cancel", null, Obj.of("assets", rows.size(),
                "reversalEntryId", reversal)));
        return Obj.of("id", importId, "reversed", true, "assets", rows.size(), "reversalEntryId", reversal);
    }

    private boolean imported(String token) {
        return jdbc.sql("SELECT count(*) FROM \"AssetBookEntry\" WHERE \"organizationId\" = ? AND kind = 'opening'"
                + " AND \"sourceType\" = ? AND \"sourceId\" = ? AND \"reversedAt\" IS NULL")
                .params(org(), SOURCE, token).query(Long.class).single() > 0;
    }

    // ------------------------------------------------------------------ validation

    private Checks check(ImportInput in) {
        List<String> errors = new ArrayList<>();
        List<Row> rows = in == null || in.rows() == null ? List.of() : in.rows();
        if (rows.isEmpty()) {
            errors.add("rows should not be empty");
        }
        if (rows.size() > MAX_ROWS) {
            throw ApiException.badRequest("An asset import holds at most " + MAX_ROWS + " rows; split the file");
        }
        LocalDate opening = null;
        try {
            opening = in == null || in.openingDate() == null ? null : LocalDate.parse(in.openingDate().trim());
        } catch (DateTimeParseException e) {
            // reported below
        }
        if (opening == null) {
            errors.add("openingDate must be a date (YYYY-MM-DD)");
        } else if (opening.isAfter(book.today())) {
            errors.add("openingDate cannot be in the future");
        }
        YearMonth through = null;
        if (in != null && in.depreciatedThrough() != null && !in.depreciatedThrough().isBlank()) {
            try {
                through = YearMonth.parse(in.depreciatedThrough().trim());
            } catch (DateTimeParseException e) {
                errors.add("depreciatedThrough must be a YYYY-MM month");
            }
        } else if (opening != null) {
            through = opening.getDayOfMonth() == opening.lengthOfMonth() ? YearMonth.from(opening)
                    : YearMonth.from(opening).minusMonths(1);
        }
        if (through != null && opening != null && through.isAfter(YearMonth.from(opening))) {
            errors.add("depreciatedThrough cannot be after the opening date's month");
        }
        boolean already = in != null && Boolean.TRUE.equals(in.costAlreadyPosted());
        OpeningEntries.Target target = null;
        if (!already) {
            try {
                target = openings.target("GEN");
            } catch (ApiException e) {
                errors.add(e.getMessage());
            }
        }
        if (target != null && target.migration() != null) {
            checkCutOff(target.migration().cutOffDate(), opening, through, errors);
        }
        Map<String, AssetCategory> byId = new HashMap<>();
        Map<String, List<AssetCategory>> byName = new HashMap<>();
        for (AssetCategory cat : em.createQuery("select c from AssetCategory c where c.organizationId = :org and"
                + " c.deletedAt is null", AssetCategory.class).setParameter("org", org()).getResultList()) {
            byId.put(cat.getId(), cat);
            byName.computeIfAbsent(cat.getName().trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(cat);
        }
        Set<String> codes = new HashSet<>();
        Set<String> branches = new HashSet<>(jdbc.sql("SELECT id FROM \"Branch\" WHERE \"organizationId\" = ?")
                .param(org()).query(String.class).list());
        List<Checked> out = new ArrayList<>();
        int line = 0;
        for (Row r : rows) {
            line++;
            out.add(checkRow(line, r, opening, through, byId, byName, codes, branches));
        }
        return new Checks(opening, through, already, target, out, errors);
    }

    /**
     * ADR-S108: in a migration the file describes the assets at the start of the cut-off date, not a later position.
     */
    private static void checkCutOff(LocalDate cutOff, LocalDate opening, YearMonth through, List<String> errors) {
        if (opening != null && opening.isBefore(cutOff)) {
            errors.add("openingDate cannot be before the cut-off date " + cutOff);
        }
        if (through != null && !through.atEndOfMonth().isBefore(cutOff)) {
            errors.add("depreciatedThrough must be a month that ended before the cut-off date " + cutOff);
        }
    }

    private Checked checkRow(int line, Row r, LocalDate opening, YearMonth through, Map<String, AssetCategory> byId,
            Map<String, List<AssetCategory>> byName, Set<String> codes, Set<String> branches) {
        List<String> errors = new ArrayList<>();
        if (r == null) {
            errors.add("The row is empty");
            return new Checked(line, null, null, null, null, null, null, null, 0, null, 0, null, null, errors);
        }
        String code = blank(r.assetCode());
        if (code != null) {
            if (!codes.add(code)) {
                errors.add("assetCode " + code + " appears more than once in the file");
            } else if (jdbc.sql("SELECT count(*) FROM \"Asset\" WHERE \"organizationId\" = ? AND \"assetCode\" = ?")
                    .params(org(), code).query(Long.class).single() > 0) {
                errors.add("assetCode " + code + " already exists");
            }
        }
        if (r.name() == null || r.name().isBlank()) {
            errors.add("name should not be empty");
        }
        AssetCategory category = null;
        String cat = blank(r.category());
        if (cat == null) {
            errors.add("category should not be empty");
        } else if (byId.containsKey(cat)) {
            category = byId.get(cat);
        } else {
            List<AssetCategory> named = byName.getOrDefault(cat.toLowerCase(Locale.ROOT), List.of());
            if (named.size() == 1) {
                category = named.getFirst();
            } else {
                errors.add(named.isEmpty() ? "Category " + cat + " not found"
                        : "Category name " + cat + " matches more than one category: use its id");
            }
        }
        Accounts accounts = null;
        if (category != null) {
            try {
                accounts = book.accounts(category);
            } catch (ApiException e) {
                errors.add(e.getMessage());
            }
        }
        BigDecimal cost = r.cost() == null ? null : book.round(r.cost());
        if (cost == null || cost.signum() <= 0) {
            errors.add("cost must be greater than 0");
        }
        BigDecimal accumulated = book.round(r.accumulatedDepreciation() == null ? BigDecimal.ZERO
                : r.accumulatedDepreciation());
        if (accumulated.signum() < 0) {
            errors.add("accumulatedDepreciation must not be less than 0");
        }
        LocalDate inService = null;
        try {
            inService = r.inServiceDate() == null ? null : LocalDate.parse(r.inServiceDate().trim());
        } catch (DateTimeParseException e) {
            // reported below
        }
        if (inService == null) {
            errors.add("inServiceDate must be a date (YYYY-MM-DD)");
        } else if (opening != null && inService.isAfter(opening)) {
            errors.add("inServiceDate must be on or before the opening date");
        }
        int life = r.usefulLife() != null ? r.usefulLife()
                : category != null && category.getDefaultUsefulLife() != null ? category.getDefaultUsefulLife() : 0;
        if (life <= 0) {
            errors.add("usefulLife must be greater than 0 (months)");
        }
        BigDecimal residual = book.round(r.salvageValue() != null ? r.salvageValue()
                : category != null && category.getDefaultResidualValue() != null ? category.getDefaultResidualValue()
                : BigDecimal.ZERO);
        if (cost != null && cost.signum() > 0 && (residual.signum() < 0 || residual.compareTo(cost) >= 0)) {
            errors.add("salvageValue must be at least 0 and below the cost");
        } else if (cost != null && accumulated.compareTo(cost.subtract(residual)) > 0) {
            errors.add("accumulatedDepreciation cannot take the book value below the salvage value");
        }
        boolean notYet = inService != null && through != null && YearMonth.from(inService).isAfter(through);
        int used = 0;
        if (r.monthsUsed() != null) {
            used = r.monthsUsed();
        } else if (inService != null && through != null && !notYet) {
            used = (int) Math.min(Math.max(0, life), YearMonth.from(inService).until(through, ChronoUnit.MONTHS) + 1);
        }
        if (used < 0 || (life > 0 && used > life)) {
            errors.add("monthsUsed must be between 0 and the useful life");
        }
        if (notYet && (used > 0 || accumulated.signum() > 0)) {
            errors.add("An asset put in service after " + through + " has no depreciation yet");
        }
        BigDecimal totalUnits = r.totalUnits();
        BigDecimal unitsUsed = r.unitsUsed() == null ? BigDecimal.ZERO : r.unitsUsed();
        if (category != null && category.getDepreciationMethod() != null
                && DepreciationCalculator.byUnits(category.getDepreciationMethod().value())) {
            if (totalUnits == null || totalUnits.signum() <= 0) {
                errors.add("totalUnits must be greater than 0 for units-of-production depreciation");
            } else if (unitsUsed.signum() < 0 || unitsUsed.compareTo(totalUnits) > 0) {
                errors.add("unitsUsed must be between 0 and totalUnits");
            }
        }
        String branch = blank(r.branchId());
        if (branch != null && !branches.contains(branch)) {
            errors.add("branchId " + branch + " not found");
        }
        return new Checked(line, r, code, category, accounts, cost, accumulated, inService, life, residual, used,
                totalUnits, unitsUsed, errors);
    }

    /** A hash of the organization, the file as resolved and the accounts each row posts to. */
    private String token(Checks c) {
        StringBuilder s = new StringBuilder(org()).append('\n').append(c.openingDate()).append('|')
                .append(c.through()).append('|').append(c.costAlreadyPosted()).append('|').append(c.equity());
        for (Checked r : c.rows()) {
            Row row = r.row();
            s.append('\n').append(String.join("|", String.valueOf(r.code()), row.name().trim(),
                    r.category().getId(), r.accounts().cost(), r.accounts().accumulated(), plain(r.cost()),
                    plain(r.accumulated()), String.valueOf(r.inService()), String.valueOf(r.life()),
                    plain(r.residual()), String.valueOf(r.monthsUsed()), plain(r.totalUnits()), plain(r.unitsUsed()),
                    String.valueOf(blank(row.serialNumber())), String.valueOf(blank(row.location())),
                    String.valueOf(blank(row.branchId())), String.valueOf(blank(row.description()))));
        }
        try {
            return "fa-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(s.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
