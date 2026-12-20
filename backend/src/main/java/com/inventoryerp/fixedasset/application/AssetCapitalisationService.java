package com.inventoryerp.fixedasset.application;

import com.inventoryerp.fixedasset.domain.AcquisitionMethod;
import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetCategory;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Assets created by capitalising Construction in Progress (ADR-S074 §3). The caller (the projects module) owns the
 * journal entry (Dr the category's cost account / Cr CIP) and its own approval control ({@code project:post}); this
 * service writes the register: an {@code active}, {@code constructed} asset whose cost is the capitalised amount and
 * whose in-service date is where depreciation starts, and (ADR-S103) its ledger capitalisation once the entry is
 * posted ({@link #recordCapitalisation}). No acquisition record is written, so the acquisition GL posting of ACC-5
 * never runs for these assets. The expenses module asks {@link #isRegisterCostAccount} so that it does not post cost to
 * a fixed-asset account without an asset.
 */
@Service
@NamedInterface("capitalisation")
public class AssetCapitalisationService {

    /** One asset to create; {@code usefulLife} in months (the category default when null). */
    public record ConstructedAssetInput(String name, String categoryId, BigDecimal cost, Integer usefulLife,
            BigDecimal salvageValue, LocalDate inServiceDate, String branchId, String location, String description,
            String sourceReference) {}

    private final EntityManager em;
    private final EventBus events;
    private final SequenceService sequence;
    private final AssetService assets;
    private final AssetBookService book;

    public AssetCapitalisationService(EntityManager em, EventBus events, SequenceService sequence,
            AssetService assets, AssetBookService book) {
        this.em = em;
        this.events = events;
        this.sequence = sequence;
        this.assets = assets;
        this.book = book;
    }

    /**
     * ADR-S103: the GL account an asset of {@code categoryId} carries its cost on (the category's, else the
     * {@code fixed_asset_valuation} mapping). The capitalisation journal debits it.
     */
    @Transactional(readOnly = true)
    public String costAccount(String categoryId) {
        AssetCategory c = categoryId == null ? null : em.find(AssetCategory.class, categoryId);
        return book.accounts(c).cost();
    }

    /**
     * ADR-S103: whether {@code accountId} is an account the asset register carries cost on (the
     * {@code fixed_asset_valuation} mapping or a category's cost account). A cost posted there by another module
     * (an expense) would be in the GL without an asset behind it.
     */
    @Transactional(readOnly = true)
    public boolean isRegisterCostAccount(String accountId) {
        if (accountId == null) {
            return false;
        }
        if (accountId.equals(book.accountsForComparison(null).cost())) {
            return true;
        }
        return !em.createQuery("select c.id from AssetCategory c where c.assetAccountId = :a", String.class)
                .setParameter("a", accountId).setMaxResults(1).getResultList().isEmpty();
    }

    /** The asset clearing account ({@code suspense}) that an asset's capitalisation clears. */
    @Transactional(readOnly = true)
    public String clearingAccount() {
        return book.mapped("suspense");
    }

    /**
     * ADR-S103: the capital project's journal entry posted: the asset's ledger records its capitalisation (gross
     * {@code amount} on {@code costAccountId}) and the asset is capitalised.
     */
    @Transactional
    public void recordCapitalisation(String assetId, BigDecimal amount, String costAccountId, String journalEntryId,
            String capitalisationId) {
        Asset a = book.lock(assetId);
        LocalDate date = book.entryDate(journalEntryId);
        book.write(assetId, AssetBookService.Movement.of("capitalisation", date, "project_capitalisation",
                capitalisationId, journalEntryId).gross(amount, costAccountId).notes("Capital project"));
        a.setCapitalised(true);
        em.flush();
        book.sync(a);
    }

    /**
     * ADR-S103: what keeps a capitalisation from being reversed: {@code depreciation}, another movement kind
     * (revaluation, impairment, disposal ...), or null when the capitalisation is the asset's only movement.
     */
    @Transactional(readOnly = true)
    public String laterMovement(String assetId) {
        List<?> kinds = em.createNativeQuery("SELECT kind FROM \"AssetBookEntry\" WHERE \"assetId\" = ?1 AND"
                        + " \"reversedAt\" IS NULL AND kind NOT IN ('reversal', 'capitalisation') ORDER BY"
                        + " (kind = 'depreciation') DESC, \"createdAt\" LIMIT 1").setParameter(1, assetId)
                .getResultList();
        if (!kinds.isEmpty()) {
            return String.valueOf(kinds.getFirst());
        }
        return hasPostedDepreciation(assetId) ? "depreciation" : null;
    }

    /** Create the asset; returns the asset JSON with its category and {@code inServiceDate}. */
    @Transactional
    public Map<String, Object> createConstructed(ConstructedAssetInput in) {
        if (in.name() == null || in.name().isBlank()) {
            throw ApiException.badRequest("name should not be empty");
        }
        if (in.inServiceDate() == null) {
            throw ApiException.badRequest("inServiceDate should not be empty");
        }
        if (in.cost() == null || in.cost().signum() <= 0) {
            throw ApiException.badRequest("amount must be greater than 0");
        }
        AssetCategory category = in.categoryId() == null ? null : em.createQuery("select c from AssetCategory c where"
                + " c.id = :id", AssetCategory.class).setParameter("id", in.categoryId()).getResultList().stream()
                .findFirst().orElse(null);
        if (category == null) {
            throw ApiException.notFound("Asset category not found");
        }
        Integer life = in.usefulLife() != null ? in.usefulLife() : category.getDefaultUsefulLife();
        if (life == null || life <= 0) {
            throw ApiException.badRequest("usefulLife must be greater than 0");
        }
        BigDecimal cost = in.cost().setScale(2, RoundingMode.HALF_UP);
        BigDecimal salvage = in.salvageValue() == null ? BigDecimal.ZERO : in.salvageValue();
        if (salvage.signum() < 0 || salvage.compareTo(cost) >= 0) {
            throw ApiException.badRequest("salvageValue must be at least 0 and below the amount");
        }
        Asset a = new Asset();
        a.setOrganizationId(TenantContext.organizationId());
        a.setAssetCode(sequence.next("asset", "AST-", null));
        a.setName(in.name().trim());
        a.setDescription(in.description());
        a.setCategoryId(category.getId());
        a.setBranchId(in.branchId());
        a.setLocation(in.location());
        a.setPurchaseDate(in.inServiceDate().atStartOfDay(ZoneOffset.UTC).toInstant());
        a.setPurchaseCost(cost);
        a.setCapitalizedCost(cost);
        a.setCurrentValue(cost);
        a.setSalvageValue(salvage);
        a.setUsefulLife(life);
        a.setUsefulLifeUnit("months");
        a.setAcquisitionMethod(AcquisitionMethod.CONSTRUCTED);
        a.setStatus(AssetStatus.ACTIVE);
        a.setNotes(in.sourceReference());
        a.setCreatedBy(TenantContext.userId());
        em.persist(a);
        em.flush();
        em.createNativeQuery("UPDATE \"Asset\" SET \"inServiceDate\" = ?1 WHERE id = ?2")
                .setParameter(1, java.sql.Date.valueOf(in.inServiceDate())).setParameter(2, a.getId())
                .executeUpdate();
        em.refresh(a);
        events.publish("fixed_asset.created", Obj.of("id", a.getId(), "organizationId", a.getOrganizationId()));
        Map<String, Object> out = assets.withCategory(a);
        out.put("inServiceDate", in.inServiceDate().toString());
        return out;
    }

    /** True when the asset has at least one posted depreciation entry. */
    @Transactional(readOnly = true)
    public boolean hasPostedDepreciation(String assetId) {
        return em.createQuery("select count(d) from AssetDepreciation d where d.assetId = :id and d.isPosted = true",
                Long.class).setParameter("id", assetId).getSingleResult() > 0;
    }

    /** Undo {@link #createConstructed} without a reversal entry (see {@link #removeConstructed(String, String)}). */
    @Transactional
    public void removeConstructed(String assetId) {
        removeConstructed(assetId, null);
    }

    /**
     * Undo {@link #createConstructed}: refused once depreciation (or any later movement) is posted; the ledger's
     * capitalisation is reversed (dated as {@code reversalEntryId}), unposted depreciation entries are deleted and
     * the asset is soft-deleted.
     */
    @Transactional
    public void removeConstructed(String assetId, String reversalEntryId) {
        assets.require(assetId);
        // Lock before checking: a depreciation run (which locks the asset too) cannot post in between.
        Asset a = book.lock(assetId);
        String later = laterMovement(assetId);
        if (later != null) {
            throw ApiException.badRequest("depreciation".equals(later)
                    ? "Asset " + a.getAssetCode() + " already has posted depreciation; the capitalisation cannot be"
                            + " reversed"
                    : "Asset " + a.getAssetCode() + " already has a " + later.replace('_', ' ') + " recorded; the"
                            + " capitalisation cannot be reversed");
        }
        LocalDate date = reversalEntryId == null ? book.today() : book.entryDate(reversalEntryId);
        for (Map<String, Object> r : book.live(assetId, "project_capitalisation", null)) {
            book.reverse((String) r.get("id"), date, reversalEntryId, "Capitalisation reversed");
        }
        a.setCapitalised(false);
        em.flush();
        em.createQuery("delete from AssetDepreciation d where d.assetId = :id").setParameter("id", assetId)
                .executeUpdate();
        em.createNativeQuery("UPDATE \"Asset\" SET \"deletedAt\" = " + AssetService.NOW + ", \"updatedAt\" = "
                        + AssetService.NOW + " WHERE id = ?1 AND \"organizationId\" = ?2")
                .setParameter(1, assetId).setParameter(2, TenantContext.organizationId()).executeUpdate();
        events.publish("fixed_asset.deleted", Obj.of("id", assetId, "organizationId", TenantContext.organizationId()));
    }

    /** The in-service date of an asset (null for assets created before ADR-S074 or without one). */
    public LocalDate inServiceDate(String assetId) {
        List<?> rows = em.createNativeQuery("SELECT \"inServiceDate\" FROM \"Asset\" WHERE id = ?1")
                .setParameter(1, assetId).getResultList();
        Object v = rows.isEmpty() ? null : rows.getFirst();
        return v == null ? null : BusinessZone.date(v.toString());
    }
}
