package com.inventoryerp.fixedasset.application;

import static com.inventoryerp.accounting.application.PostingService.plain;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.fixedasset.application.AssetBookService.Balances;
import com.inventoryerp.fixedasset.application.AssetBookService.Movement;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Fixed-asset impairment (IAS 36; ADR-S073, on the asset ledger since ADR-S103). An impairment writes the carrying
 * amount down to the recoverable amount: Cr {@code accumulated_impairment}; Dr the asset's revaluation surplus first
 * (IAS 36.61) and {@code asset_impairment_loss} for the rest. Depreciation afterwards runs on the lower carrying amount
 * over the remaining life (IAS 36.63). A reversal books the opposite: income up to the losses recognised in profit or
 * loss, surplus beyond (IAS 36.119), capped at the impairment still on the books and at the carrying amount the asset
 * would have had without any impairment (IAS 36.117, a replay of the ledger without impairments). Both need the
 * depreciation due before their date to be posted first. Disposal clears the accumulated impairment.
 */
@Service
public class AssetImpairmentService {

    /** {@code POST /fixed-assets/:assetId/impairments} and {@code /impairments/reversal}. */
    public record ImpairmentInput(
            @NotNull @DecimalMin("0") BigDecimal recoverableAmount,
            @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}.*$") String date,
            @Size(max = 1000) String reason) {}

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final PostingService posting;
    private final AssetBookService book;
    private final AssetDepreciationService depreciation;
    private final AuditService audit;

    public AssetImpairmentService(EntityManager em, JdbcClient jdbc, PostingService posting, AssetBookService book,
            AssetDepreciationService depreciation, AuditService audit) {
        this.em = em;
        this.jdbc = jdbc;
        this.posting = posting;
        this.book = book;
        this.depreciation = depreciation;
        this.audit = audit;
    }

    /** Carrying amount, accumulated impairment, the reversal headroom and the impairment history of an asset. */
    @Transactional(readOnly = true)
    public Map<String, Object> summary(String assetId) {
        Asset asset = owned(assetId);
        boolean capitalised = Boolean.TRUE.equals(asset.getCapitalised());
        Balances b = book.balances(assetId);
        BigDecimal carrying = capitalised ? b.bookValue() : nz(asset.getCurrentValue());
        BigDecimal accumulated = b.impairment();
        BigDecimal headroom = capitalised && accumulated.signum() > 0
                ? accumulated.min(depreciation.withoutImpairment(asset).subtract(carrying)).max(BigDecimal.ZERO)
                : BigDecimal.ZERO;
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT i.id, i.kind, i.\"impairmentDate\","
                + " i.\"carryingBefore\", i.\"recoverableAmount\", i.amount, i.\"carryingAfter\","
                + " i.\"remainingLifeMonths\", i.reason, i.\"journalEntryId\", e.\"entryNumber\", i.\"createdAt\""
                + " FROM \"AssetImpairment\" i LEFT JOIN \"JournalEntry\" e ON e.id = i.\"journalEntryId\" WHERE"
                + " i.\"organizationId\" = ? AND i.\"assetId\" = ? ORDER BY i.\"createdAt\" DESC")
                .params(TenantContext.organizationId(), assetId));
        for (Map<String, Object> r : rows) {
            for (String k : List.of("carryingBefore", "recoverableAmount", "amount", "carryingAfter")) {
                r.put(k, plain(SqlRows.dec(r, k)));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assetId", assetId);
        out.put("capitalised", capitalised);
        out.put("carryingAmount", plain(carrying));
        out.put("accumulatedImpairment", plain(accumulated));
        out.put("revaluationSurplus", plain(b.surplus()));
        out.put("maxReversal", plain(headroom));
        out.put("impairments", rows);
        return out;
    }

    /** Write the asset down to {@code recoverableAmount} (must be below the carrying amount). */
    @Transactional
    public Map<String, Object> impair(String assetId, ImpairmentInput in) {
        Asset asset = book.lock(assetId);
        LocalDate date = checked(asset, in, "recording an impairment");
        BigDecimal carrying = book.balances(assetId).bookValue();
        BigDecimal recoverable = book.round(in.recoverableAmount());
        if (recoverable.compareTo(carrying) >= 0) {
            throw ApiException.badRequest("Recoverable amount " + plain(recoverable) + " is not below the carrying"
                    + " amount " + plain(carrying) + "; there is no impairment");
        }
        return record(asset, "impairment", date, carrying, recoverable, carrying.subtract(recoverable), in);
    }

    /** Reverse (part of) earlier impairment losses when the recoverable amount has recovered. */
    @Transactional
    public Map<String, Object> reverse(String assetId, ImpairmentInput in) {
        Asset asset = book.lock(assetId);
        LocalDate date = checked(asset, in, "reversing an impairment");
        Balances b = book.balances(assetId);
        BigDecimal accumulated = b.impairment();
        if (accumulated.signum() <= 0) {
            throw ApiException.badRequest("Asset has no impairment loss to reverse");
        }
        BigDecimal carrying = b.bookValue();
        BigDecimal recoverable = book.round(in.recoverableAmount());
        if (recoverable.compareTo(carrying) <= 0) {
            throw ApiException.badRequest("Recoverable amount " + plain(recoverable) + " does not exceed the carrying"
                    + " amount " + plain(carrying) + "; there is nothing to reverse");
        }
        BigDecimal cap = accumulated.min(depreciation.withoutImpairment(asset).subtract(carrying));
        if (cap.signum() <= 0) {
            throw ApiException.badRequest("The carrying amount already equals what it would be without impairment");
        }
        BigDecimal amount = recoverable.subtract(carrying).min(cap);
        return record(asset, "reversal", date, carrying, recoverable, amount, in);
    }

    // ------------------------------------------------------------------ internals

    /** The business date of the event, after the state checks (capitalised, not disposed, depreciation posted). */
    private LocalDate checked(Asset asset, ImpairmentInput in, String what) {
        if (asset.getStatus() == AssetStatus.DISPOSED) {
            throw ApiException.badRequest("A disposed asset cannot be impaired");
        }
        if (!Boolean.TRUE.equals(asset.getCapitalised())) {
            throw ApiException.badRequest(AssetDepreciationService.NOT_CAPITALISED.replace("before depreciating it",
                    "before " + what));
        }
        LocalDate date = book.requestDate(in.date());
        if (date.isAfter(book.today())) {
            throw ApiException.badRequest("date cannot be in the future");
        }
        depreciation.requireUpToDate(asset, AssetLedgerService.settledThrough(date), what);
        return date;
    }

    private Map<String, Object> record(Asset asset, String kind, LocalDate date, BigDecimal carrying,
            BigDecimal recoverable, BigDecimal amount, ImpairmentInput in) {
        String org = TenantContext.organizationId();
        Balances b = book.balances(asset.getId());
        int life = AssetDepreciationService.lifeMonths(asset, depreciation.category(asset));
        int remaining = Math.max(1, life - b.months());
        boolean impairment = "impairment".equals(kind);
        BigDecimal after = impairment ? carrying.subtract(amount) : carrying.add(amount);
        String id = UUID.randomUUID().toString();
        String loss = book.impairmentLossAccount();
        String accum = book.impairmentAccount();
        String code = asset.getAssetCode();
        Map<String, Object> dims = AssetLedgerService.dims(asset);
        List<Line> lines = new ArrayList<>();
        BigDecimal surplusDelta;
        BigDecimal profitDelta;
        if (impairment) {
            // IAS 36.61: a revalued asset's loss first uses its own surplus.
            BigDecimal fromSurplus = amount.min(b.surplus().max(BigDecimal.ZERO));
            BigDecimal toProfit = amount.subtract(fromSurplus);
            if (fromSurplus.signum() > 0) {
                lines.add(new Line(book.mapped("asset_revaluation_surplus"), plain(fromSurplus), null, null,
                        "Revaluation surplus used by impairment " + code, asset.getBranchId(), null, null));
            }
            if (toProfit.signum() > 0) {
                lines.add(new Line(loss, plain(toProfit), null, null, "Impairment loss " + code, asset.getBranchId(),
                        null, null));
            }
            lines.add(new Line(accum, null, plain(amount), null, "Accumulated impairment " + code, asset.getBranchId(),
                    null, dims));
            surplusDelta = fromSurplus.negate();
            profitDelta = toProfit;
        } else {
            // IAS 36.119: income up to the losses recognised in profit or loss, surplus beyond.
            BigDecimal toProfit = amount.min(b.lossInProfit().max(BigDecimal.ZERO));
            BigDecimal toSurplus = amount.subtract(toProfit);
            lines.add(new Line(accum, plain(amount), null, null, "Impairment reversed " + code, asset.getBranchId(),
                    null, dims));
            if (toProfit.signum() > 0) {
                lines.add(new Line(loss, null, plain(toProfit), null, "Reversal of impairment loss " + code,
                        asset.getBranchId(), null, null));
            }
            if (toSurplus.signum() > 0) {
                lines.add(new Line(book.mapped("asset_revaluation_surplus"), null, plain(toSurplus), null,
                        "Revaluation surplus restored " + code, asset.getBranchId(), null, null));
            }
            surplusDelta = toSurplus;
            profitDelta = toProfit.negate();
        }
        Instant at = posting.openDateOrToday(book.at(date));
        Map<String, Object> entry = posting.post(new PostingRequest("GEN", at,
                (impairment ? "Impairment " : "Impairment reversal ") + code, null, null, "asset_impairment",
                asset.getId(), null, "asset_impairment:" + id, asset.getBranchId(), null, null, lines));
        String jeId = (String) entry.get("id");
        book.write(asset.getId(), Movement.of(impairment ? "impairment" : "impairment_reversal", book.dateOf(at),
                "asset_impairment", id, jeId).impairment(impairment ? amount : amount.negate(), accum)
                .surplus(surplusDelta).lossInProfit(profitDelta).notes(in.reason()));
        jdbc.sql("INSERT INTO \"AssetImpairment\" (id, \"organizationId\", \"assetId\", kind, \"impairmentDate\","
                        + " \"carryingBefore\", \"recoverableAmount\", amount, \"carryingAfter\", \"remainingLifeMonths\","
                        + " \"depreciationCount\", reason, \"journalEntryId\", \"createdBy\") VALUES (?, ?, ?, ?, ?, ?, ?, ?,"
                        + " ?, ?, ?, ?, ?, ?)")
                .params(id, org, asset.getId(), kind, Timestamp.valueOf(date.atStartOfDay()), carrying, recoverable,
                        amount, after, remaining, b.months(), in.reason(), jeId, TenantContext.userId())
                .update();
        em.flush();
        book.sync(asset);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("assetId", asset.getId());
        out.put("kind", kind);
        out.put("carryingBefore", plain(carrying));
        out.put("recoverableAmount", plain(recoverable));
        out.put("amount", plain(amount));
        out.put("carryingAfter", plain(after));
        out.put("remainingLifeMonths", remaining);
        out.put("fromSurplus", plain(impairment ? surplusDelta.negate() : surplusDelta));
        out.put("journalEntryId", jeId);
        out.put("entryNumber", entry.get("entryNumber"));
        audit.recordInTx(AuditInput.of("AssetImpairment", id, "create", null, out));
        return out;
    }

    private Asset owned(String assetId) {
        Asset asset = em.createQuery("select a from Asset a where a.id = :id", Asset.class).setParameter("id", assetId)
                .getResultList().stream().findFirst().orElse(null);
        if (asset == null || !TenantContext.organizationId().equals(asset.getOrganizationId())) {
            throw ApiException.notFound("Asset " + assetId + " not found");
        }
        return asset;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
