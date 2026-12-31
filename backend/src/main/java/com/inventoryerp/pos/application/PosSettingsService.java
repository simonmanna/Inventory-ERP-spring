package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.NOW;
import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.core.domain.Product;
import com.inventoryerp.inventory.domain.StockItem;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.pos.domain.MenuItem;
import com.inventoryerp.shared.web.EntityJson;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * POS module config, payment accounts and barcode lookup (the settings / lookup half of {@code pos.service.ts}).
 */
@Service
public class PosSettingsService {

    private final JdbcClient jdbc;
    private final PricingPolicy pricing;
    private final ReceiptHeader receiptHeader;
    private final AuditService audit;
    private com.inventoryerp.core.application.UomConversionService uom;

    /** R-series: pack quantities in the sales unit (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setUom(com.inventoryerp.core.application.UomConversionService uom) {
        this.uom = uom;
    }

    public PosSettingsService(JdbcClient jdbc, PricingPolicy pricing, ReceiptHeader receiptHeader, AuditService audit) {
        this.audit = audit;
        this.jdbc = jdbc;
        this.pricing = pricing;
        this.receiptHeader = receiptHeader;
    }

    /** Finance accounts a POS tender may land in (cash, bank, mobile money + the card clearing account). */
    public List<Map<String, Object>> paymentAccounts() {
        String orgId = org();
        String clearing = jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key ="
                        + " 'card_clearing' AND \"deletedAt\" IS NULL LIMIT 1")
                .param(orgId).query(String.class).optional().orElse(null);
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql("SELECT a.id, a.code, a.name, c.key AS \"categoryKey\","
                + " CASE WHEN upper(a.\"currencyId\") <> (SELECT upper(o.\"currencyCode\") FROM \"Organization\" o WHERE"
                + " o.id = a.\"organizationId\") THEN upper(a.\"currencyId\") END AS \"otherCurrency\""
                + " FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ?"
                + " AND a.\"isActive\" = true AND a.\"deletedAt\" IS NULL AND c.key IN ('cash', 'petty_cash', 'bank',"
                + " 'mobile_money', 'current_asset') ORDER BY a.code ASC").param(orgId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : rows) {
            if ("current_asset".equals(a.get("categoryKey")) && !a.get("id").equals(clearing)) {
                continue;
            }
            Map<String, Object> row = Obj.of("id", a.get("id"), "code", a.get("code"), "name", a.get("name"),
                    "accountType", a.get("categoryKey"));
            if (a.get("otherCurrency") != null) {
                // ADR-S106: an account held in another currency says so; every other row is the one it was.
                row.put("currencyId", a.get("otherCurrency"));
            }
            out.add(row);
        }
        return out;
    }

    /**
     * Server-authoritative barcode / SKU lookup, at most 5 rows. R-series (docs/spec/pos-retail.md, deviation from Nest,
     * which ran an unescaped {@code ILIKE} with menu items first): exact, case-insensitive matches only, ranked product
     * SKU / barcode / code, then a variant's barcode or SKU, then a packaging (case) barcode, then an in-store scale label,
     * then menu items. Every row says how it matched ({@code match}).
     */
    public List<Map<String, Object>> findBySku(String sku) {
        String orgId = org();
        if (sku == null) {
            return legacyList(orgId);
        }
        String code = sku.trim();
        List<Map<String, Object>> out = new ArrayList<>();
        java.util.Set<Object> seen = new java.util.HashSet<>();
        // 1. the product's own codes
        for (Map<String, Object> p : SqlRows.list(Product.class, jdbc.sql("SELECT * FROM \"Product\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isActive\" = true AND (lower(sku) = lower(?)"
                + " OR lower(barcode) = lower(?) OR lower(code) = lower(?)) ORDER BY (lower(barcode) = lower(?)) DESC,"
                + " (lower(sku) = lower(?)) DESC, name ASC LIMIT 5").params(orgId, code, code, code, code, code))) {
            String match = code.equalsIgnoreCase(str(p.get("barcode"))) ? "barcode"
                    : code.equalsIgnoreCase(str(p.get("sku"))) ? "sku" : "code";
            addProduct(out, seen, p, match);
        }
        // 2. a variant's own barcode / SKU
        for (Map<String, Object> v : SqlRows.list(jdbc.sql("SELECT v.id, v.name, v.sku, v.barcode, v.\"productId\", "
                + com.inventoryerp.core.application.ProductVariantService.PRICE_SQL + " AS price FROM \"ProductVariant\" v"
                + " JOIN \"Product\" p ON p.id = v.\"productId\" WHERE v.\"organizationId\" = ? AND v.\"isActive\" = true"
                + " AND v.\"deletedAt\" IS NULL AND p.\"isActive\" = true AND p.\"deletedAt\" IS NULL"
                + " AND (lower(v.barcode) = lower(?) OR lower(v.sku) = lower(?)) ORDER BY v.name LIMIT 5")
                .params(orgId, code, code))) {
            Map<String, Object> p = product(orgId, str(v.get("productId")));
            if (p != null) {
                Map<String, Object> row = addProduct(out, null, p, "variant");
                row.put("variantId", v.get("id"));
                row.put("variant", Obj.of("id", v.get("id"), "name", v.get("name"), "sku", v.get("sku"), "barcode",
                        v.get("barcode"), "price", PosSql.js(v.get("price"))));
            }
        }
        // 3. a packaging (case / pack) barcode: quantity in the base unit, salesQuantity in the product's sales unit
        for (Map<String, Object> pk : SqlRows.list(jdbc.sql("SELECT id, name, quantity, \"productId\" FROM"
                + " \"ProductPackaging\" WHERE \"organizationId\" = ? AND \"isActive\" = true AND lower(barcode) = lower(?)"
                + " LIMIT 5").params(orgId, code))) {
            Map<String, Object> p = product(orgId, str(pk.get("productId")));
            if (p != null) {
                Map<String, Object> row = addProduct(out, null, p, "packaging");
                java.math.BigDecimal base = SqlRows.dec(pk, "quantity");
                row.put("packaging", Obj.of("id", pk.get("id"), "name", pk.get("name"), "quantity", PosSql.js(base),
                        "salesQuantity", PosSql.js(inSalesUnit(p, base))));
            }
        }
        // 4. an in-store scale label (EAN-13 with a weight or price), when the organisation enabled it
        if (out.isEmpty()) {
            Map<String, Object> scaled = scaleLabel(orgId, code);
            if (scaled != null) {
                out.add(scaled);
            }
        }
        // 5. menu items
        for (Map<String, Object> m : SqlRows.list(MenuItem.class, jdbc.sql("SELECT * FROM \"MenuItem\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isAvailable\" = true AND lower(code) = lower(?)"
                + " ORDER BY name LIMIT 5").params(orgId, code))) {
            Map<String, Object> r = new LinkedHashMap<>(m);
            r.put("kind", "menu_item");
            r.put("menuItemId", m.get("id"));
            r.put("sku", m.get("code"));
            r.put("salesPrice", m.get("basePrice"));
            r.put("match", "code");
            out.add(r);
        }
        return out.size() > 5 ? new ArrayList<>(out.subList(0, 5)) : out;
    }

    private Map<String, Object> addProduct(List<Map<String, Object>> out, java.util.Set<Object> seen,
            Map<String, Object> p, String match) {
        if (seen != null && !seen.add(p.get("id"))) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> r = new LinkedHashMap<>(p);
        r.put("stockItems", SqlRows.list(StockItem.class, jdbc.sql("SELECT * FROM \"StockItem\" WHERE \"productId\" = ?")
                .param(p.get("id"))));
        r.put("kind", "product");
        r.put("match", match);
        if (Boolean.TRUE.equals(p.get("batchTracking")) || Boolean.TRUE.equals(p.get("expiryTracking"))) {
            r.put("expiry", expiry(str(p.get("id"))));
        }
        out.add(r);
        return r;
    }

    private Map<String, Object> product(String orgId, String id) {
        return id == null ? null : SqlRows.one(Product.class, jdbc.sql("SELECT * FROM \"Product\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isActive\" = true").params(id, orgId));
    }

    /** On-hand lots of a batch-tracked product: nearest unexpired expiry, expired and sellable quantities. */
    private Map<String, Object> expiry(String productId) {
        Map<String, Object> row = SqlRows.one(jdbc.sql("SELECT min(\"expiryDate\") FILTER (WHERE \"expiryDate\" >= company_today())"
                + " AS nearest, coalesce(sum(quantity) FILTER (WHERE \"expiryDate\" < company_today()), 0) AS expired,"
                + " coalesce(sum(quantity) FILTER (WHERE \"expiryDate\" IS NULL OR \"expiryDate\" >= company_today()), 0)"
                + " AS sellable FROM \"InventoryBatch\" WHERE \"organizationId\" = ? AND \"productId\" = ?"
                + " AND \"isActive\" = true AND quantity > 0").params(org(), productId));
        return Obj.of("nearest", row == null ? null : row.get("nearest"), "expiredOnHand",
                row == null ? 0 : PosSql.js(row.get("expired")), "sellableOnHand", row == null ? 0 : PosSql.js(row.get("sellable")));
    }

    /** {@code base} (the product's base unit) in its sales unit; unchanged when there is no conversion. */
    private java.math.BigDecimal inSalesUnit(Map<String, Object> product, java.math.BigDecimal base) {
        String salesUom = str(product.get("salesUomId"));
        if (salesUom == null || uom == null || base == null) {
            return base;
        }
        try {
            java.math.BigDecimal f = uom.factorToBase(str(product.get("id")), salesUom);
            return f == null || f.signum() == 0 ? base
                    : base.divide(f, 6, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        } catch (RuntimeException e) {
            return base;
        }
    }

    /**
     * R-series: an in-store scale label {@code <prefix><item><value><check>} (13 digits by default: 2 + 5 + 5 + 1).
     * The item code matches the product's code, SKU or barcode (leading zeros ignored); the value is a weight in the
     * product's sales unit or a price, with {@code valueDecimals} implied decimals. A price label becomes a quantity at
     * the product's price (3 decimals).
     */
    Map<String, Object> scaleLabel(String orgId, String code) {
        RetailSettings.ScaleBarcode cfg = retail().scaleBarcode();
        if (!cfg.enabled() || !code.matches("\\d+")) {
            return null;
        }
        String prefix = cfg.prefixes().stream().filter(code::startsWith).findFirst().orElse(null);
        if (prefix == null || code.length() != prefix.length() + cfg.itemDigits() + cfg.valueDigits() + 1
                || !ean13CheckOk(code)) {
            return null;
        }
        String item = code.substring(prefix.length(), prefix.length() + cfg.itemDigits());
        String itemNoZeros = item.replaceFirst("^0+(?=.)", "");
        java.math.BigDecimal value = new java.math.BigDecimal(code.substring(prefix.length() + cfg.itemDigits(),
                prefix.length() + cfg.itemDigits() + cfg.valueDigits())).movePointLeft(cfg.valueDecimals());
        Map<String, Object> p = SqlRows.one(Product.class, jdbc.sql("SELECT * FROM \"Product\" WHERE \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL AND \"isActive\" = true AND (code IN (?, ?) OR sku IN (?, ?) OR barcode IN (?, ?))"
                + " ORDER BY name LIMIT 1").params(orgId, item, itemNoZeros, item, itemNoZeros, item, itemNoZeros));
        if (p == null || value.signum() <= 0) {
            return null;
        }
        List<Map<String, Object>> holder = new ArrayList<>();
        Map<String, Object> row = addProduct(holder, null, p, "scale");
        if ("price".equals(cfg.valueType())) {
            java.math.BigDecimal price = SqlRows.dec(p, "salesPrice");
            java.math.BigDecimal qty = price == null || price.signum() <= 0 ? java.math.BigDecimal.ONE
                    : value.divide(price, 3, java.math.RoundingMode.HALF_UP);
            row.put("scale", Obj.of("price", PosSql.js(value), "quantity", PosSql.js(qty)));
        } else {
            row.put("scale", Obj.of("quantity", PosSql.js(value)));
        }
        return row;
    }

    /** EAN-13 / EAN-8 style check digit (weights 3/1 from the right). */
    static boolean ean13CheckOk(String code) {
        int sum = 0;
        for (int i = code.length() - 2, w = 3; i >= 0; i--, w = w == 3 ? 1 : 3) {
            sum += (code.charAt(i) - '0') * w;
        }
        return (10 - sum % 10) % 10 == code.charAt(code.length() - 1) - '0';
    }

    private List<Map<String, Object>> legacyList(String orgId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : SqlRows.list(MenuItem.class, jdbc.sql("SELECT * FROM \"MenuItem\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isAvailable\" = true LIMIT 5").param(orgId))) {
            Map<String, Object> r = new LinkedHashMap<>(m);
            r.put("kind", "menu_item");
            r.put("menuItemId", m.get("id"));
            r.put("sku", m.get("code"));
            r.put("salesPrice", m.get("basePrice"));
            out.add(r);
        }
        for (Map<String, Object> p : SqlRows.list(Product.class, jdbc.sql("SELECT * FROM \"Product\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isActive\" = true LIMIT 5").param(orgId))) {
            addProduct(out, null, p, "code");
        }
        return out.size() > 5 ? new ArrayList<>(out.subList(0, 5)) : out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    /** The {@code OrganizationModule('pos').config} JSON, or {@code null} when the row is missing. */
    private Map<String, Object> moduleConfig(String orgId) {
        Map<String, Object> mod = SqlRows.one(jdbc.sql("SELECT config FROM \"OrganizationModule\" WHERE"
                + " \"organizationId\" = ? AND \"moduleName\" = 'pos'").param(orgId));
        if (mod == null) {
            return null;
        }
        Object cfg = PosSql.java(mod.get("config"));
        return cfg instanceof Map<?, ?> ? new LinkedHashMap<>(PosSql.map(cfg)) : null;
    }

    /** POS module config plus the discount policy the terminal must obey. */
    public Map<String, Object> getPosSettings() {
        String orgId = org();
        Map<String, Object> config = moduleConfig(orgId);
        if (config == null) {
            config = Obj.of("posMode", "cafe");
        }
        Map<String, Object> out = new LinkedHashMap<>(config);
        out.put("connectionMode", "online".equals(config.get("connectionMode")) ? "online" : "offline");
        out.put("showClosingAmounts", !Boolean.FALSE.equals(config.get("showClosingAmounts")));
        out.put("tillBanking", !Boolean.FALSE.equals(config.get("tillBanking")));
        CashSessionService.HandoverApproval handover = handoverApproval(config);
        out.put("handoverNeedsManager", handover.required());
        out.put("handoverCashierMayApprove", handover.cashierMayApprove());
        // ADR-S098: the resolved capability profile (mode default + organisation overrides).
        Object overrides = config.get("capabilities");
        out.put("capabilityOverrides", overrides instanceof Map<?, ?> ? overrides : Map.of());
        out.put("capabilities", capabilitiesOf(config));
        // ADR-S099: the service-charge setting with its defaults (active = capability + enabled + percent > 0).
        out.put("serviceCharge", serviceChargeOf(config).toMap());
        // R-series: the retail till settings with their defaults (docs/spec/pos-retail.md).
        out.put("retail", RetailSettings.of(config.get("retail")).toMap());
        // ADR-S106: tills that take other currencies (refund pay-out policies), with their defaults.
        out.put("multiCurrency", MultiCurrencySettings.of(config.get("multiCurrency")).toMap());
        JsonNode approval = pricing.discountApproval();
        out.put("discountApproval", Obj.of("tier1",
                PosSql.js(PricingPolicy.resolveDiscountThreshold(approval == null ? null : approval.get("tier1")))));
        return out;
    }

    private ReceiptEquivalent equivalent;

    /** The total in a second currency (setter: keeps the constructor unchanged). */
    @org.springframework.beans.factory.annotation.Autowired
    void setEquivalent(ReceiptEquivalent equivalent) {
        this.equivalent = equivalent;
    }

    /**
     * What a till reads when it starts: the settings, and the head and foot of its receipts, which it prints itself while
     * the server cannot be reached.
     */
    public Map<String, Object> getTillSettings() {
        Map<String, Object> out = getPosSettings();
        Map<String, Object> receipt = new LinkedHashMap<>(receiptHeader.forTill());
        receipt.put("equivalent", equivalent.forTill());
        out.put("receipt", receipt);
        return out;
    }

    /** ADR-S098: this organisation's resolved POS capabilities. */
    public Map<String, Boolean> capabilities() {
        // #111: read on every order save — resolve from the module config only, not the whole settings payload.
        Map<String, Object> config = moduleConfig(org());
        return capabilitiesOf(config == null ? Obj.of("posMode", "cafe") : config);
    }

    /** ADR-S099: this organisation's service-charge policy (capability-gated). */
    public ServiceChargePolicy serviceCharge() {
        Map<String, Object> config = moduleConfig(org());
        return serviceChargeOf(config == null ? Obj.of("posMode", "cafe") : config);
    }

    /** R-series: this organisation's retail till settings (defaults when never saved). */
    public RetailSettings retail() {
        Map<String, Object> config = moduleConfig(org());
        return RetailSettings.of(config == null ? null : config.get("retail"));
    }

    /** Whether items leave a sale, and parked sales are given up, only with a manager's approval (a shop's till). */
    public boolean removalsNeedApproval() {
        Map<String, Object> config = moduleConfig(org());
        return config != null && PosCapabilities.counterShop(config.get("posMode"))
                && RetailSettings.of(config.get("retail")).removalsRequireApproval();
    }

    private RegisteredTills tills;

    /** Setter: keeps the constructor unchanged. */
    @org.springframework.beans.factory.annotation.Autowired
    void setTills(RegisteredTills tills) {
        this.tills = tills;
    }

    /** ADR-S106: this organisation's settings for tills that take other currencies (defaults when never saved). */
    public MultiCurrencySettings multiCurrency() {
        Map<String, Object> config = moduleConfig(org());
        return MultiCurrencySettings.of(config == null ? null : config.get("multiCurrency"));
    }

    private static ServiceChargePolicy serviceChargeOf(Map<String, Object> config) {
        return ServiceChargePolicy.of(config.get("serviceCharge"),
                Boolean.TRUE.equals(capabilitiesOf(config).get("serviceCharge")));
    }

    private static Map<String, Boolean> capabilitiesOf(Map<String, Object> config) {
        Object overrides = config.get("capabilities");
        return PosCapabilities.resolve(config.getOrDefault("posMode", "cafe"),
                overrides instanceof Map<?, ?> m ? PosSql.map(m) : null,
                Boolean.FALSE.equals(config.get("showClosingAmounts")));
    }

    /** The organisation's tills are a counter shop's ({@link PosCapabilities#counterShop}). */
    public boolean counterShop(String organizationId) {
        Map<String, Object> config = moduleConfig(organizationId);
        return config != null && PosCapabilities.counterShop(config.get("posMode"));
    }

    /** {@code getPosSettings().sharedDrawer === true}. */
    public boolean sharedDrawer() {
        return Boolean.TRUE.equals(getPosSettings().get("sharedDrawer"));
    }

    /**
     * Whether the cash of the tills goes to a bank (default yes). A shop without a bank account switches it off: its
     * tills and the register page then name no bank.
     */
    public boolean tillBanking() {
        Map<String, Object> config = moduleConfig(org());
        return config == null || !Boolean.FALSE.equals(config.get("tillBanking"));
    }

    /** Whether a manager approves a shift handover, and who that may be (default: always, and neither of the two cashiers). */
    public CashSessionService.HandoverApproval handoverApproval() {
        Map<String, Object> config = moduleConfig(org());
        return config == null ? CashSessionService.HandoverApproval.DEFAULT : handoverApproval(config);
    }

    private static CashSessionService.HandoverApproval handoverApproval(Map<String, Object> config) {
        return new CashSessionService.HandoverApproval(!Boolean.FALSE.equals(config.get("handoverNeedsManager")),
                Boolean.TRUE.equals(config.get("handoverCashierMayApprove")));
    }

    /** The settings a save changed, old and new, in the audit trail: they decide what a till may do without a manager. */
    private void auditChange(String orgId, Map<String, Object> before, Map<String, Object> after) {
        Map<String, Object> old = new LinkedHashMap<>();
        Map<String, Object> now = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : after.entrySet()) {
            Object was = before.get(e.getKey());
            if (!same(was, e.getValue())) {
                old.put(e.getKey(), was);
                now.put(e.getKey(), e.getValue());
            }
        }
        if (!now.isEmpty()) {
            audit.recordWithCommand(AuditInput.of("PosSettings", orgId, "update", old, now));
        }
    }

    private static boolean same(Object a, Object b) {
        String x = EntityJson.toJson(a);
        String y = EntityJson.toJson(b);
        return java.util.Objects.equals(x == null ? null : EntityJson.tree(x), y == null ? null : EntityJson.tree(y));
    }

    /** Merge {@code dto} into the module config; mirror {@code posMode} as the {@code pos.mode} setting. */
    @org.springframework.transaction.annotation.Transactional
    public Map<String, Object> updatePosSettings(Map<String, Object> dto) {
        String orgId = org();
        Map<String, Object> existing = moduleConfig(orgId);
        Map<String, Object> config = new LinkedHashMap<>(existing == null ? Map.of() : existing);
        if (dto.get("capabilities") instanceof Map<?, ?> caps) {
            PosCapabilities.validate(caps);
        }
        Map<String, Object> patch = new LinkedHashMap<>(dto);
        if (patch.get("serviceCharge") instanceof Map<?, ?> sc) {
            // ADR-S099: a partial serviceCharge patch keeps the stored keys it does not name.
            Map<String, Object> merged = new LinkedHashMap<>();
            if (config.get("serviceCharge") instanceof Map<?, ?> old) {
                merged.putAll(PosSql.map(old));
            }
            merged.putAll(PosSql.map(sc));
            if (merged.get("taxId") instanceof String t && t.isBlank()) {
                merged.remove("taxId");
            }
            patch.put("serviceCharge", merged);
        }
        if (patch.get("retail") instanceof Map<?, ?> rp) {
            // R-series: a partial retail patch keeps the stored keys (and nested keys) it does not name.
            Map<String, Object> merged = new LinkedHashMap<>();
            if (config.get("retail") instanceof Map<?, ?> old) {
                merged.putAll(PosSql.map(old));
            }
            for (Map.Entry<String, Object> e : PosSql.map(rp).entrySet()) {
                if (e.getValue() instanceof Map<?, ?> nested && merged.get(e.getKey()) instanceof Map<?, ?> prev) {
                    Map<String, Object> n = new LinkedHashMap<>(PosSql.map(prev));
                    n.putAll(PosSql.map(nested));
                    merged.put(e.getKey(), n);
                } else {
                    merged.put(e.getKey(), e.getValue());
                }
            }
            List<Map<String, Object>> earlier = RetailSettings.of(config.get("retail"))
                    .earlierThan(RetailSettings.of(merged).cashRounding());
            if (!earlier.isEmpty()) {
                merged.put(RetailSettings.EARLIER_CASH_ROUNDING, earlier);
            }
            if (Boolean.TRUE.equals(merged.get("registeredTillsOnly"))
                    && !RetailSettings.of(config.get("retail")).registeredTillsOnly()) {
                tills.assertOneRegistered();
            }
            patch.put("retail", merged);
        }
        if (patch.get("multiCurrency") instanceof Map<?, ?> mc) {
            // ADR-S106: a partial multiCurrency patch keeps the stored keys it does not name.
            Map<String, Object> merged = new LinkedHashMap<>();
            if (config.get("multiCurrency") instanceof Map<?, ?> old) {
                merged.putAll(PosSql.map(old));
            }
            merged.putAll(PosSql.map(mc));
            MultiCurrencySettings.validate(merged);
            patch.put("multiCurrency", MultiCurrencySettings.of(merged).toMap());
        }
        config.putAll(patch);
        String json = EntityJson.toJson(config);
        jdbc.sql("INSERT INTO \"OrganizationModule\" (id, \"organizationId\", \"moduleName\", \"isActive\", config,"
                        + " \"enabledAt\") VALUES (?, ?, 'pos', true, ?::jsonb, " + NOW + ") ON CONFLICT (\"organizationId\","
                        + " \"moduleName\") DO UPDATE SET config = EXCLUDED.config")
                .params(UUID.randomUUID().toString(), orgId, json).update();
        auditChange(orgId, existing == null ? Map.of() : existing, config);
        Object posMode = dto.get("posMode");
        if (PosSql.truthy(posMode)) {
            String value = EntityJson.toJson(posMode);
            jdbc.sql("INSERT INTO \"Setting\" (id, \"organizationId\", scope, \"scopeType\", \"scopeId\", key, value,"
                            + " \"createdAt\", \"updatedAt\") VALUES (?, ?, 'organization', 'organization', '', 'pos.mode',"
                            + " ?::jsonb, " + NOW + ", " + NOW + ") ON CONFLICT (\"organizationId\", \"scopeType\", \"scopeId\","
                            + " key) DO UPDATE SET value = EXCLUDED.value, \"updatedAt\" = " + NOW)
                    .params(UUID.randomUUID().toString(), orgId, value).update();
        }
        return config;
    }

}
