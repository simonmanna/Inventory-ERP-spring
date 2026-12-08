package com.inventoryerp.fixedasset.application;

import com.inventoryerp.fixedasset.domain.Asset;
import com.inventoryerp.fixedasset.domain.AssetAcquisition;
import com.inventoryerp.fixedasset.domain.AssetAssignment;
import com.inventoryerp.fixedasset.domain.AssetCheckInOut;
import com.inventoryerp.fixedasset.domain.AssetDisposal;
import com.inventoryerp.fixedasset.domain.AssetInspection;
import com.inventoryerp.fixedasset.domain.AssetInsurance;
import com.inventoryerp.fixedasset.domain.AssetMaintenance;
import com.inventoryerp.fixedasset.domain.AssetRepair;
import com.inventoryerp.fixedasset.domain.AssetRevaluation;
import com.inventoryerp.fixedasset.domain.AssetStatus;
import com.inventoryerp.fixedasset.domain.AssetTransfer;
import com.inventoryerp.fixedasset.domain.AssetWarranty;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.InvoiceService;
import com.inventoryerp.invoicing.application.InvoiceService.InvoiceInput;
import com.inventoryerp.invoicing.application.SourceRef;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The per-asset sub-records (ports of the acquisition, assignment, check-in/out, inspection, insurance, maintenance,
 * repair, warranty, revaluation, transfer and disposal services). Creates spread the DTO onto the row with
 * {@code assetId}; {@code PATCH} bodies are typed (ADR-S103; Nest took any {@code Partial<CreateXDto>}). Lists are not
 * asset-checked, exactly as in Nest.
 *
 * <p>ADR-S103: the acquisition capitalises the asset (and an edit adjusts its cost), revaluation and disposal post
 * through {@link AssetLedgerService} on the locked asset, both can be reversed, and a disposed asset is closed to every
 * other change. Maintenance and repairs keep Nest's status changes, which no longer affect depreciation (owner decision
 * D1); finishing a job returns the asset to {@code active} only from that job's status and when no other job is open.
 */
@Service
public class AssetRecordsService {

    private static final Set<String> OPEN_MAINTENANCE = Set.of("scheduled", "in_progress");
    private static final Set<String> OPEN_REPAIR = Set.of("pending", "in_progress");
    /** A maintenance job or repair that no longer holds the asset. */
    private static final Set<String> CLOSED_JOB = Set.of("completed", "cancelled");

    private final EntityManager em;
    private final JdbcClient jdbc;
    private final EventBus events;
    private final AssetService assets;
    private final AssetBookService book;
    private final AssetLedgerService ledger;
    private final AuditService audit;
    private final ObjectProvider<InvoiceService> invoices;

    public AssetRecordsService(EntityManager em, JdbcClient jdbc, EventBus events, AssetService assets,
            AssetBookService book, AssetLedgerService ledger, AuditService audit,
            ObjectProvider<InvoiceService> invoices) {
        this.em = em;
        this.jdbc = jdbc;
        this.events = events;
        this.assets = assets;
        this.book = book;
        this.ledger = ledger;
        this.audit = audit;
        this.invoices = invoices;
    }

    private <E> List<Map<String, Object>> byAsset(Class<E> type, String assetId, String orderBy) {
        return EntityJson.list(em.createQuery("select e from " + type.getSimpleName() + " e where e.assetId = :id"
                + " order by e." + orderBy + " desc", type).setParameter("id", assetId).getResultList());
    }

    private <E> E one(Class<E> type, String id) {
        List<E> rows = em.createQuery("select e from " + type.getSimpleName() + " e where e.id = :id", type)
                .setParameter("id", id).getResultList();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private <E> E insert(E row, String assetId, Record dto) {
        EntityPatch.apply(row, dto);
        EntityPatch.set(row, "assetId", assetId);
        em.persist(row);
        em.flush();
        em.refresh(row);
        return row;
    }

    private <E> E patch(E row, Record body) {
        EntityPatch.apply(row, body);
        em.flush();
        em.refresh(row);
        return row;
    }

    private static Instant dateOrNow(String raw) {
        return raw == null || raw.isEmpty() ? Instant.now() : EntityPatch.toInstant(raw);
    }

    /** The asset, 404 when missing, 400 when disposed. */
    private Asset open(String assetId) {
        Asset asset = assets.require(assetId);
        refuseDisposed(asset);
        return asset;
    }

    private static void refuseDisposed(Asset asset) {
        if (asset.getStatus() == AssetStatus.DISPOSED) {
            throw ApiException.badRequest("Asset " + asset.getAssetCode() + " is disposed");
        }
    }

    // ------------------------------------------------------------------ acquisition (1:1)

    @Transactional(readOnly = true)
    public Map<String, Object> findAcquisition(String assetId) {
        AssetAcquisition acq = acquisition(assetId);
        if (acq == null) {
            throw ApiException.notFound("Acquisition for asset " + assetId + " not found");
        }
        return EntityJson.of(acq);
    }

    private AssetAcquisition acquisition(String assetId) {
        List<AssetAcquisition> rows = em.createQuery("select a from AssetAcquisition a where a.assetId = :id",
                AssetAcquisition.class).setParameter("id", assetId).getResultList();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * Upsert. Creating the first acquisition record passes the {@code asset_acquisition} approval gate and
     * capitalises the asset (ADR-S103: Dr cost / Cr asset clearing, or no entry when {@code costAlreadyPosted}); an
     * edit after capitalisation posts the change of cost as a cost adjustment.
     */
    @Transactional
    public Map<String, Object> upsertAcquisition(String assetId, Record dto) {
        assets.require(assetId);
        Asset asset = book.lock(assetId);
        refuseDisposed(asset);
        AssetAcquisition existing = acquisition(assetId);
        Map<String, Object> data = EntityPatch.data(dto);
        if (existing == null) {
            if (Boolean.TRUE.equals(asset.getCapitalised())) {
                throw ApiException.badRequest("Asset " + asset.getAssetCode() + " is already capitalised (capital"
                        + " project or opening balance); an acquisition record cannot capitalise it again");
            }
            Map<String, Object> gate = assets.gate("asset_acquisition", assetId, Obj.of(
                    "assetCode", asset.getAssetCode(),
                    "assetName", asset.getName(),
                    "vendor", data.get("vendor"),
                    "invoiceId", data.get("invoiceId"),
                    "purchaseOrderId", data.get("purchaseOrderId"),
                    "capitalizedCost", AssetService.num((BigDecimal) data.get("capitalizedCost"))));
            if (AssetService.needsApproval(gate)) {
                throw ApiException.forbidden("Asset acquisition details require approval. Request ID: "
                        + gate.get("requestId") + ".");
            }
            AssetAcquisition row = insert(new AssetAcquisition(), assetId, dto);
            ledger.capitalise(asset, row);
            em.flush();
            em.refresh(row);
            return EntityJson.of(row);
        }
        boolean capitalisedHere = !book.live(assetId, "asset_acquisition", assetId).isEmpty();
        if (capitalisedHere && data.containsKey("costAlreadyPosted")
                && !java.util.Objects.equals(data.get("costAlreadyPosted"), existing.getCostAlreadyPosted())) {
            throw ApiException.badRequest("costAlreadyPosted cannot change once the asset is capitalised: remove the"
                    + " acquisition record and record it again");
        }
        EntityPatch.apply(existing, dto);
        em.flush();
        if (capitalisedHere) {
            ledger.adjustCost(asset, existing);
        } else if (!Boolean.TRUE.equals(asset.getCapitalised())) {
            ledger.capitalise(asset, existing);
        }
        em.flush();
        em.refresh(existing);
        return EntityJson.of(existing);
    }

    /**
     * Remove the acquisition record; its capitalisation and cost adjustments are reversed (refused once anything else
     * moved the asset's book value: dispose of it instead).
     */
    @Transactional
    public void removeAcquisition(String assetId) {
        if (assets.find(assetId) != null) {
            Asset asset = book.lock(assetId);
            refuseDisposed(asset);
            ledger.removeCapitalisation(asset);
        }
        em.createQuery("delete from AssetAcquisition a where a.assetId = :id").setParameter("id", assetId)
                .executeUpdate();
    }

    // ------------------------------------------------------------------ assignments

    @Transactional(readOnly = true)
    public List<Map<String, Object>> assignments(String assetId) {
        return byAsset(AssetAssignment.class, assetId, "assignedDate");
    }

    /** Record the assignment and stamp the holder on the asset; publishes {@code fixed_asset.assigned}. */
    @Transactional
    public Map<String, Object> assign(String assetId, Record dto) {
        Asset asset = open(assetId);
        Map<String, Object> data = EntityPatch.data(dto);
        AssetAssignment row = insert(new AssetAssignment(), assetId, dto);
        if (data.containsKey("assignedToId")) {
            asset.setAssignedToId((String) data.get("assignedToId"));
        }
        if (data.containsKey("assignedToType")) {
            EntityPatch.set(asset, "assignedToType", data.get("assignedToType"));
        }
        asset.setAssignmentDate(data.get("assignedDate") != null ? row.getAssignedDate() : Instant.now());
        em.flush();
        events.publish("fixed_asset.assigned", Obj.of(
                "organizationId", asset.getOrganizationId(),
                "assetId", assetId,
                "assignedToId", data.get("assignedToId") == null ? "" : data.get("assignedToId"),
                "assignedToType", data.get("assignedToType") == null ? "" : data.get("assignedToType")));
        return EntityJson.of(row);
    }

    @Transactional
    public Map<String, Object> returnAssignment(String id, String returnDate, String condition) {
        AssetAssignment row = one(AssetAssignment.class, id);
        if (row == null) {
            throw ApiException.notFound("Assignment " + id + " not found");
        }
        row.setReturnedDate(dateOrNow(returnDate));
        if (condition != null) {
            row.setConditionAfter(condition);
        }
        em.flush();
        em.refresh(row);
        return EntityJson.of(row);
    }

    // ------------------------------------------------------------------ check-in / out

    @Transactional(readOnly = true)
    public List<Map<String, Object>> checkInOuts(String assetId) {
        return byAsset(AssetCheckInOut.class, assetId, "checkoutDate");
    }

    @Transactional
    public Map<String, Object> checkOut(String assetId, Record dto) {
        open(assetId);
        return EntityJson.of(insert(new AssetCheckInOut(), assetId, dto));
    }

    @Transactional
    public Map<String, Object> checkIn(String id, String returnDate, String condition) {
        AssetCheckInOut row = one(AssetCheckInOut.class, id);
        if (row == null) {
            throw ApiException.notFound("CheckInOut " + id + " not found");
        }
        row.setReturnDate(dateOrNow(returnDate));
        if (condition != null) {
            row.setConditionAfter(condition);
        }
        row.setStatus("returned");
        em.flush();
        em.refresh(row);
        return EntityJson.of(row);
    }

    // ------------------------------------------------------------------ inspections

    @Transactional(readOnly = true)
    public List<Map<String, Object>> inspections(String assetId) {
        return byAsset(AssetInspection.class, assetId, "inspectionDate");
    }

    @Transactional
    public Map<String, Object> inspect(String assetId, Record dto) {
        assets.require(assetId);
        return EntityJson.of(insert(new AssetInspection(), assetId, dto));
    }

    // ------------------------------------------------------------------ insurance

    @Transactional(readOnly = true)
    public List<Map<String, Object>> insurance(String assetId) {
        return byAsset(AssetInsurance.class, assetId, "renewalDate");
    }

    @Transactional
    public Map<String, Object> insure(String assetId, Record dto) {
        assets.require(assetId);
        return EntityJson.of(insert(new AssetInsurance(), assetId, dto));
    }

    @Transactional
    public Map<String, Object> updateInsurance(String id, Record body) {
        AssetInsurance row = one(AssetInsurance.class, id);
        if (row == null) {
            throw ApiException.notFound("Insurance " + id + " not found");
        }
        return EntityJson.of(patch(row, body));
    }

    // ------------------------------------------------------------------ maintenance

    @Transactional(readOnly = true)
    public List<Map<String, Object>> maintenance(String assetId) {
        return byAsset(AssetMaintenance.class, assetId, "scheduledDate");
    }

    /** A scheduled or in-progress job puts the asset {@code under_maintenance} (it keeps depreciating, D1). */
    @Transactional
    public Map<String, Object> scheduleMaintenance(String assetId, Record dto) {
        Asset asset = open(assetId);
        AssetMaintenance row = insert(new AssetMaintenance(), assetId, dto);
        if (OPEN_MAINTENANCE.contains(row.getStatus())) {
            asset.setStatus(AssetStatus.UNDER_MAINTENANCE);
            em.flush();
        }
        return EntityJson.of(row);
    }

    /**
     * Completing the last open job returns an asset that is {@code under_maintenance} to {@code active}; so does
     * cancelling it (ADR-S103: Nest handled only {@code completed}, so a cancelled job left the asset under maintenance).
     */
    @Transactional
    public Map<String, Object> updateMaintenance(String id, Record body) {
        AssetMaintenance row = one(AssetMaintenance.class, id);
        if (row == null) {
            throw ApiException.notFound("Maintenance " + id + " not found");
        }
        patch(row, body);
        if (row.getStatus() != null && CLOSED_JOB.contains(row.getStatus())) {
            long open = em.createQuery("select count(m) from AssetMaintenance m where m.assetId = :a and m.id <> :id"
                    + " and m.status in :open", Long.class).setParameter("a", row.getAssetId())
                    .setParameter("id", id).setParameter("open", OPEN_MAINTENANCE).getSingleResult();
            backToActive(row.getAssetId(), AssetStatus.UNDER_MAINTENANCE, open);
        }
        return EntityJson.of(row);
    }

    /** Open jobs whose next maintenance falls within 30 days (or is overdue), soonest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> dueMaintenance() {
        List<AssetMaintenance> rows = em.createQuery("select m from AssetMaintenance m join m.asset a where"
                        + " m.nextMaintenanceDate <= :to and m.status <> 'completed' and a.status <> :disposed"
                        + " and a.deletedAt is null order by m.nextMaintenanceDate asc", AssetMaintenance.class)
                .setParameter("to", Instant.now().plusSeconds(30L * 86400))
                .setParameter("disposed", AssetStatus.DISPOSED).getResultList();
        return assets.withAssetBrief(rows, false);
    }

    /** The asset back to {@code active} when it is still in {@code from} and no other job keeps it there. */
    private void backToActive(String assetId, AssetStatus from, long otherOpenJobs) {
        Asset a = assets.find(assetId);
        if (a == null) {
            throw ApiException.notFound("Asset " + assetId + " not found");
        }
        if (a.getStatus() == from && otherOpenJobs == 0) {
            a.setStatus(AssetStatus.ACTIVE);
            em.flush();
        }
    }

    // ------------------------------------------------------------------ repairs

    @Transactional(readOnly = true)
    public List<Map<String, Object>> repairs(String assetId) {
        return byAsset(AssetRepair.class, assetId, "breakdownDate");
    }

    /** A pending or in-progress repair puts the asset {@code in_repair} (it keeps depreciating, D1). */
    @Transactional
    public Map<String, Object> logRepair(String assetId, Record dto) {
        Asset asset = open(assetId);
        AssetRepair row = insert(new AssetRepair(), assetId, dto);
        if (OPEN_REPAIR.contains(row.getStatus())) {
            asset.setStatus(AssetStatus.IN_REPAIR);
            em.flush();
        }
        return EntityJson.of(row);
    }

    /** Completing (or cancelling) the last open repair returns an asset that is {@code in_repair} to {@code active}. */
    @Transactional
    public Map<String, Object> updateRepair(String id, Record body) {
        AssetRepair row = one(AssetRepair.class, id);
        if (row == null) {
            throw ApiException.notFound("Repair " + id + " not found");
        }
        patch(row, body);
        if (row.getStatus() != null && CLOSED_JOB.contains(row.getStatus())) {
            long open = em.createQuery("select count(r) from AssetRepair r where r.assetId = :a and r.id <> :id"
                    + " and r.status in :open", Long.class).setParameter("a", row.getAssetId())
                    .setParameter("id", id).setParameter("open", OPEN_REPAIR).getSingleResult();
            backToActive(row.getAssetId(), AssetStatus.IN_REPAIR, open);
        }
        return EntityJson.of(row);
    }

    // ------------------------------------------------------------------ warranties

    @Transactional(readOnly = true)
    public List<Map<String, Object>> warranties(String assetId) {
        return byAsset(AssetWarranty.class, assetId, "warrantyEnd");
    }

    @Transactional
    public Map<String, Object> addWarranty(String assetId, Record dto) {
        assets.require(assetId);
        return EntityJson.of(insert(new AssetWarranty(), assetId, dto));
    }

    @Transactional
    public Map<String, Object> updateWarranty(String id, Record body) {
        AssetWarranty row = one(AssetWarranty.class, id);
        if (row == null) {
            throw ApiException.notFound("Warranty " + id + " not found");
        }
        return EntityJson.of(patch(row, body));
    }

    /** Warranties ending between now and {@code days} ahead, soonest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> expiringWarranties(int days) {
        Instant now = Instant.now();
        List<AssetWarranty> rows = em.createQuery("select w from AssetWarranty w where w.warrantyEnd >= :now"
                        + " and w.warrantyEnd <= :to order by w.warrantyEnd asc", AssetWarranty.class)
                .setParameter("now", now).setParameter("to", now.plusMillis(days * 86_400_000L)).getResultList();
        return assets.withAssetBrief(rows, false);
    }

    // ------------------------------------------------------------------ revaluations

    @Transactional(readOnly = true)
    public List<Map<String, Object>> revaluations(String assetId) {
        return byAsset(AssetRevaluation.class, assetId, "revaluationDate");
    }

    /**
     * Behind the {@code asset_revaluation} gate (ADR-S103, elimination method D4): the depreciation due before the
     * date is posted, then the asset is carried at {@code newValue}. {@code previousValue} is the ledger's carrying
     * amount (the request's is ignored).
     */
    @Transactional
    public Map<String, Object> revalue(String assetId, Record dto) {
        assets.require(assetId);
        Asset asset = book.lock(assetId);
        if (asset.getStatus() == AssetStatus.DISPOSED) {
            throw ApiException.badRequest("A disposed asset cannot be revalued");
        }
        if (!Boolean.TRUE.equals(asset.getCapitalised())) {
            throw ApiException.badRequest(AssetDepreciationService.NOT_CAPITALISED.replace("before depreciating it",
                    "before revaluing it"));
        }
        Map<String, Object> data = EntityPatch.data(dto);
        BigDecimal newValue = (BigDecimal) data.get("newValue");
        if (newValue == null || newValue.signum() < 0) {
            throw ApiException.badRequest("newValue must not be less than 0");
        }
        LocalDate date = book.requestDate((String) data.get("revaluationDate"));
        if (date.isAfter(book.today())) {
            throw ApiException.badRequest("revaluationDate cannot be in the future");
        }
        BigDecimal carrying = book.balances(assetId).bookValue();
        Map<String, Object> gate = assets.gate("asset_revaluation", assetId, Obj.of(
                "assetCode", asset.getAssetCode(),
                "assetName", asset.getName(),
                "previousValue", AssetService.num(carrying),
                "newValue", AssetService.num(newValue),
                "reason", data.get("reason")));
        if (AssetService.needsApproval(gate)) {
            throw ApiException.forbidden("Asset revaluation requires approval. Request ID: " + gate.get("requestId")
                    + ".");
        }
        AssetRevaluation row = new AssetRevaluation();
        EntityPatch.apply(row, dto, "previousValue");
        row.setAssetId(assetId);
        row.setPreviousValue(carrying);
        if (row.getRevaluationDate() == null) {
            row.setRevaluationDate(Instant.now());
        }
        em.persist(row);
        em.flush();
        ledger.revalue(asset, row, newValue, date);
        em.flush();
        em.refresh(row);
        return EntityJson.of(row);
    }

    /** Reverse a revaluation while it is the asset's latest movement. */
    @Transactional
    public Map<String, Object> reverseRevaluation(String assetId, String id) {
        assets.require(assetId);
        Asset asset = book.lock(assetId);
        refuseDisposed(asset);
        AssetRevaluation row = one(AssetRevaluation.class, id);
        if (row == null || !assetId.equals(row.getAssetId())) {
            throw ApiException.notFound("Revaluation " + id + " not found");
        }
        if (row.getReversedAt() != null) {
            throw ApiException.badRequest("Revaluation " + id + " is already reversed");
        }
        Map<String, Object> before = EntityJson.of(row);
        ledger.reverseRevaluation(asset, row);
        em.flush();
        em.refresh(row);
        Map<String, Object> out = EntityJson.of(row);
        audit.recordInTx(AuditInput.of("AssetRevaluation", id, "cancel", before, out));
        return out;
    }

    // ------------------------------------------------------------------ transfers

    @Transactional(readOnly = true)
    public List<Map<String, Object>> transfers(String assetId) {
        return byAsset(AssetTransfer.class, assetId, "transferDate");
    }

    /** Behind the {@code asset_transfer} gate; moves location / branch / department / holder on the asset. */
    @Transactional
    public Map<String, Object> transfer(String assetId, Record dto) {
        Asset asset = open(assetId);
        Map<String, Object> data = EntityPatch.data(dto);
        Map<String, Object> gate = assets.gate("asset_transfer", assetId, Obj.of(
                "assetCode", asset.getAssetCode(),
                "assetName", asset.getName(),
                "fromLocation", data.get("fromLocation"),
                "toLocation", data.get("toLocation"),
                "toBranchId", data.get("toBranchId"),
                "reason", data.get("reason")));
        if (AssetService.needsApproval(gate)) {
            throw ApiException.forbidden("Asset transfer requires approval. Request ID: " + gate.get("requestId")
                    + ".");
        }
        AssetTransfer row = insert(new AssetTransfer(), assetId, dto);
        if (truthy(data.get("toLocation"))) {
            asset.setLocation((String) data.get("toLocation"));
        }
        if (truthy(data.get("toBranchId"))) {
            asset.setBranchId((String) data.get("toBranchId"));
        }
        if (truthy(data.get("toDepartment"))) {
            asset.setDepartment((String) data.get("toDepartment"));
        }
        if (truthy(data.get("toPersonId"))) {
            asset.setAssignedToId((String) data.get("toPersonId"));
        }
        em.flush();
        events.publish("fixed_asset.transferred", Obj.of(
                "organizationId", asset.getOrganizationId(),
                "assetId", assetId,
                "fromLocation", data.get("fromLocation") == null ? "" : data.get("fromLocation"),
                "toLocation", data.get("toLocation") == null ? "" : data.get("toLocation")));
        return EntityJson.of(row);
    }

    // ------------------------------------------------------------------ disposal (1:1 while live)

    private AssetDisposal liveDisposal(String assetId) {
        List<AssetDisposal> rows = em.createQuery("select d from AssetDisposal d where d.assetId = :id"
                + " and d.reversedAt is null", AssetDisposal.class).setParameter("id", assetId).getResultList();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** The live disposal record or {@code null} (Nest returns an empty 200 body). */
    @Transactional(readOnly = true)
    public Map<String, Object> disposal(String assetId) {
        AssetDisposal d = liveDisposal(assetId);
        return d == null ? null : EntityJson.of(d);
    }

    /**
     * Behind the {@code asset_disposal} gate (ADR-S103): the depreciation due before the disposal month is posted, the
     * asset is derecognised at its ledger carrying amount, and the proceeds go to a bank / cash account
     * ({@code proceedsMode: cash}, the default cash account when none is named) or to the disposal clearing account,
     * with a draft invoice for the buyer ({@code proceedsMode: invoice}, decision D3). The asset becomes
     * {@code disposed} with a zero current value.
     */
    @Transactional
    public Map<String, Object> dispose(String assetId, Record dto) {
        assets.require(assetId);
        Asset asset = book.lock(assetId);
        if (asset.getStatus() == AssetStatus.DISPOSED || liveDisposal(assetId) != null) {
            throw ApiException.notFound("Asset " + assetId + " already disposed");
        }
        Map<String, Object> data = EntityPatch.data(dto);
        BigDecimal value = (BigDecimal) data.get("disposalValue");
        if (value != null && value.signum() < 0) {
            throw ApiException.badRequest("disposalValue must not be less than 0");
        }
        BigDecimal proceeds = book.round(value == null ? BigDecimal.ZERO : value);
        String buyerId = (String) data.get("buyerId");
        String mode = (String) data.get("proceedsMode");
        if (mode == null) {
            mode = buyerId != null ? "invoice" : "cash";
        }
        String proceedsAccount = null;
        if ("invoice".equals(mode)) {
            if (buyerId == null) {
                throw ApiException.badRequest("buyerId is required when the buyer is invoiced");
            }
            if (proceeds.signum() <= 0) {
                throw ApiException.badRequest("disposalValue must be greater than 0 to invoice the buyer");
            }
            requireCustomer(buyerId);
            proceedsAccount = book.disposalClearingAccount();
        } else {
            if (buyerId != null) {
                throw ApiException.badRequest("buyerId is only used when the buyer is invoiced (proceedsMode: invoice)");
            }
            String named = (String) data.get("proceedsAccountId");
            if (named != null && !book.isCashAccount(named)) {
                throw ApiException.badRequest("proceedsAccountId must be a bank or cash account");
            }
            if (proceeds.signum() > 0) {
                proceedsAccount = named != null ? named : book.mapped("default_cash");
            }
        }
        LocalDate date = book.requestDate((String) data.get("disposalDate"));
        if (date.isAfter(book.today())) {
            throw ApiException.badRequest("disposalDate cannot be in the future");
        }
        if (asset.getInServiceDate() != null && date.isBefore(asset.getInServiceDate())
                && Boolean.TRUE.equals(asset.getCapitalised())) {
            throw ApiException.badRequest("disposalDate cannot be before the asset's in-service date ("
                    + asset.getInServiceDate() + ")");
        }
        BigDecimal carrying = Boolean.TRUE.equals(asset.getCapitalised()) ? book.balances(assetId).bookValue()
                : BigDecimal.ZERO;
        Map<String, Object> gate = assets.gate("asset_disposal", assetId, Obj.of(
                "assetCode", asset.getAssetCode(),
                "assetName", asset.getName(),
                "currentValue", AssetService.num(carrying),
                "disposalValue", AssetService.num(value),
                "disposalMethod", data.get("disposalMethod"),
                "reason", data.get("reason")));
        if (AssetService.needsApproval(gate)) {
            throw ApiException.forbidden("Asset disposal requires approval. Request ID: " + gate.get("requestId")
                    + ". Please have an authorized person approve it via the approvals endpoint.");
        }
        AssetDisposal row = new AssetDisposal();
        EntityPatch.apply(row, dto);
        row.setAssetId(assetId);
        row.setProceedsMode(mode);
        row.setProceedsAccountId("cash".equals(mode) ? proceedsAccount : null);
        if (row.getDisposalDate() == null) {
            row.setDisposalDate(Instant.now());
        }
        em.persist(row);
        em.flush();
        ledger.dispose(asset, row, proceeds, proceedsAccount, "invoice".equals(mode) ? buyerId : null, date);
        if ("invoice".equals(mode)) {
            row.setInvoiceId(buyerInvoice(asset, row, buyerId, proceeds, date));
        }
        em.flush();
        em.refresh(row);
        events.publish("fixed_asset.disposed", Obj.of(
                "organizationId", asset.getOrganizationId(),
                "assetId", assetId,
                "method", data.get("disposalMethod"),
                "value", value == null ? "0" : JsNumbers.toJsString(value.doubleValue())));
        return EntityJson.of(row);
    }

    /** Decision D3: a draft customer invoice for the buyer, its line on the disposal clearing account. */
    private String buyerInvoice(Asset asset, AssetDisposal row, String buyerId, BigDecimal proceeds, LocalDate date) {
        String label = "Disposal of asset " + asset.getAssetCode() + " · " + asset.getName();
        Map<String, Object> doc = invoices.getObject().create(new InvoiceInput(buyerId, date.toString(), null, null,
                null, null, null, null, null, null, null, null, "Asset " + asset.getAssetCode(), null, null,
                "Asset disposal " + asset.getAssetCode(), row.getNotes(), List.of(LineInput.of(null,
                        book.disposalClearingAccount(), label, BigDecimal.ONE, proceeds, BigDecimal.ZERO,
                        row.getTaxId(), null))), new SourceRef.AssetDisposal(row.getId()));
        return (String) doc.get("id");
    }

    private void requireCustomer(String partnerId) {
        Boolean customer = jdbc.sql("SELECT \"isCustomer\" FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(partnerId, TenantContext.organizationId()).query(Boolean.class)
                .optional().orElse(null);
        if (customer == null) {
            throw ApiException.badRequest("Buyer " + partnerId + " not found");
        }
        if (!customer) {
            throw ApiException.badRequest("The buyer must be a customer");
        }
    }

    /**
     * {@code POST /fixed-assets/:assetId/disposal/reverse}: undo a disposal (journal reversal + reversing ledger rows);
     * the buyer's invoice is cancelled with it (refused while a payment is applied to it) and the asset returns in the
     * status it had.
     */
    @Transactional
    public Map<String, Object> reverseDisposal(String assetId) {
        assets.require(assetId);
        Asset asset = book.lock(assetId);
        AssetDisposal row = liveDisposal(assetId);
        if (row == null) {
            throw ApiException.notFound("Disposal for asset " + assetId + " not found");
        }
        Map<String, Object> before = EntityJson.of(row);
        if (row.getInvoiceId() != null) {
            invoices.getObject().cancel(row.getInvoiceId());
        }
        ledger.reverseDisposal(asset, row);
        em.flush();
        em.refresh(row);
        Map<String, Object> out = EntityJson.of(row);
        audit.recordInTx(AuditInput.of("AssetDisposal", row.getId(), "cancel", before, out));
        return out;
    }

    private static boolean truthy(Object v) {
        return v != null && !(v instanceof String s && s.isEmpty());
    }
}
