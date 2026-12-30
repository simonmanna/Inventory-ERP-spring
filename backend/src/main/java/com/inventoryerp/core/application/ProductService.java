package com.inventoryerp.core.application;

import com.inventoryerp.core.domain.Product;
import com.inventoryerp.core.domain.ProductCategory;
import com.inventoryerp.core.domain.ProductPackaging;
import com.inventoryerp.core.domain.ProductType;
import com.inventoryerp.core.domain.ProductUom;
import com.inventoryerp.core.domain.Tax;
import com.inventoryerp.core.domain.UnitOfMeasure;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BeverageMath;
import com.inventoryerp.kernel.crud.AfterCommit;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.files.FilesService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.persistence.DbEnum;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import com.inventoryerp.shared.web.PageQuery;
import com.inventoryerp.shared.web.PageResult;
import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Nulls;
import jakarta.persistence.criteria.Order;
import jakarta.persistence.criteria.Root;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Port of {@code product.service.ts}: include {@code category, uom, purchaseUom, salesUom, packagings,
 * tax}; beverage (digital-weight) config computed on write; inventory-tracking toggles normalized and
 * defaulted from org settings on create; packaging rows replaced on save; soft delete + restore;
 * barcode resolution and picker search.
 */
@Service
public class ProductService extends BaseCrudService<Product> {

    /** Fields that, when touched, require the beverage config to be (re)validated. */
    private static final List<String> BEVERAGE_FIELDS = List.of("measurementMethod", "containerVolumeMl",
            "emptyBottleWeightG", "actualEmptyWeightG", "fullBottleWeightG");

    /** Fields that, when touched, require the inventory-tracking config to be re-normalized. */
    private static final List<String> INVENTORY_CONFIG_FIELDS = List.of("batchTracking", "expiryTracking",
            "serialTracking", "pickingStrategy", "costingMethod");

    private static final Pattern UUID = Pattern.compile(
            "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})", Pattern.CASE_INSENSITIVE);

    /** One packaging row ({@code PackagingDto}). */
    public record Packaging(String id, String name, BigDecimal quantity, String barcode, Boolean isActive) {}

    /**
     * One extra unit the product is bought or sold in (ADR-S003): {@code factor} base units per 1 of it. Null
     * flags default to enabled; null prices mean "derive from the base price".
     */
    public record Unit(String uomId, BigDecimal factor, Boolean isPurchase, Boolean isSales, BigDecimal salePrice,
            BigDecimal purchasePrice, Boolean isActive) {}

    /** Prices saved with a product: those on the pricelists, and those of its variants. Null or empty: none. */
    public record Prices(List<ProductListPrices.ListPrice> lists, List<ProductVariantService.VariantPrice> variants) {

        static final Prices NONE = new Prices(null, null);
    }

    /** The members of a request that are not columns of the product. */
    private static final String[] PARTS = {"packagings", "units", "listPrices", "variantPrices"};

    private final AuditService audit;
    private final EventBus events;
    private final FilesService files;
    private final ObjectProvider<ProductCostingPolicy> costingPolicy;
    private final ObjectProvider<ProductStockGuard> stockGuard;
    private final ProductVariantService variants;
    private final ObjectProvider<ProductListPrices> listPrices;

    public ProductService(EntityManager em, AuditService audit, EventBus events, FilesService files,
            ObjectProvider<ProductCostingPolicy> costingPolicy, ObjectProvider<ProductStockGuard> stockGuard,
            ProductVariantService variants, ObjectProvider<ProductListPrices> listPrices) {
        super(em, Product.class);
        this.audit = audit;
        this.events = events;
        this.files = files;
        this.costingPolicy = costingPolicy;
        this.stockGuard = stockGuard;
        this.variants = variants;
        this.listPrices = listPrices;
    }

    @Override
    protected String entityName() {
        return "Product";
    }

    /** Sorted by {@code viewOrder}: products without a number come last whichever way, and equal ones go by name. */
    @Override
    protected List<Order> sorted(CriteriaBuilder cb, Root<Product> root, String field, boolean asc) {
        if (!"viewOrder".equals(field)) {
            return super.sorted(cb, root, field, asc);
        }
        return List.of(asc ? cb.asc(root.get(field), Nulls.LAST) : cb.desc(root.get(field), Nulls.LAST),
                cb.asc(root.get("name")), cb.asc(root.get("id")));
    }

    @Override
    protected List<String> searchFields() {
        return List.of("code", "sku", "name");
    }

    @Override
    protected List<Map<String, Object>> render(List<Product> rows) {
        List<Object> ids = ids(rows);
        Map<Object, List<Map<String, Object>>> packs = ids.isEmpty() ? Map.of() : groupBy(em.createQuery(
                        "select p from ProductPackaging p where p.productId in :ids", ProductPackaging.class)
                .setParameter("ids", ids).getResultList(), "productId");
        Map<Object, List<Map<String, Object>>> units = ids.isEmpty() ? Map.of() : groupBy(em.createQuery(
                        "select u from ProductUom u where u.productId in :ids order by u.factor", ProductUom.class)
                .setParameter("ids", ids).getResultList(), "productId");
        units.values().forEach(list -> list.forEach(u -> u.put("uom", one(em, UnitOfMeasure.class, u.get("uomId")))));
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Product p : rows) {
            Map<String, Object> m = EntityJson.of(p);
            m.put("category", one(em, ProductCategory.class, p.getCategoryId()));
            m.put("uom", one(em, UnitOfMeasure.class, p.getUomId()));
            m.put("purchaseUom", one(em, UnitOfMeasure.class, p.getPurchaseUomId()));
            m.put("salesUom", one(em, UnitOfMeasure.class, p.getSalesUomId()));
            m.put("packagings", packs.getOrDefault(p.getId(), List.of()));
            m.put("units", units.getOrDefault(p.getId(), List.of()));
            m.put("tax", one(em, Tax.class, p.getTaxId()));
            out.add(m);
        }
        return out;
    }

    /** Resolve a stored image value to a fresh signed download URL (bare UUID, signed path or absolute URL). */
    private String resolveImage(String image) {
        if (image == null || image.isEmpty()) {
            return null;
        }
        if (image.startsWith("http")) {
            return image;
        }
        Matcher m = UUID.matcher(image);
        if (!m.find()) {
            return image;
        }
        try {
            return (String) files.signDownload(m.group(1)).get("url");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code GET /products}: active products only, optional category/type filters, signed images. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(PageQuery query, String categoryId, String productType) {
        PageResult<Map<String, Object>> page = list(query, (cb, root, p) -> {
            p.add(cb.isTrue(root.get("isActive")));
            if (categoryId != null && !categoryId.isEmpty()) {
                p.add(cb.equal(root.get("categoryId"), categoryId));
            }
            if (productType != null && !productType.isEmpty()) {
                p.add(cb.equal(root.get("productType"), DbEnum.fromValue(ProductType.class, productType)));
            }
        });
        page.data().forEach(m -> m.put("image", resolveImage((String) m.get("image"))));
        return page;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        Map<String, Object> out = render(require(id));
        out.put("image", resolveImage((String) out.get("image")));
        return out;
    }

    /**
     * Create; {@code packagings} rows are written after the insert (so the response lists none). For the imports and the
     * sync, which look after their codes themselves: in a file one product may take over the code of a size or pack that
     * a later row retires.
     */
    @Transactional
    public Map<String, Object> create(Record dto, List<Packaging> packagings) {
        return insert(EntityPatch.data(dto, PARTS), packagings, null, Prices.NONE);
    }

    /** Create with the product's extra units ({@code units} null: derive from the legacy {@code uomConversion}). */
    @Transactional
    public Map<String, Object> create(Record dto, List<Packaging> packagings, List<Unit> units) {
        return create(dto, packagings, units, Prices.NONE);
    }

    /** Create with its prices: all of it, or nothing when one price is refused. */
    @Transactional
    public Map<String, Object> create(Record dto, List<Packaging> packagings, List<Unit> units, Prices prices) {
        Map<String, Object> data = EntityPatch.data(dto, PARTS);
        applyBarcode(data, null);
        return insert(data, packagings, units, prices);
    }

    private Map<String, Object> insert(Map<String, Object> given, List<Packaging> packagings, List<Unit> units,
            Prices prices) {
        Map<String, Object> data = applyBeverageComputation(given, null);
        applyCostingPolicy(data, null);
        applyOrgInventoryDefaults(data);
        applyInventoryConfig(data, null);
        Product row = EntityPatch.apply(newInstance(), data);
        Product saved = persist(row);
        syncUnits(saved, units, data);
        Map<String, Object> product = render(saved);
        if (packagings != null) {
            syncPackagings(row.getId(), packagings);
        }
        savePrices(row.getId(), prices);
        String orgId = TenantContext.organizationId();
        AfterCommit.run(() -> {
            events.publish(DomainEvents.PRODUCT_CREATED, Map.of("id", row.getId(), "organizationId", orgId));
            audit.record(AuditInput.of("Product", row.getId(), "create", null, product));
        });
        return product;
    }

    /** Update by an import or the sync (see {@link #create(Record, List)}). */
    @Transactional
    public Map<String, Object> update(String id, Record dto, List<Packaging> packagings) {
        return updateData(id, EntityPatch.data(dto, PARTS), packagings, null, Prices.NONE);
    }

    /** Update; a non-null {@code units} list replaces the product's extra units. */
    @Transactional
    public Map<String, Object> update(String id, Record dto, List<Packaging> packagings, List<Unit> units) {
        return update(id, dto, packagings, units, Prices.NONE);
    }

    /** Update with its prices: all of it, or nothing when one price is refused. */
    @Transactional
    public Map<String, Object> update(String id, Record dto, List<Packaging> packagings, List<Unit> units,
            Prices prices) {
        Map<String, Object> data = EntityPatch.data(dto, PARTS);
        applyBarcode(data, data.containsKey("barcode") ? require(id) : null);
        return updateData(id, data, packagings, units, prices);
    }

    /** Master-data fields a PLM engineering change order may set (ADR-S086). */
    public static final List<String> ENGINEERING_FIELDS = List.of("name", "description", "barcode", "weight", "volume",
            "image");

    /**
     * Apply the master-data part of a PLM engineering change order (ADR-S086): only {@link #ENGINEERING_FIELDS}, a
     * {@code null} clears the field (never the name). It runs the edit path of {@link #update} — its rules, the
     * {@code product.updated} event and the audit trail.
     */
    @Transactional
    public Map<String, Object> applyEngineeringChange(String id, Map<String, Object> changes) {
        Map<String, Object> data = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : changes.entrySet()) {
            if (!ENGINEERING_FIELDS.contains(e.getKey())) {
                throw ApiException.badRequest("Field " + e.getKey() + " cannot be changed by an engineering change.");
            }
            data.put(e.getKey(), e.getValue());
        }
        if (data.containsKey("name") && (data.get("name") == null || data.get("name").toString().isBlank())) {
            throw ApiException.badRequest("name should not be empty");
        }
        return updateData(id, data, null, null, Prices.NONE);
    }

    /** After the product and its units, because a price names one of them; in the same transaction. */
    private void savePrices(String productId, Prices prices) {
        em.flush();
        if (prices.variants() != null && !prices.variants().isEmpty()) {
            variants.savePrices(productId, prices.variants());
        }
        if (prices.lists() != null && !prices.lists().isEmpty()) {
            listPrices.getObject().save(productId, prices.lists());
        }
    }

    private Map<String, Object> updateData(String id, Map<String, Object> data, List<Packaging> packagings,
            List<Unit> units, Prices prices) {
        boolean beverageTouched = BEVERAGE_FIELDS.stream().anyMatch(data::containsKey);
        boolean inventoryTouched = INVENTORY_CONFIG_FIELDS.stream().anyMatch(data::containsKey);
        boolean costTouched = data.containsKey("costPrice");
        BigDecimal[] revalue = null;
        if (beverageTouched || inventoryTouched || costTouched) {
            Product existing = find(id);
            if (beverageTouched) {
                applyBeverageComputation(data, existing);
            }
            if (inventoryTouched) {
                applyCostingPolicy(data, existing);
                assertCostingMethodChangeAllowed(data, existing);
                applyInventoryConfig(data, existing);
                assertTrackingChangeAllowed(data, existing);
            }
            if (costTouched) {
                revalue = costPriceRevaluation(data, existing);
            }
        }
        Product row = require(id);
        assertBaseUnitChangeAllowed(row, data);
        if (revalue != null) {
            stockGuard.getObject().revalueStandardCostPrice(id, revalue[0], revalue[1]);
        }
        EntityPatch.apply(row, data);
        em.flush();
        syncUnits(row, units, data);
        Map<String, Object> product = findOne(id);
        if (packagings != null) {
            syncPackagings(id, packagings);
        }
        savePrices(id, prices);
        String orgId = TenantContext.organizationId();
        AfterCommit.run(() -> {
            events.publish(DomainEvents.PRODUCT_UPDATED, Map.of("id", id, "organizationId", orgId));
            audit.record(AuditInput.of("Product", id, "update", null, product));
        });
        return product;
    }

    /**
     * The code on the piece itself, as the scanner reads it: no blanks around it, nothing typed clears it. One code names
     * one thing in the company, so a code that another product (also a deleted or inactive one), size or pack carries is
     * refused by name, not by the database.
     */
    private void applyBarcode(Map<String, Object> data, Product existing) {
        if (!data.containsKey("barcode")) {
            return;
        }
        String code = data.get("barcode") == null ? "" : data.get("barcode").toString().trim();
        data.put("barcode", code.isEmpty() ? null : code);
        if (code.isEmpty() || existing != null && code.equals(existing.getBarcode())) {
            return;
        }
        String org = TenantContext.organizationId();
        @SuppressWarnings("unchecked")
        List<Object[]> owners = em.createNativeQuery("SELECT code, name, \"isActive\" FROM \"Product\""
                        + " WHERE \"organizationId\" = :org AND barcode = :code AND id <> :id"
                        + " UNION ALL SELECT p.code, p.name || ' (' || v.name || ')', v.\"isActive\" FROM \"ProductVariant\" v"
                        + " JOIN \"Product\" p ON p.id = v.\"productId\" WHERE v.\"organizationId\" = :org"
                        + " AND v.barcode = :code AND v.\"deletedAt\" IS NULL"
                        + " UNION ALL SELECT p.code, p.name || ' (' || k.name || ')', k.\"isActive\" FROM \"ProductPackaging\" k"
                        + " JOIN \"Product\" p ON p.id = k.\"productId\" WHERE k.\"organizationId\" = :org AND k.barcode = :code")
                .setParameter("org", org).setParameter("code", code)
                .setParameter("id", existing == null ? "" : existing.getId()).getResultList();
        if (!owners.isEmpty()) {
            Object[] o = owners.getFirst();
            throw ApiException.conflict("Barcode " + code + " is already used by product " + o[0] + " " + o[1]
                    + (Boolean.TRUE.equals(o[2]) ? "" : ", which is inactive"));
        }
    }

    @Override
    @Transactional
    public void remove(String id) {
        Product row = require(id);
        row.setDeletedAt(Instant.now());
        row.setIsActive(false);
        em.flush();
        String orgId = TenantContext.organizationId();
        AfterCommit.run(() -> {
            events.publish(DomainEvents.PRODUCT_DELETED, Map.of("id", id, "organizationId", orgId));
            audit.record(AuditInput.of("Product", id, "delete"));
        });
    }

    @Transactional
    public Map<String, Object> restore(String id) {
        Product row = withDeleted(em, () -> em.createQuery(
                        "select p from Product p where p.id = :id and p.deletedAt is not null", Product.class)
                .setParameter("id", id).getResultList().stream().findFirst().orElse(null));
        if (row == null) {
            throw ApiException.notFound("Deleted Product " + id + " not found");
        }
        row.setDeletedAt(null);
        row.setIsActive(true);
        em.flush();
        Map<String, Object> out = EntityJson.of(row);
        String orgId = TenantContext.organizationId();
        AfterCommit.run(() -> {
            events.publish("product.restored", Map.of("id", id, "organizationId", orgId));
            audit.record(AuditInput.of("Product", id, "restore"));
        });
        return out;
    }

    /**
     * Resolve a scanned barcode in the caller's organisation: the product's own barcode (qty 1) first, then an active
     * variant's barcode (qty 1, plus {@code variantId} and {@code variant} with its effective price — ADR-S058, Phase
     * I1c), then an active packaging barcode (qty = pack size). {@code null} when not found.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> resolveBarcode(String code) {
        if (code == null || code.isEmpty()) {
            return null;
        }
        String org = TenantContext.organizationId();
        Product product = em.createQuery("select p from Product p where p.organizationId = :org and p.barcode = :code"
                        + " and p.isActive = true", Product.class)
                .setParameter("org", org).setParameter("code", code).setMaxResults(1).getResultList().stream()
                .findFirst().orElse(null);
        if (product != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("productId", product.getId());
            out.put("product", withUom(product));
            out.put("quantity", 1);
            out.put("packaging", null);
            return out;
        }
        // ADR-S058 / Phase I1c: a variant's own barcode resolves to its product plus the variant (effective price).
        @SuppressWarnings("unchecked")
        List<Object[]> variant = em.createNativeQuery("SELECT v.id, v.name, v.\"productId\", "
                        + ProductVariantService.PRICE_SQL + " FROM \"ProductVariant\" v JOIN \"Product\" p"
                        + " ON p.id = v.\"productId\" WHERE v.\"organizationId\" = ? AND v.barcode = ? AND v.\"isActive\" = true"
                        + " AND v.\"deletedAt\" IS NULL AND p.\"isActive\" = true AND p.\"deletedAt\" IS NULL LIMIT 1")
                .setParameter(1, org).setParameter(2, code).getResultList();
        if (!variant.isEmpty()) {
            Object[] v = variant.getFirst();
            Product parent = em.find(Product.class, (String) v[2]);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("productId", parent.getId());
            out.put("product", withUom(parent));
            out.put("quantity", 1);
            out.put("packaging", null);
            out.put("variantId", v[0]);
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("id", v[0]);
            vm.put("name", v[1]);
            vm.put("displayName", parent.getName() + " (" + v[1] + ")");
            vm.put("salesPrice", v[3] == null ? null : jsNumber((java.math.BigDecimal) v[3]));
            out.put("variant", vm);
            return out;
        }
        ProductPackaging pack = em.createQuery("select p from ProductPackaging p where p.organizationId = :org"
                        + " and p.barcode = :code and p.isActive = true", ProductPackaging.class)
                .setParameter("org", org).setParameter("code", code).setMaxResults(1).getResultList().stream()
                .findFirst().orElse(null);
        if (pack != null) {
            Number qty = jsNumber(pack.getQuantity());
            Map<String, Object> packaging = new LinkedHashMap<>();
            packaging.put("id", pack.getId());
            packaging.put("name", pack.getName());
            packaging.put("quantity", qty);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("productId", pack.getProductId());
            out.put("product", withUom(em.find(Product.class, pack.getProductId())));
            out.put("quantity", qty);
            out.put("packaging", packaging);
            return out;
        }
        return null;
    }

    /** Picker search: active products by name/code/sku, name order, narrow select. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> search(String q, int pageSize) {
        StringBuilder jpql = new StringBuilder("select p from Product p where p.organizationId = :org and p.isActive = true");
        if (q != null && !q.isEmpty()) {
            jpql.append(" and (lower(p.name) like :q escape '\\' or lower(p.code) like :q escape '\\'"
                    + " or lower(p.sku) like :q escape '\\')");
        }
        jpql.append(" order by p.viewOrder asc nulls last, p.name asc");
        var query = em.createQuery(jpql.toString(), Product.class).setParameter("org", TenantContext.organizationId());
        if (q != null && !q.isEmpty()) {
            query.setParameter("q", "%" + escapeLike(q.toLowerCase()) + "%");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Product p : query.setMaxResults(pageSize).getResultList()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("code", p.getCode());
            m.put("name", p.getName());
            m.put("salesPrice", p.getSalesPrice());
            m.put("productType", p.getProductType());
            m.put("station", p.getStation());
            m.put("categoryId", p.getCategoryId());
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ rules

    private Map<String, Object> withUom(Product p) {
        Map<String, Object> m = EntityJson.of(p);
        m.put("uom", one(em, UnitOfMeasure.class, p.getUomId()));
        return m;
    }

    /**
     * Compute + validate the digital-weight config (liquidWeightG, conversionFactorMlPerG); clear them when a
     * product is switched away from digital_weight. Partial edits merge with the existing row.
     */
    private static Map<String, Object> applyBeverageComputation(Map<String, Object> data, Product existing) {
        Object methodValue = data.get("measurementMethod") != null ? data.get("measurementMethod")
                : existing != null && existing.getMeasurementMethod() != null ? existing.getMeasurementMethod().value()
                : "count";
        String method = methodValue instanceof DbEnum e ? e.value() : String.valueOf(methodValue);
        if (!"digital_weight".equals(method)) {
            Object m = data.get("measurementMethod");
            if (m != null && !"digital_weight".equals(m instanceof DbEnum e ? e.value() : String.valueOf(m))) {
                data.put("liquidWeightG", null);
                data.put("conversionFactorMlPerG", null);
            }
            return data;
        }
        BeverageMath.BottleConfig cfg = BeverageMath.computeBottleConfig(new BeverageMath.BottleInput(
                pick(data, "containerVolumeMl", existing == null ? null : existing.getContainerVolumeMl()),
                pick(data, "emptyBottleWeightG", existing == null ? null : existing.getEmptyBottleWeightG()),
                pick(data, "actualEmptyWeightG", existing == null ? null : existing.getActualEmptyWeightG()),
                pick(data, "fullBottleWeightG", existing == null ? null : existing.getFullBottleWeightG())));
        data.put("liquidWeightG", cfg.liquidWeightG());
        data.put("conversionFactorMlPerG", cfg.conversionFactorMlPerG());
        return data;
    }

    /** {@code pick(a, b) = a !== undefined ? a : b} (an explicit null wins). */
    private static Object pick(Map<String, Object> data, String key, Object fallback) {
        return data.containsKey(key) ? data.get(key) : fallback;
    }

    /**
     * Normalize the inventory-tracking toggles: expiry ⇒ batch; FIFO ⇒ batch; SPECIFIC ⇒ serial unless
     * batch/serial already on; SERIAL picking ⇒ serial. Partial edits merge with the existing row.
     */
    private static void applyInventoryConfig(Map<String, Object> data, Product existing) {
        Boolean batch = (Boolean) eff(data, "batchTracking", existing == null ? null : existing.getBatchTracking());
        Boolean expiry = (Boolean) eff(data, "expiryTracking", existing == null ? null : existing.getExpiryTracking());
        Boolean serial = (Boolean) eff(data, "serialTracking", existing == null ? null : existing.getSerialTracking());
        String costing = enumValue(eff(data, "costingMethod", existing == null ? null : existing.getCostingMethod()));
        String picking = enumValue(eff(data, "pickingStrategy", existing == null ? null : existing.getPickingStrategy()));

        if (Boolean.TRUE.equals(expiry)) {
            batch = true;
        }
        if ("FIFO".equals(costing)) {
            batch = true;
        }
        if ("SPECIFIC".equals(costing) && !Boolean.TRUE.equals(serial) && !Boolean.TRUE.equals(batch)) {
            serial = true;
        }
        if ("SERIAL".equals(picking)) {
            serial = true;
        }
        // Hardening R3 (P1-10): a serial unit keeps its own cost, which STANDARD costing (quants and lots at the
        // standard, revalued on a change) never moves. Refused when the request creates the combination; a legacy
        // product that already has both is listed by the data checks and left as it is.
        if ("STANDARD".equals(costing) && Boolean.TRUE.equals(serial)) {
            boolean wasStandard = existing != null && "STANDARD".equals(enumValue(existing.getCostingMethod()));
            boolean wasSerial = existing != null && Boolean.TRUE.equals(existing.getSerialTracking());
            if (!wasStandard) {
                throw ApiException.badRequest("Serial-tracked products cannot use STANDARD costing: each unit keeps its"
                        + " own cost (use SPECIFIC, AVCO or FIFO)");
            }
            if (!wasSerial) {
                throw ApiException.badRequest("A STANDARD-costed product cannot become serial-tracked: each unit would"
                        + " keep its own cost; change its costing method first");
            }
        }
        if (batch != null) {
            data.put("batchTracking", batch);
        }
        if (serial != null) {
            data.put("serialTracking", serial);
        }
    }

    /**
     * ADR-S007: with an active inventory cost policy, AVCO / FIFO is the policy's choice, not the product's. Create
     * takes the policy method when none is sent and rejects the other interchangeable method; STANDARD (manufactured)
     * and SPECIFIC (serialised) stay selectable. Once stock has moved, AVCO ↔ FIFO changes only through a new policy
     * version (its activation re-costs the stock).
     */
    private void applyCostingPolicy(Map<String, Object> data, Product existing) {
        ProductCostingPolicy policy = costingPolicy.getIfAvailable();
        if (policy == null) {
            return;
        }
        String categoryId = (String) eff(data, "categoryId", existing == null ? null : existing.getCategoryId());
        String method = policy.methodFor(categoryId).orElse(null);
        if (method == null || !("AVCO".equals(method) || "FIFO".equals(method))) {
            return;
        }
        String requested = enumValue(data.get("costingMethod"));
        if (existing == null) {
            if (requested == null) {
                data.put("costingMethod", method);
            } else if (("AVCO".equals(requested) || "FIFO".equals(requested)) && !requested.equals(method)) {
                throw ApiException.badRequest("Costing method " + requested + " conflicts with the active inventory"
                        + " cost policy (" + method + "); change the policy instead of the product");
            }
            return;
        }
        String current = enumValue(existing.getCostingMethod());
        if (requested == null || requested.equals(current)) {
            return;
        }
        if (("AVCO".equals(requested) || "FIFO".equals(requested)) && !requested.equals(method)) {
            throw ApiException.badRequest("Costing method " + requested + " conflicts with the active inventory"
                    + " cost policy (" + method + "); change the policy instead of the product");
        }
        Number moved = (Number) em.createNativeQuery("SELECT count(*) FROM \"InventoryLedger\" WHERE \"productId\" = ?1"
                + " AND \"organizationId\" = ?2").setParameter(1, existing.getId())
                .setParameter(2, TenantContext.organizationId()).getSingleResult();
        if (moved.longValue() > 0) {
            throw ApiException.badRequest("The costing method of " + existing.getName() + " cannot be changed after"
                    + " stock has moved while an inventory cost policy is active; approve a new policy version instead");
        }
    }

    /**
     * The costing method decides what the stock on hand is worth, so it does not change on the product while any
     * location holds stock: the stock has to be re-costed through a cost policy (AVCO ↔ FIFO, ADR-S007) or a standard
     * cost with {@code convertMethod} (→ STANDARD, ADR-S008). Re-sending the current method is not a change.
     */
    private void assertCostingMethodChangeAllowed(Map<String, Object> data, Product existing) {
        ProductStockGuard guard = stockGuard.getIfAvailable();
        String requested = enumValue(data.get("costingMethod"));
        if (guard == null || existing == null || requested == null
                || requested.equals(enumValue(existing.getCostingMethod()))) {
            return;
        }
        String blocker = guard.lockForConfigChange(existing.getId());
        if ("stock".equals(blocker)) {
            throw ApiException.badRequest("The costing method of " + existing.getName() + " cannot be changed while it"
                    + " has stock on hand; re-cost the stock through a cost policy (/inventory/cost-policies) or a"
                    + " standard cost (/inventory/standard-costs) instead");
        }
        assertNoPendingStockWork(existing, "costing method", blocker);
    }

    /**
     * Blocker fix 2026-11-17 (B4, Nest deviation): batch, expiry and serial tracking decide how the stock on hand is
     * held (batch rows, serial units). Switching one with stock on hand leaves that stock without the batches or
     * serials the engine then requires, or strands batch and serial rows it no longer reads, so the change waits until
     * no location holds the product. Compared after {@link #applyInventoryConfig}, so implied flags count (expiry ⇒
     * batch, FIFO ⇒ batch). Re-sending the current value is not a change.
     */
    private void assertTrackingChangeAllowed(Map<String, Object> data, Product existing) {
        ProductStockGuard guard = stockGuard.getIfAvailable();
        if (guard == null || existing == null) {
            return;
        }
        List<String> changed = new ArrayList<>();
        if (flagChanged(data, "batchTracking", existing.getBatchTracking())) {
            changed.add("batch");
        }
        if (flagChanged(data, "expiryTracking", existing.getExpiryTracking())) {
            changed.add("expiry");
        }
        if (flagChanged(data, "serialTracking", existing.getSerialTracking())) {
            changed.add("serial");
        }
        if (changed.isEmpty()) {
            return;
        }
        String blocker = guard.lockForConfigChange(existing.getId());
        if ("stock".equals(blocker)) {
            throw ApiException.badRequest("The " + String.join(" / ", changed) + " tracking of " + existing.getName()
                    + " cannot be changed while it has stock on hand; issue or transfer the stock out first (or set"
                    + " it up on a new product)");
        }
        assertNoPendingStockWork(existing, String.join(" / ", changed) + " tracking", blocker);
    }

    /**
     * IPR C-8: open reservations or a sale whose stock posting is still pending would move stock under the old setup
     * after the change, so the change waits for them too.
     */
    private static void assertNoPendingStockWork(Product existing, String what, String blocker) {
        if ("reservations".equals(blocker)) {
            throw ApiException.badRequest("The " + what + " of " + existing.getName() + " cannot be changed while stock"
                    + " of it is reserved; release or fulfil the reservations first");
        }
        if ("pending_pos".equals(blocker)) {
            throw ApiException.badRequest("The " + what + " of " + existing.getName() + " cannot be changed while a POS"
                    + " sale of it is waiting for its stock posting; let the stock postings finish first");
        }
    }

    private static boolean flagChanged(Map<String, Object> data, String key, Boolean current) {
        return data.get(key) != null && Boolean.TRUE.equals(data.get(key)) != Boolean.TRUE.equals(current);
    }

    /**
     * A cost price change on a STANDARD product values its stock at the new price, so the stock on hand is revalued
     * (GL + stock ledger) in the same transaction. A product governed by an active standard cost takes its price from
     * that standard only. AVCO / FIFO / SPECIFIC products carry stock at their own layers (the cost price is only a
     * fallback): nothing to revalue. Returns {old, new} when a revaluation is due, else null.
     */
    private BigDecimal[] costPriceRevaluation(Map<String, Object> data, Product existing) {
        ProductStockGuard guard = stockGuard.getIfAvailable();
        if (guard == null || existing == null) {
            return null;
        }
        Object raw = data.get("costPrice");
        BigDecimal next = raw == null ? null : raw instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(raw));
        BigDecimal old = existing.getCostPrice();
        BigDecimal nextValue = next == null ? BigDecimal.ZERO : next;
        BigDecimal oldValue = old == null ? BigDecimal.ZERO : old;
        if (nextValue.compareTo(oldValue) == 0) {
            return null;
        }
        String method = enumValue(eff(data, "costingMethod", existing.getCostingMethod()));
        if (!"STANDARD".equals(method) || !"STANDARD".equals(enumValue(existing.getCostingMethod()))) {
            return null;
        }
        if (guard.standardGoverned(existing.getId())) {
            throw ApiException.badRequest("The cost price of " + existing.getName() + " is set by its active standard"
                    + " cost; change it through a new standard cost (/inventory/standard-costs)");
        }
        return guard.hasStockOnHand(existing.getId()) ? new BigDecimal[] {oldValue, nextValue} : null;
    }

    /** {@code data[k] !== undefined ? data[k] : existing?.[k]}. */
    private static Object eff(Map<String, Object> data, String key, Object fallback) {
        return data.containsKey(key) ? data.get(key) : fallback;
    }

    private static String enumValue(Object v) {
        return v == null ? null : v instanceof DbEnum e ? e.value() : String.valueOf(v);
    }

    /** Fill omitted inventory-config fields from org settings ({@code inventory.default*}); create only. */
    private void applyOrgInventoryDefaults(Map<String, Object> data) {
        String[][] fieldKeys = {
            {"costingMethod", "inventory.defaultCostingMethod"},
            {"pickingStrategy", "inventory.defaultPickingStrategy"},
            {"batchTracking", "inventory.defaultBatchTracking"},
            {"expiryTracking", "inventory.defaultExpiryTracking"},
            {"serialTracking", "inventory.defaultSerialTracking"},
        };
        List<String[]> missing = new ArrayList<>();
        for (String[] fk : fieldKeys) {
            if (!data.containsKey(fk[0])) {
                missing.add(fk);
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT key, value::text FROM \"Setting\" WHERE \"organizationId\" = ?1"
                        + " AND scope = 'organization' AND key IN (?2)")
                .setParameter(1, TenantContext.organizationId())
                .setParameter(2, missing.stream().map(fk -> fk[1]).toList())
                .getResultList();
        Map<String, Object> byKey = new HashMap<>();
        for (Object[] r : rows) {
            JsonNode node = EntityJson.tree((String) r[1]);
            byKey.put((String) r[0], node == null || node.isNull() ? null
                    : node.isBoolean() ? node.booleanValue() : node.isNumber() ? node.numberValue() : node.asString());
        }
        for (String[] fk : missing) {
            Object v = byKey.get(fk[1]);
            if (v != null) {
                data.put(fk[0], v);
            }
        }
    }

    /**
     * The stock ledger is kept in the base unit, so the base unit is frozen once stock has moved: changing it
     * would silently re-denominate every balance and historical movement (ADR-S003).
     */
    private void assertBaseUnitChangeAllowed(Product row, Map<String, Object> data) {
        if (!data.containsKey("uomId") || row.getUomId() == null || row.getUomId().equals(data.get("uomId"))) {
            return;
        }
        Number moved = (Number) em.createNativeQuery("SELECT count(*) FROM \"InventoryLedger\" WHERE \"productId\" = ?1"
                + " AND \"organizationId\" = ?2").setParameter(1, row.getId())
                .setParameter(2, TenantContext.organizationId()).getSingleResult();
        if (moved.longValue() > 0) {
            throw ApiException.badRequest("The base unit of " + row.getName() + " cannot be changed after stock has"
                    + " moved. Add the new unit as an extra unit with its conversion instead.");
        }
    }

    /**
     * Replace the product's extra units with {@code units}. When {@code units} is null but the legacy
     * {@code uomConversion} was sent with a purchase unit, keep that pair as the purchase unit's conversion so
     * older clients keep working.
     */
    private void syncUnits(Product product, List<Unit> units, Map<String, Object> data) {
        String orgId = TenantContext.organizationId();
        if (units == null) {
            Object conversion = data.get("uomConversion");
            String purchaseUom = product.getPurchaseUomId();
            if (conversion == null || purchaseUom == null || purchaseUom.equals(product.getUomId())) {
                return;
            }
            BigDecimal factor = new BigDecimal(conversion.toString());
            if (factor.signum() <= 0 || factor.compareTo(BigDecimal.ONE) == 0) {
                return;
            }
            ProductUom existing = em.createQuery("select u from ProductUom u where u.productId = :p and u.uomId = :u",
                            ProductUom.class).setParameter("p", product.getId()).setParameter("u", purchaseUom)
                    .getResultList().stream().findFirst().orElse(null);
            if (existing != null) {
                existing.setFactor(factor);
            } else {
                em.persist(newUnit(orgId, product.getId(), new Unit(purchaseUom, factor, true, false, null, null, true)));
            }
            em.flush();
            return;
        }
        Set<String> seen = new HashSet<>();
        for (Unit u : units) {
            UnitOfMeasure uom = u.uomId() == null ? null : em.createQuery(
                            "select u from UnitOfMeasure u where u.id = :id and u.deletedAt is null", UnitOfMeasure.class)
                    .setParameter("id", u.uomId()).getResultList().stream().findFirst().orElse(null);
            if (uom == null) {
                throw ApiException.badRequest("Unit of measure " + u.uomId() + " not found");
            }
            if (u.uomId().equals(product.getUomId())) {
                throw ApiException.badRequest("Unit " + uom.getCode() + " is the base unit of " + product.getName()
                        + "; extra units must differ from the base unit");
            }
            if (!seen.add(u.uomId())) {
                throw ApiException.badRequest("Unit " + uom.getCode() + " is listed more than once");
            }
            if (u.factor() == null || u.factor().signum() <= 0) {
                throw ApiException.badRequest("Conversion for unit " + uom.getCode() + " must be greater than 0");
            }
        }
        // Changed in place: deleting and writing them again would put every pack price into the price history on each save.
        Map<String, ProductUom> old = new LinkedHashMap<>();
        em.createQuery("select u from ProductUom u where u.productId = :pid and u.organizationId = :org", ProductUom.class)
                .setParameter("pid", product.getId()).setParameter("org", orgId).getResultList()
                .forEach(u -> old.put(u.getUomId(), u));
        for (Unit u : units) {
            ProductUom row = old.remove(u.uomId());
            if (row == null) {
                em.persist(newUnit(orgId, product.getId(), u));
            } else {
                apply(row, u);
            }
        }
        for (ProductUom gone : old.values()) {
            em.createNativeQuery("DELETE FROM \"ProductVariantUomPrice\" x USING \"ProductVariant\" v WHERE v.id ="
                            + " x.\"variantId\" AND v.\"productId\" = :pid AND x.\"organizationId\" = :org AND x.\"uomId\" = :uom")
                    .setParameter("pid", product.getId()).setParameter("org", orgId).setParameter("uom", gone.getUomId())
                    .executeUpdate();
            em.remove(gone);
        }
        em.flush();
    }

    private static ProductUom newUnit(String orgId, String productId, Unit u) {
        ProductUom row = new ProductUom();
        row.setOrganizationId(orgId);
        row.setProductId(productId);
        row.setUomId(u.uomId());
        apply(row, u);
        return row;
    }

    private static void apply(ProductUom row, Unit u) {
        row.setFactor(u.factor());
        row.setIsPurchase(u.isPurchase() == null || u.isPurchase());
        row.setIsSales(u.isSales() == null || u.isSales());
        row.setSalePrice(u.salePrice());
        row.setPurchasePrice(u.purchasePrice());
        row.setIsActive(u.isActive() == null || u.isActive());
    }

    /** Replace a product's packaging rows with the supplied set (delete-all + create). */
    private void syncPackagings(String productId, List<Packaging> rows) {
        String orgId = TenantContext.organizationId();
        em.createQuery("delete from ProductPackaging p where p.productId = :pid and p.organizationId = :org")
                .setParameter("pid", productId).setParameter("org", orgId).executeUpdate();
        for (Packaging r : rows) {
            ProductPackaging p = new ProductPackaging();
            p.setOrganizationId(orgId);
            p.setProductId(productId);
            p.setName(r.name());
            p.setQuantity(r.quantity());
            p.setBarcode(r.barcode() == null || r.barcode().isEmpty() ? null : r.barcode());
            p.setIsActive(r.isActive() == null || r.isActive());
            em.persist(p);
        }
        em.flush();
    }

    /** JS {@code Number(decimal)}: integral values as long, others as double. */
    private static Number jsNumber(BigDecimal v) {
        BigDecimal s = v.stripTrailingZeros();
        return s.scale() <= 0 ? (Number) s.longValueExact() : (Number) v.doubleValue();
    }
}
