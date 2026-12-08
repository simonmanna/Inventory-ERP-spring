package com.inventoryerp.fixedasset.application;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.fixedasset.application.AssetBookService.AccountBalance;
import com.inventoryerp.fixedasset.application.AssetBookService.Accounts;
import com.inventoryerp.fixedasset.application.AssetBookService.Balances;
import com.inventoryerp.fixedasset.application.AssetBookService.Movement;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetAcquisition;
import com.inventoryerp.fixedasset.domain.AssetDisposal;
import com.inventoryerp.fixedasset.domain.AssetRevaluation;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * The fixed-asset postings (ADR-S103; extends ACC-5): capitalisation, cost adjustment, revaluation (elimination
 * method, owner decision D4), disposal (proceeds to a bank / cash account or to the disposal clearing account the
 * buyer's invoice clears, decision D3) and their reversals. Each writes its journal entry and its ledger rows in the
 * same transaction, on the accounts the asset's balances actually sit on, so the register equals the GL. Callers lock
 * the asset first ({@link AssetBookService#lock}) and check its state.
 */
@Service
public class AssetLedgerService {

    private final EntityManager em;
    private final PostingService posting;
    private final AssetBookService book;
    private final AssetDepreciationService depreciation;

    public AssetLedgerService(EntityManager em, PostingService posting, AssetBookService book,
            AssetDepreciationService depreciation) {
        this.em = em;
        this.posting = posting;
        this.book = book;
        this.depreciation = depreciation;
    }

    // ------------------------------------------------------------------ cost

    /** Capitalised cost of an asset: the acquisition's capitalised cost, else purchase cost + freight + install + other. */
    public static BigDecimal capitalisedCost(Asset asset, AssetAcquisition acq) {
        if (acq != null && acq.getCapitalizedCost() != null && acq.getCapitalizedCost().signum() > 0) {
            return acq.getCapitalizedCost();
        }
        if (asset.getCapitalizedCost() != null && asset.getCapitalizedCost().signum() > 0) {
            return asset.getCapitalizedCost();
        }
        BigDecimal cost = nz(asset.getPurchaseCost());
        if (acq != null) {
            cost = cost.add(nz(acq.getFreight())).add(nz(acq.getInstallationCost())).add(nz(acq.getOtherCosts()));
        }
        return cost;
    }

    /**
     * The capitalised cost in base currency: an acquisition in a foreign currency states its costs in that currency
     * and converts at its {@code exchangeRate} (base units per unit).
     */
    BigDecimal baseCost(Asset asset, AssetAcquisition acq) {
        BigDecimal cost = capitalisedCost(asset, acq);
        if (acq != null && !book.isBaseCurrency(acq.getCurrencyId())) {
            if (acq.getExchangeRate() == null || acq.getExchangeRate().signum() <= 0) {
                throw ApiException.badRequest("exchangeRate is required for an acquisition in a foreign currency");
            }
            cost = cost.multiply(acq.getExchangeRate());
        }
        return book.round(cost);
    }

    /**
     * Capitalise the asset on its acquisition record: Dr the cost account / Cr asset clearing ({@code suspense}),
     * tagged with the vendor, which the supplier's bill clears (review 2026-11-15, P-8). With
     * {@code costAlreadyPosted} the bill already debited the asset account: the ledger row is written without a journal
     * entry. Nothing happens for a zero cost (the asset stays register-only).
     */
    void capitalise(Asset asset, AssetAcquisition acq) {
        BigDecimal cost = baseCost(asset, acq);
        if (cost.signum() <= 0) {
            return;
        }
        LocalDate date = acq.getAcquisitionDate() != null ? book.storedDate(acq.getAcquisitionDate()) : book.today();
        if (date.isAfter(book.today())) {
            throw ApiException.badRequest("acquisitionDate cannot be in the future");
        }
        Accounts acc = book.accounts(asset);
        boolean alreadyPosted = Boolean.TRUE.equals(acq.getCostAlreadyPosted());
        String jeId = null;
        LocalDate entryDate = date;
        if (!alreadyPosted) {
            Instant at = posting.openDateOrToday(book.at(date));
            jeId = clearingEntry(asset, acq, cost, at, "asset_acquisition:" + asset.getId(),
                    "Capitalisation " + asset.getAssetCode(), acc.cost());
            entryDate = book.dateOf(at);
        }
        book.write(asset.getId(), Movement.of("capitalisation", entryDate, "asset_acquisition", asset.getId(), jeId)
                .gross(cost, acc.cost()).notes(alreadyPosted ? "Cost already in the general ledger (supplier bill)"
                        : null));
        acq.setJournalEntryId(jeId);
        asset.setCapitalised(true);
        if (asset.getInServiceDate() == null) {
            asset.setInServiceDate(date);
        }
        em.flush();
        book.sync(asset);
    }

    /** Dr cost / Cr asset clearing (a negative amount reverses the sides); the entry id. */
    private String clearingEntry(Asset asset, AssetAcquisition acq, BigDecimal amount, Instant at, String key,
            String description, String costAccount) {
        String vendor = acq.getVendorId() != null ? acq.getVendorId() : asset.getSupplierId();
        String value = JsNumbers.dec(amount.abs());
        boolean increase = amount.signum() > 0;
        String clearing = book.mapped("suspense");
        String label = "Asset clearing" + (vendor != null ? " · awaiting the supplier's bill" : "");
        return id(posting.post(new PostingRequest("GEN", at, description, null, null, "asset_acquisition",
                asset.getId(), null, key, asset.getBranchId(), null, null, List.of(
                        new Line(costAccount, increase ? value : null, increase ? null : value, null,
                                "Asset " + asset.getAssetCode(), asset.getBranchId(), null, dims(asset)),
                        new Line(clearing, increase ? null : value, increase ? value : null, vendor, label,
                                asset.getBranchId(), null, null)))));
    }

    /** The cost the acquisition record has put on the books (its live capitalisation and cost adjustments). */
    BigDecimal acquisitionCost(String assetId) {
        return book.live(assetId, "asset_acquisition", assetId).stream()
                .map(r -> (BigDecimal) r.get("gross")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * An acquisition edited after capitalisation: the change of capitalised cost is a {@code cost_adjustment} (Dr/Cr
     * the cost account against asset clearing), applied prospectively by depreciation.
     */
    void adjustCost(Asset asset, AssetAcquisition acq) {
        List<Map<String, Object>> rows = book.live(asset.getId(), "asset_acquisition", asset.getId());
        if (rows.isEmpty()) {
            return;
        }
        BigDecimal diff = baseCost(asset, acq).subtract(acquisitionCost(asset.getId()));
        if (diff.signum() == 0) {
            return;
        }
        String costAccount = (String) rows.getFirst().get("costAccountId");
        String jeId = null;
        LocalDate date = book.today();
        if (!Boolean.TRUE.equals(acq.getCostAlreadyPosted())) {
            int n = book.entries(asset.getId()).stream().filter(r -> "cost_adjustment".equals(r.get("kind")))
                    .toList().size() + 1;
            Instant at = posting.openDateOrToday(book.at(date));
            jeId = clearingEntry(asset, acq, diff, at, "asset_acquisition:" + asset.getId() + ":adj:" + n,
                    "Cost adjustment " + asset.getAssetCode(), costAccount);
            date = book.dateOf(at);
        }
        book.write(asset.getId(), Movement.of("cost_adjustment", date, "asset_acquisition", asset.getId(), jeId)
                .gross(diff, costAccount).notes("Acquisition cost changed"));
        book.sync(asset);
    }

    /**
     * The acquisition record is removed: its capitalisation and cost adjustments are reversed. Refused once anything
     * else moved the asset's book value (depreciation, revaluation, impairment, disposal).
     */
    void removeCapitalisation(Asset asset) {
        List<Map<String, Object>> rows = book.live(asset.getId(), "asset_acquisition", asset.getId());
        if (rows.isEmpty()) {
            return;
        }
        boolean others = book.entries(asset.getId()).stream().anyMatch(r -> r.get("reversedAt") == null
                && !"reversal".equals(r.get("kind")) && !"asset_acquisition".equals(r.get("sourceType")));
        if (others) {
            throw ApiException.badRequest("The acquisition cannot be removed: the asset has depreciation, revaluation,"
                    + " impairment or disposal entries. Dispose of the asset instead.");
        }
        for (Map<String, Object> r : rows.reversed()) {
            String je = (String) r.get("journalEntryId");
            String rev = null;
            LocalDate date = book.today();
            if (je != null) {
                rev = id(posting.reverse(je, null, "Acquisition record removed"));
                date = book.entryDate(rev);
            }
            book.reverse((String) r.get("id"), date, rev, "Acquisition record removed");
        }
        asset.setCapitalised(book.has(asset.getId(), "capitalisation", "opening"));
        em.createQuery("delete from AssetDepreciation d where d.assetId = :id and d.isPosted = false")
                .setParameter("id", asset.getId()).executeUpdate();
        em.flush();
        book.sync(asset);
    }

    // ------------------------------------------------------------------ revaluation (elimination method)

    /** The last month settled before a movement dated {@code date}: its own month when it is the month's last day. */
    static YearMonth settledThrough(LocalDate date) {
        YearMonth m = YearMonth.from(date);
        return date.equals(m.atEndOfMonth()) ? m : m.minusMonths(1);
    }

    /**
     * Revalue a capitalised asset to {@code newValue} at {@code date} (IAS 16.31-40, elimination method): the
     * depreciation due before the date is posted first; accumulated depreciation and impairment are eliminated against
     * the gross carrying amount, which becomes the revalued amount; an increase is income up to the losses recognised
     * in profit or loss before (IAS 16.39) and surplus beyond; a decrease uses the asset's surplus first and is a loss
     * beyond (IAS 16.40). Later months depreciate the revalued amount over the remaining life. Returns the carrying
     * amount before the revaluation.
     */
    BigDecimal revalue(Asset asset, AssetRevaluation rev, BigDecimal newValue, LocalDate date) {
        YearMonth through = settledThrough(date);
        Balances before = book.balances(asset.getId());
        if (before.coveredThrough() != null && before.coveredThrough().isAfter(through)) {
            throw ApiException.badRequest("Depreciation is already posted through " + before.coveredThrough()
                    + ", after the revaluation date " + date + ". Reverse those months first.");
        }
        depreciation.catchUp(asset, through, "this revaluation");
        Balances b = book.balances(asset.getId());
        BigDecimal value = book.round(newValue);
        BigDecimal carrying = b.bookValue();
        BigDecimal diff = value.subtract(carrying);
        Accounts acc = book.accounts(asset);
        Instant at = posting.openDateOrToday(book.at(date));
        LocalDate entryDate = book.dateOf(at);
        String code = asset.getAssetCode();
        Lines lines = new Lines(asset);
        List<Movement> rows = new ArrayList<>();
        BigDecimal primaryCost = BigDecimal.ZERO;
        for (AccountBalance ab : book.byAccount(asset.getId())) {
            switch (ab.type()) {
                case "depreciation" -> {
                    lines.debit(ab.accountId(), ab.amount(), "Accumulated depreciation eliminated", true);
                    rows.add(row("revaluation", entryDate, "asset_revaluation", rev.getId(), null)
                            .depreciation(ab.amount().negate(), ab.accountId()));
                }
                case "impairment" -> {
                    lines.debit(ab.accountId(), ab.amount(), "Accumulated impairment eliminated", true);
                    rows.add(row("revaluation", entryDate, "asset_revaluation", rev.getId(), null)
                            .impairment(ab.amount().negate(), ab.accountId()));
                }
                default -> {
                    if (acc.cost().equals(ab.accountId())) {
                        primaryCost = ab.amount();
                    } else {
                        // moved to the asset's cost account
                        lines.credit(ab.accountId(), ab.amount(), "Asset cost moved", true);
                        rows.add(row("revaluation", entryDate, "asset_revaluation", rev.getId(), null)
                                .gross(ab.amount().negate(), ab.accountId()));
                    }
                }
            }
        }
        BigDecimal grossDelta = value.subtract(primaryCost);
        lines.debit(acc.cost(), grossDelta, diff.signum() >= 0 ? "Revaluation increase" : "Revaluation decrease",
                true);
        BigDecimal surplusDelta = BigDecimal.ZERO;
        BigDecimal lossDelta = BigDecimal.ZERO;
        if (diff.signum() > 0) {
            BigDecimal toProfit = diff.min(b.lossInProfit().max(BigDecimal.ZERO));
            BigDecimal toSurplus = diff.subtract(toProfit);
            lines.credit(book.mapped("asset_gain_loss"), toProfit, "Revaluation gain (reverses an earlier loss)", false);
            lines.credit(book.mapped("asset_revaluation_surplus"), toSurplus, "Revaluation surplus", false);
            surplusDelta = toSurplus;
            lossDelta = toProfit.negate();
        } else if (diff.signum() < 0) {
            BigDecimal decrease = diff.negate();
            BigDecimal fromSurplus = decrease.min(b.surplus().max(BigDecimal.ZERO));
            BigDecimal toLoss = decrease.subtract(fromSurplus);
            lines.debit(book.mapped("asset_revaluation_surplus"), fromSurplus, "Revaluation surplus released", false);
            lines.debit(book.mapped("asset_gain_loss"), toLoss, "Revaluation loss", false);
            surplusDelta = fromSurplus.negate();
            lossDelta = toLoss;
        }
        String jeId = lines.isEmpty() ? null : id(posting.post(new PostingRequest("GEN", at, "Revaluation " + code,
                null, null, "asset_revaluation", asset.getId(), null, "asset_revaluation:" + rev.getId(),
                asset.getBranchId(), null, null, lines.list())));
        rows.add(row("revaluation", entryDate, "asset_revaluation", rev.getId(), null).gross(grossDelta, acc.cost())
                .surplus(surplusDelta).lossInProfit(lossDelta).period(through.toString())
                .notes("Revalued to " + JsNumbers.dec(value)));
        rows.forEach(m -> book.write(asset.getId(), withJournal(m, jeId)));
        rev.setPreviousValue(carrying);
        rev.setNewValue(value);
        rev.setJournalEntryId(jeId);
        em.flush();
        book.sync(asset);
        return carrying;
    }

    /** Reverse a revaluation while it is the asset's latest movement. */
    void reverseRevaluation(Asset asset, AssetRevaluation rev) {
        List<Map<String, Object>> rows = book.live(asset.getId(), "asset_revaluation", rev.getId());
        requireLatest(asset.getId(), rows, "The revaluation");
        String reversal = null;
        LocalDate date = book.today();
        if (rev.getJournalEntryId() != null) {
            reversal = id(posting.reverse(rev.getJournalEntryId(), null, "Reversal of revaluation "
                    + asset.getAssetCode()));
            date = book.entryDate(reversal);
        }
        for (Map<String, Object> r : rows.reversed()) {
            book.reverse((String) r.get("id"), date, reversal, "Revaluation reversed");
        }
        rev.setReversedAt(Instant.now());
        rev.setReversedBy(TenantContext.userId());
        rev.setReversalEntryId(reversal);
        em.createQuery("delete from AssetDepreciation d where d.assetId = :id and d.isPosted = false")
                .setParameter("id", asset.getId()).executeUpdate();
        em.flush();
        book.sync(asset);
    }

    // ------------------------------------------------------------------ disposal

    /**
     * Derecognise the asset at {@code date} (IAS 16.67-72): the depreciation due before the disposal month is posted
     * first (month-end rule, D2), then every balance is cleared from the account it sits on, the proceeds are debited
     * to {@code proceedsAccount}, the difference is a gain or loss ({@code asset_gain_loss}) and the remaining
     * revaluation surplus moves to retained earnings (IAS 16.41). A register-only asset has no balances: its proceeds
     * are a gain. Stamps the disposal (carrying amount, gain / loss, entry) and the asset (disposed, value 0).
     */
    void dispose(Asset asset, AssetDisposal disposal, BigDecimal proceedsIn, String proceedsAccount, String buyerId,
            LocalDate date) {
        BigDecimal proceeds = book.round(nz(proceedsIn));
        String code = asset.getAssetCode();
        Lines lines = new Lines(asset);
        List<Movement> rows = new ArrayList<>();
        Instant at = posting.openDateOrToday(book.at(date));
        LocalDate entryDate = book.dateOf(at);
        BigDecimal carrying = BigDecimal.ZERO;
        if (Boolean.TRUE.equals(asset.getCapitalised())) {
            YearMonth month = YearMonth.from(date);
            Balances before = book.balances(asset.getId());
            if (before.coveredThrough() != null && !before.coveredThrough().isBefore(month)) {
                throw ApiException.badRequest("Depreciation is already posted for " + before.coveredThrough()
                        + ", on or after the disposal month " + month + ". Reverse those months first.");
            }
            depreciation.catchUp(asset, month.minusMonths(1), "this disposal");
            Balances b = book.balances(asset.getId());
            carrying = b.bookValue();
            for (AccountBalance ab : book.byAccount(asset.getId())) {
                switch (ab.type()) {
                    case "depreciation" -> {
                        lines.debit(ab.accountId(), ab.amount(), "Accumulated depreciation removed", true);
                        rows.add(row("disposal", entryDate, "asset_disposal", disposal.getId(), null)
                                .depreciation(ab.amount().negate(), ab.accountId()));
                    }
                    case "impairment" -> {
                        lines.debit(ab.accountId(), ab.amount(), "Accumulated impairment removed", true);
                        rows.add(row("disposal", entryDate, "asset_disposal", disposal.getId(), null)
                                .impairment(ab.amount().negate(), ab.accountId()));
                    }
                    default -> {
                        lines.credit(ab.accountId(), ab.amount(), "Asset cost removed", true);
                        rows.add(row("disposal", entryDate, "asset_disposal", disposal.getId(), null)
                                .gross(ab.amount().negate(), ab.accountId()));
                    }
                }
            }
            if (b.surplus().signum() > 0) {
                // IAS 16.41: the surplus is realised on derecognition and moves to retained earnings, not via profit.
                lines.debit(book.mapped("asset_revaluation_surplus"), b.surplus(), "Revaluation surplus realised",
                        false);
                lines.credit(book.mapped("retained_earnings"), b.surplus(), "Revaluation surplus realised", false);
            }
            Movement main = row("disposal", entryDate, "asset_disposal", disposal.getId(), null)
                    .surplus(b.surplus().negate()).lossInProfit(b.lossInProfit().negate())
                    .notes("Disposed: " + disposal.getDisposalMethod().value());
            rows.add(main);
        }
        BigDecimal gain = proceeds.subtract(carrying);
        if (proceeds.signum() > 0) {
            lines.add(new Line(proceedsAccount, JsNumbers.dec(proceeds), null, buyerId, "Disposal proceeds",
                    asset.getBranchId(), null, null));
        }
        if (gain.signum() > 0) {
            lines.credit(book.mapped("asset_gain_loss"), gain, "Gain on disposal", false);
        } else if (gain.signum() < 0) {
            lines.debit(book.mapped("asset_gain_loss"), gain.negate(), "Loss on disposal", false);
        }
        String jeId = lines.size() < 2 ? null : id(posting.post(new PostingRequest("GEN", at, "Disposal " + code, null,
                null, "asset_disposal", asset.getId(), null, "asset_disposal:" + disposal.getId(), asset.getBranchId(),
                null, null, lines.list())));
        rows.forEach(m -> book.write(asset.getId(), withJournal(m, jeId)));
        disposal.setBookValueAtDisposal(carrying);
        disposal.setGainLoss(gain);
        disposal.setJournalEntryId(jeId);
        disposal.setStatusBefore(asset.getStatus() == null ? null : asset.getStatus().value());
        asset.setStatus(AssetStatus.DISPOSED);
        asset.setCurrentValue(BigDecimal.ZERO);
        em.createQuery("delete from AssetDepreciation d where d.assetId = :id and d.isPosted = false")
                .setParameter("id", asset.getId()).executeUpdate();
        em.flush();
    }

    /** Reverse a disposal while it is the asset's latest movement: the asset comes back in its earlier status. */
    void reverseDisposal(Asset asset, AssetDisposal disposal) {
        List<Map<String, Object>> rows = book.live(asset.getId(), "asset_disposal", disposal.getId());
        if (!rows.isEmpty()) {
            requireLatest(asset.getId(), rows, "The disposal");
        }
        String reversal = null;
        LocalDate date = book.today();
        if (disposal.getJournalEntryId() != null) {
            reversal = id(posting.reverse(disposal.getJournalEntryId(), null, "Reversal of disposal "
                    + asset.getAssetCode()));
            date = book.entryDate(reversal);
        }
        for (Map<String, Object> r : rows.reversed()) {
            book.reverse((String) r.get("id"), date, reversal, "Disposal reversed");
        }
        disposal.setReversedAt(Instant.now());
        disposal.setReversedBy(TenantContext.userId());
        disposal.setReversalEntryId(reversal);
        AssetStatus back = disposal.getStatusBefore() == null ? AssetStatus.ACTIVE
                : DbEnum.fromValue(AssetStatus.class, disposal.getStatusBefore());
        asset.setStatus(back == AssetStatus.DISPOSED ? AssetStatus.ACTIVE : back);
        em.flush();
        book.sync(asset);
    }

    /** 400 unless {@code rows} hold the asset's latest live movement (nothing recorded after depends on them). */
    private void requireLatest(String assetId, List<Map<String, Object>> rows, String what) {
        Map<String, Object> latest = book.latest(assetId);
        if (latest != null && rows.stream().noneMatch(r -> r.get("id").equals(latest.get("id")))) {
            throw ApiException.badRequest(what + " cannot be reversed: a later "
                    + String.valueOf(latest.get("kind")).replace('_', ' ')
                    + " of this asset depends on it. Reverse that first.");
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Movement row(String kind, LocalDate date, String sourceType, String sourceId, String je) {
        return Movement.of(kind, date, sourceType, sourceId, je);
    }

    private static Movement withJournal(Movement m, String jeId) {
        return new Movement(m.kind(), m.date(), m.period(), m.gross(), m.depreciation(), m.impairment(), m.surplus(),
                m.lossInProfit(), m.months(), m.units(), m.costAccountId(), m.depreciationAccountId(),
                m.impairmentAccountId(), m.sourceType(), m.sourceId(), jeId, m.notes());
    }

    static Map<String, Object> dims(Asset asset) {
        return Map.of("assetId", asset.getId());
    }

    /** Journal lines of one asset posting; zero amounts are dropped and a negative amount changes side. */
    private static final class Lines {

        private final Asset asset;
        private final List<Line> list = new ArrayList<>();

        Lines(Asset asset) {
            this.asset = asset;
        }

        void debit(String account, BigDecimal amount, String label, boolean assetLine) {
            side(account, amount, label, assetLine, true);
        }

        void credit(String account, BigDecimal amount, String label, boolean assetLine) {
            side(account, amount, label, assetLine, false);
        }

        private void side(String account, BigDecimal amount, String label, boolean assetLine, boolean debit) {
            if (amount == null || amount.signum() == 0) {
                return;
            }
            boolean d = amount.signum() > 0 == debit;
            String v = JsNumbers.dec(amount.abs());
            list.add(new Line(account, d ? v : null, d ? null : v, null, label, asset.getBranchId(), null,
                    assetLine ? dims(asset) : null));
        }

        void add(Line line) {
            list.add(line);
        }

        boolean isEmpty() {
            return list.isEmpty();
        }

        int size() {
            return list.size();
        }

        List<Line> list() {
            return list;
        }
    }

    private static String id(Map<String, Object> entry) {
        return entry == null ? null : (String) entry.get("id");
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
