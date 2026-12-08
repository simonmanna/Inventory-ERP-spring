package com.inventoryerp.fixedasset.application;

import com.inventoryerp.fixedasset.domain.AssetCategory;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Asset categories (port of {@code asset-category.service.ts}): generic CRUD with
 * {@code include: {parent: true, _count: {select: {assets: true}}}}, the root tree and a delete guarded by live assets.
 */
@Service
public class AssetCategoryService extends BaseCrudService<AssetCategory> {

    static final String NOW = "date_trunc('milliseconds', clock_timestamp())::timestamp(3)";

    private static final List<String> ACCOUNT_FIELDS = List.of("assetAccountId", "accumulatedDepreciationAccountId",
            "depreciationExpenseAccountId");

    private final AssetBookService book;

    public AssetCategoryService(EntityManager em, AssetBookService book) {
        super(em, AssetCategory.class);
        this.book = book;
    }

    /** ADR-S103: the GL accounts a category names must be active, postable accounts of the organization. */
    private void validateAccounts(AssetCategory row) {
        for (String f : ACCOUNT_FIELDS) {
            Object id = EntityPatch.get(row, f);
            if (id == null) {
                continue;
            }
            List<?> found = em.createNativeQuery("SELECT 1 FROM \"Account\" WHERE id = ?1 AND \"organizationId\" = ?2"
                    + " AND \"isActive\" = true AND \"isPostable\" = true").setParameter(1, id)
                    .setParameter(2, TenantContext.organizationId()).getResultList();
            if (found.isEmpty()) {
                throw ApiException.badRequest(f + " must be an active, postable account");
            }
        }
    }

    /** Create; the GL accounts it names are validated (ADR-S103). */
    @Override
    @Transactional
    public Map<String, Object> create(Record dto) {
        Map<String, Object> data = EntityPatch.data(dto);
        AssetCategory probe = new AssetCategory();
        for (String f : ACCOUNT_FIELDS) {
            if (data.get(f) != null) {
                EntityPatch.set(probe, f, data.get(f));
            }
        }
        validateAccounts(probe);
        return super.create(dto);
    }

    @Override
    protected String entityName() {
        return "AssetCategory";
    }

    @Override
    protected List<String> searchFields() {
        return List.of("name");
    }

    @Override
    protected List<Map<String, Object>> render(List<AssetCategory> rows) {
        Map<Object, Long> counts = countBy(em, "Asset", "categoryId", ids(rows));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AssetCategory c : rows) {
            Map<String, Object> m = EntityJson.of(c);
            m.put("parent", one(em, AssetCategory.class, c.getParentId()));
            m.put("_count", count(counts, c.getId()));
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> count(Map<Object, Long> counts, String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assets", counts.getOrDefault(id, 0L));
        return m;
    }

    /** Root categories (name asc) with their children; each carries {@code _count.assets}. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> findAll() {
        List<AssetCategory> roots = em.createQuery(
                        "select c from AssetCategory c where c.parentId is null order by c.name asc", AssetCategory.class)
                .getResultList();
        @SuppressWarnings("unchecked")
        List<AssetCategory> children = roots.isEmpty() ? List.of() : em.createNativeQuery(
                        "SELECT * FROM \"AssetCategory\" WHERE \"parentId\" IN (:ids) AND \"deletedAt\" IS NULL"
                                + " AND \"organizationId\" = :org", AssetCategory.class)
                .setParameter("ids", ids(roots)).setParameter("org", TenantContext.organizationId())
                .getResultList();
        List<Object> all = new ArrayList<>(ids(roots));
        all.addAll(ids(children));
        Map<Object, Long> counts = countBy(em, "Asset", "categoryId", all);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AssetCategory r : roots) {
            Map<String, Object> m = EntityJson.of(r);
            List<Map<String, Object>> kids = new ArrayList<>();
            for (AssetCategory c : children) {
                if (r.getId().equals(c.getParentId())) {
                    Map<String, Object> k = EntityJson.of(c);
                    k.put("_count", count(counts, c.getId()));
                    kids.add(k);
                }
            }
            m.put("children", kids);
            m.put("_count", count(counts, r.getId()));
            out.add(m);
        }
        return out;
    }

    /**
     * Patch (explicit nulls clear), 404 when missing. ADR-S103: the GL accounts it names are validated, and they cannot
     * change while assets of the category are on the books (their balances sit on the current accounts).
     */
    @Override
    @Transactional
    public Map<String, Object> update(String id, Record dto) {
        AssetCategory row = find(id);
        if (row == null) {
            throw ApiException.notFound("AssetCategory " + id + " not found");
        }
        AssetBookService.Accounts before = book.accountsForComparison(row);
        EntityPatch.apply(row, dto);
        if (row.getDecliningFactor() == null) {
            // R14: an explicit null would clear the NOT NULL declining-balance factor.
            throw ApiException.badRequest("decliningFactor must be a positive number");
        }
        validateAccounts(row);
        if (!book.accountsForComparison(row).equals(before)) {
            long onBooks = ((Number) em.createNativeQuery("SELECT count(*) FROM \"Asset\" WHERE \"organizationId\" = ?1"
                            + " AND \"categoryId\" = ?2 AND capitalised AND status <> 'disposed'")
                    .setParameter(1, TenantContext.organizationId()).setParameter(2, id).getSingleResult()).longValue();
            if (onBooks > 0) {
                throw ApiException.badRequest("The category's GL accounts cannot change while " + onBooks
                        + " of its assets are on the books");
            }
        }
        em.flush();
        return render(row);
    }

    /** Soft delete; refused (404, as in Nest) while live assets reference the category. */
    @Override
    @Transactional
    public void remove(String id) {
        long count = ((Number) em.createNativeQuery("SELECT count(*) FROM \"Asset\" WHERE \"organizationId\" = ?1"
                        + " AND \"categoryId\" = ?2 AND \"deletedAt\" IS NULL")
                .setParameter(1, TenantContext.organizationId())
                .setParameter(2, id)
                .getSingleResult()).longValue();
        if (count > 0) {
            throw ApiException.notFound("Cannot delete category with " + count + " assigned assets");
        }
        int res = em.createNativeQuery("UPDATE \"AssetCategory\" SET \"deletedAt\" = " + NOW + ", \"updatedAt\" = " + NOW
                        + " WHERE id = ?1 AND \"organizationId\" = ?2 AND \"deletedAt\" IS NULL")
                .setParameter(1, id)
                .setParameter(2, TenantContext.organizationId())
                .executeUpdate();
        if (res == 0) {
            throw ApiException.notFound("AssetCategory " + id + " not found");
        }
    }
}
