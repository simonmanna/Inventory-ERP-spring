package com.inventoryerp.sales.application;

import com.inventoryerp.kernel.common.BusinessZone;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;

import com.inventoryerp.core.application.PriceListService;
import com.inventoryerp.core.application.PriceListService.ListPrice;
import com.inventoryerp.core.application.PriceListService.PriceQuery;
import com.inventoryerp.core.application.PricingEngine;
import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.core.application.UomConversionService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.ReadMemo;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The one sales pricing engine (ADR-S011 phase S2, ADR-S022) for every channel: sales quotations and orders directly,
 * POS orders, invoices and manual delivery orders through {@link PricingEngine} ({@code PriceListService.resolve}).
 * Tiers are tried in the organization's {@code PricingPolicy.precedence} (default below); the first tier that prices the
 * line wins, the catalogue {@code list} price is always last:
 * <ol>
 *   <li>{@code agreement}: the sales agreement the document releases against (active on the date, S9);</li>
 *   <li>{@code site_pricelist}: the active pricelist scoped to the delivery site (ADR-S075; site → customer → branch →
 *       default);</li>
 *   <li>{@code customer_rule}: pricelist rules bound to the customer or its category (any active pricelist);</li>
 *   <li>{@code crm_rule}: CRM customer price rules (ADR-S010);</li>
 *   <li>{@code customer_pricelist}, {@code category_pricelist}: the customer's, then its category's pricelist;</li>
 *   <li>{@code price_list}: named price lists (SALES-3, {@link PriceListService#namedListPrice});</li>
 *   <li>{@code branch_default}, {@code org_default}: the default pricelists;</li>
 *   <li>{@code standing_discount}: the customer's / category's standing discount.</li>
 * </ol>
 * Inside a pricelist the best rule wins by priority, then product &gt; category &gt; all, then the highest minimum
 * quantity. Rules can be bound to a unit, a minimum quantity, a delivery zone, a branch and dates. Every result carries
 * the margin floor (minimum price) that drives approvals.
 *
 * <p>Full packs (ADR-S115): with the company's switch {@code PricingPolicy.packPricing} on, as many pieces of a line as fill
 * a pack have the pack's price and the rest the single one, on the normal prices and on every pricelist
 * ({@link #byPieces}). Such a normal price is answered as {@link #PACK_PRICE}, never as {@code list}.
 *
 * <p>A till sale may name a pricelist its cashier chose ({@code PriceQuery.pricelistId}, ADR-S113). It is tried in the
 * place of the customer's lists ({@link #withChosenList}); without one the tiers above are the whole story.
 */
@Service
@Primary
public class SalesPricingEngine implements QuotationPricingPort, PricingEngine {

    static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** Tiers in their default order (ADR-S022 §4); {@code list} is implicit and always last. */
    public static final List<String> TIERS = List.of("agreement", "promotion", "site_pricelist", "customer_rule", "crm_rule",
            "customer_pricelist",
            "category_pricelist", "price_list", "branch_default", "org_default", "standing_discount");

    /** ADR-S113: the pricelist chosen for this one sale. No tier of a company's order, so not one of {@link #TIERS}. */
    private static final String CHOSEN_LIST = "chosen_pricelist";

    /** The tiers a chosen pricelist goes in front of: every other list, and what is left without one. */
    private static final List<String> AFTER_CHOSEN = List.of("customer_pricelist", "category_pricelist", "price_list",
            "branch_default", "org_default", "standing_discount");

    /**
     * ADR-S115: the source of a normal price made of full packs. Not {@code list}: the channels take that for "nothing
     * found" and put their own catalogue price in its place, which knows no packs.
     */
    static final String PACK_PRICE = "pack_price";

    /**
     * What a pack must save on each piece to count. Prices are not set finer than this, so anything below is the rounding
     * of a price that was only worked out. The till without a connection has the same figure ({@code offline-sales.ts}).
     */
    private static final BigDecimal SMALLEST_SAVING = new BigDecimal("0.00001");

    private SalesPricingToolsService limits;

    @org.springframework.beans.factory.annotation.Autowired
    void setLimits(SalesPricingToolsService limits) {
        this.limits = limits;
    }

    private final SalesDb db;
    private final UomConversionService uoms;
    private final PriceListService namedLists;

    private final com.inventoryerp.core.application.SaleableProducts saleable;

    public SalesPricingEngine(SalesDb db, UomConversionService uoms, PriceListService namedLists,
            com.inventoryerp.core.application.SaleableProducts saleable) {
        this.saleable = saleable;
        this.db = db;
        this.uoms = uoms;
        this.namedLists = namedLists;
    }

    /** Pricing context of one line. */
    public record Context(String partnerId, String productId, BigDecimal quantity, String uomId, String siteId,
            String branchId, String currencyCode, LocalDate on, String agreementId, String variantId) {

        public Context(String partnerId, String productId, BigDecimal quantity, String uomId, String siteId,
                String branchId, String currencyCode, LocalDate on, String agreementId) {
            this(partnerId, productId, quantity, uomId, siteId, branchId, currencyCode, on, agreementId, null);
        }

        public Context(String partnerId, String productId, BigDecimal quantity, String uomId, String siteId,
                String branchId, String currencyCode, LocalDate on) {
            this(partnerId, productId, quantity, uomId, siteId, branchId, currencyCode, on, null, null);
        }
    }

    /** Resolved price with provenance and margin information. */
    public record Result(String productId, BigDecimal quantity, BigDecimal listPrice, BigDecimal unitPrice,
            BigDecimal discountPercent, String source, String pricelistId, String pricelistName, String itemId,
            String taxId, boolean taxInclusive, String description, BigDecimal cost, BigDecimal minMarginPercent,
            BigDecimal floorPrice) {

        /** As a document-line price. */
        public QuotationPricingPort.Price price() {
            return new QuotationPricingPort.Price(listPrice, unitPrice, discountPercent, source, itemId, taxId,
                    taxInclusive, description);
        }

        public BigDecimal net() {
            return unitPrice.multiply(BigDecimal.ONE.subtract(discountPercent.divide(HUNDRED, 10, RoundingMode.HALF_UP)))
                    .setScale(6, RoundingMode.HALF_UP);
        }

        /** Margin % of the net price over cost, or null without cost. */
        public BigDecimal marginPercent() {
            BigDecimal net = net();
            if (cost == null || net.signum() <= 0) {
                return null;
            }
            return net.subtract(cost).multiply(HUNDRED).divide(net, 2, RoundingMode.HALF_UP);
        }

        public Map<String, Object> json() {
            Map<String, Object> m = Obj.of("productId", productId, "quantity", JsNumbers.js(quantity), "listPrice",
                    JsNumbers.js(listPrice), "unitPrice", JsNumbers.js(unitPrice), "discountPercent",
                    JsNumbers.js(discountPercent), "net", JsNumbers.js(net()), "netPrice", JsNumbers.js(net()), "source",
                    source, "pricelistId", pricelistId, "pricelistName", pricelistName, "itemId", itemId, "ruleId", itemId);
            m.put("ruleName", pricelistName);
            m.put("taxId", taxId);
            m.put("taxInclusive", taxInclusive);
            m.put("description", description);
            m.put("cost", cost == null ? null : JsNumbers.js(cost));
            m.put("minMarginPercent", minMarginPercent == null ? null : JsNumbers.js(minMarginPercent));
            m.put("floorPrice", floorPrice == null ? null : JsNumbers.js(floorPrice));
            m.put("marginPercent", marginPercent() == null ? null : JsNumbers.js(marginPercent()));
            return m;
        }
    }

    @Override
    public Price price(String partnerId, String productId, BigDecimal qty, LocalDate on) {
        Result r = resolve(new Context(partnerId, productId, qty, null, null, null, null, on));
        return new Price(r.listPrice(), r.unitPrice(), r.discountPercent(), r.source(), r.itemId(), r.taxId(),
                r.taxInclusive(), r.description());
    }


    /** A resolved line and whether a named list left the price at the catalogue price (discount only). */
    private record Priced(Result result, boolean catalogueUnit) {}

    /** {@link PricingEngine}: one line for POS orders, invoices, delivery orders and CRM (in the line's sales unit). */
    @Override
    @Transactional(readOnly = true)
    public Quote quote(PriceQuery q) {
        return quote(q, null);
    }

    /** {@link PricingEngine}: a till bill is in the company's currency, and so are the lists that may price it. */
    @Override
    @Transactional(readOnly = true)
    public Quote quoteInCompanyCurrency(PriceQuery q) {
        return quote(q, companyCurrency());
    }

    /** {@link PricingEngine}: the normal price with full packs, whatever lists, rules and promotions there are. */
    @Override
    @Transactional(readOnly = true)
    public Quote packPrice(PriceQuery q) {
        if (!packPricing() || db.row("SELECT id FROM \"Product\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL", q.productId(), org()) == null) {
            return null;
        }
        Result r = price(new Context(null, q.productId(), q.quantity() == null ? BigDecimal.ONE : q.quantity(),
                q.uomId(), null, null, null, q.on(), null, blank(q.variantId()) ? null : q.variantId()), null, List.of())
                .result();
        return PACK_PRICE.equals(r.source()) ? new Quote(r.source(), r.unitPrice(), r.discountPercent(), null, null,
                breakdown(r)) : null;
    }

    private static final String CURRENCY_SQL = "SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?";

    private String companyCurrency() {
        return ReadMemo.get(() -> str(value(CURRENCY_SQL, org())), "org.currencyCode", org());
    }

    /** {@code currency}: a list that states another one does not apply ({@code null}: every list does). */
    private Quote quote(PriceQuery q, String currency) {
        Map<String, Object> product = db.row("SELECT \"uomId\", \"salesUomId\" FROM \"Product\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", q.productId(), org());
        if (product == null) {
            return null;
        }
        String uomId = !blank(q.uomId()) ? q.uomId() : product.get("salesUomId") != null ? str(product.get("salesUomId"))
                : str(product.get("uomId"));
        BigDecimal qty = q.quantity() == null ? BigDecimal.ONE : q.quantity();
        Priced p = price(new Context(q.partnerId(), q.productId(), qty, uomId, q.siteId(), q.branchId(), currency,
                q.on(), null, blank(q.variantId()) ? null : q.variantId()), q);
        Result r = p.result();
        return new Quote(r.source(), p.catalogueUnit() ? null : r.unitPrice(), r.discountPercent(), r.itemId(),
                r.pricelistName(), breakdown(r));
    }

    /** R-series: a retail till line, promotions included (the named tier still sees the query's unit and site). */
    @Override
    @Transactional(readOnly = true)
    public Quote quoteWithPromotions(PriceQuery q) {
        PROMOTIONS.set(Boolean.TRUE);
        try {
            return quoteInCompanyCurrency(q);
        } finally {
            PROMOTIONS.remove();
        }
    }

    private static final ThreadLocal<Boolean> PROMOTIONS = new ThreadLocal<>();

    /** {@code POST /sales/pricing/resolve}: price {@code lines [{productId, quantity, uomId}]}, with the breakdown. */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public Map<String, Object> resolve(Map<String, Object> in) {
        String partnerId = blank(str(in.get("partnerId"))) ? null : str(in.get("partnerId"));
        LocalDate on = in.get("date") == null ? BusinessZone.today() : SalesDb.date(str(in.get("date")));
        List<Map<String, Object>> out = new ArrayList<>();
        if (in.get("lines") instanceof List<?> lines) {
            for (Object o : lines) {
                Map<String, Object> l = (Map<String, Object>) o;
                BigDecimal qty = l.get("quantity") == null ? BigDecimal.ONE : dec(l.get("quantity"));
                Result r = resolve(new Context(partnerId, str(l.get("productId")), qty, str(l.get("uomId")),
                        str(in.get("siteId")), str(in.get("branchId")), str(in.get("currencyCode")), on, null,
                        blank(str(l.get("variantId"))) ? null : str(l.get("variantId"))));
                Map<String, Object> j = r.json();
                j.put("breakdown", breakdown(r));
                out.add(j);
            }
        }
        return Obj.of("partnerId", partnerId, "lines", out);
    }

    /**
     * Base units per 1 {@code uomId}. Replaying an offline sale (owner decision 1) a unit that does not convert prices
     * at factor 1 instead of failing: the device's price stands and the line's stock posting is held.
     */
    private BigDecimal factorToBase(String productId, String uomId) {
        if (com.inventoryerp.kernel.common.OfflineReplay.active()) {
            BigDecimal f = uoms.tryFactorToBase(productId, uomId);
            return f == null ? BigDecimal.ONE : f;
        }
        return uoms.factorToBase(productId, uomId);
    }

    /** Resolve one line. */
    @Transactional(readOnly = true)
    public Result resolve(Context c) {
        return price(c, null).result();
    }

    /** {@code named}: the original query of a core caller, so the named-list tier sees its unit and site as given. */
    private Priced price(Context c, PriceQuery named) {
        return price(c, named, null);
    }

    /** {@code tiers}: the tiers to try; null is the company's order, none the normal price alone. */
    private Priced price(Context c, PriceQuery named, List<String> tiers) {
        Map<String, Object> product = db.row("SELECT id, name, \"salesPrice\", \"costPrice\", \"categoryId\", \"taxId\","
                + " \"taxInclusive\", \"uomId\", \"salesUomId\" FROM \"Product\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL", c.productId(), org());
        if (product == null) {
            throw ApiException.notFound("Product not found");
        }
        String baseUom = str(product.get("uomId"));
        String salesUom = product.get("salesUomId") != null ? str(product.get("salesUomId")) : baseUom;
        if (blank(c.uomId()) && salesUom != null) {
            // D1: a line without a unit is in the product's default sales unit (as on every document).
            c = new Context(c.partnerId(), c.productId(), c.quantity(), salesUom, c.siteId(), c.branchId(),
                    c.currencyCode(), c.on(), c.agreementId(), c.variantId());
        }
        saleable.assertSaleable(c.productId());
        if (!blank(c.variantId())) {
            // ADR-S058: the variant's price (fixed, else product price + value extras) is the list price.
            Map<String, Object> v = db.row("SELECT v.name, " + ProductVariantService.PRICE_SQL + " AS price, "
                    + ProductVariantService.COST_SQL + " AS cost FROM \"ProductVariant\" v JOIN \"Product\" p ON p.id ="
                    + " v.\"productId\" WHERE v.id = ? AND v.\"productId\" = ? AND v.\"organizationId\" = ? AND"
                    + " v.\"deletedAt\" IS NULL", c.variantId(), c.productId(), org());
            if (v == null) {
                throw ApiException.badRequest("Variant not found");
            }
            product = new LinkedHashMap<>(product);
            product.put("salesPrice", v.get("price"));
            product.put("costPrice", v.get("cost"));
            product.put("name", product.get("name") + " (" + v.get("name") + ")");
        }
        LocalDate on = c.on() == null ? BusinessZone.today() : c.on();
        BigDecimal factor = blank(c.uomId()) ? BigDecimal.ONE : factorToBase(c.productId(), c.uomId());
        BigDecimal list = listPrice(c, dec(product.get("salesPrice")), factor, baseUom, salesUom, !blank(c.variantId()))
                .setScale(6, RoundingMode.HALF_UP);
        BigDecimal cost = cost(product, factor);
        Map<String, Object> partner = c.partnerId() == null ? null : customer(c.partnerId());
        String partnerCat = partner == null ? null : str(partner.get("categoryId"));
        String zone = blank(c.siteId()) ? null : str(value("SELECT zone FROM \"FleetCustomerSite\" WHERE id = ? AND"
                + " \"organizationId\" = ?", c.siteId(), org()));
        String chosen = named == null || blank(named.pricelistId()) ? null : named.pricelistId();
        List<Pack> packs = packs(c);
        BigDecimal salesFactor = packs.isEmpty() || salesUom == null || salesUom.equals(baseUom) ? BigDecimal.ONE
                : factorToBase(c.productId(), salesUom);
        Line plain = new Line(c, product, factor, list, cost, partnerCat, zone, on, chosen,
                c.quantity().multiply(factor), dec(product.get("salesPrice")).divide(salesFactor, 10,
                        RoundingMode.HALF_UP), packs);
        Parts full = byPieces(plain, SalesPricingEngine::normal);
        // The normal price of this quantity: what every percentage and the standing discount are taken from.
        Line line = full == null ? plain : plain.at(full.unitPrice());
        String taxId = str(product.get("taxId"));
        boolean incl = Boolean.TRUE.equals(product.get("taxInclusive"));
        String name = str(product.get("name"));
        Floor floor = floor(c, product, partnerCat, cost, on);
        List<String> order = effectivePrecedence();
        for (String tier : tiers != null ? tiers : chosen == null ? order : withChosenList(order)) {
            Priced p = switch (tier) {
                case "agreement" -> agreement(line, taxId, incl, name, floor);
                case "site_pricelist" -> blank(c.siteId()) ? null : siteList(line, c.siteId(), taxId, incl, name, floor);
                // Sales documents only: POS, invoice and delivery quotes come through quote() and keep their prices.
                case "promotion" -> named != null && !Boolean.TRUE.equals(PROMOTIONS.get()) ? null
                        : promotion(line, taxId, incl, name, floor);
                case "customer_rule" -> c.partnerId() == null ? null
                        : pricelist(line, null, true, taxId, incl, name, floor);
                case "crm_rule" -> crm(line, taxId, incl, name, floor);
                case "customer_pricelist" -> partner == null || partner.get("pricelistId") == null ? null
                        : pricelist(line, str(partner.get("pricelistId")), false, taxId, incl, name, floor);
                case "category_pricelist" -> partner == null || partner.get("catPricelistId") == null ? null
                        : pricelist(line, str(partner.get("catPricelistId")), false, taxId, incl, name, floor);
                case CHOSEN_LIST -> pricelist(line, chosen, false, taxId, incl, name, floor);
                case "price_list" -> named(line, named, taxId, incl, name, floor);
                case "branch_default" -> blank(c.branchId()) ? null
                        : defaultList(line, c.branchId(), taxId, incl, name, floor);
                case "org_default" -> defaultList(line, null, taxId, incl, name, floor);
                case "standing_discount" -> standing(line, partner, taxId, incl, name, floor);
                default -> null;
            };
            if (p != null) {
                return p;
            }
        }
        return new Priced(new Result(c.productId(), c.quantity(), line.list(), line.list(), BigDecimal.ZERO,
                full == null ? "list" : PACK_PRICE, null, null, null, taxId, incl, name, cost, floor.min, floor.price),
                false);
    }

    /** What {@code factor} stock units cost, or null when the product has no cost. */
    private static BigDecimal cost(Map<String, Object> product, BigDecimal factor) {
        BigDecimal each = dec(product.get("costPrice"));
        return each.signum() == 0 ? null : each.multiply(factor).setScale(6, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ full packs (ADR-S115)

    private static final String PACK_PRICING_SQL = "SELECT \"packPricing\" FROM \"PricingPolicy\" WHERE"
            + " \"organizationId\" = ?";

    /** Whether full packs have the pack price in this company. Off unless it was switched on. */
    private boolean packPricing() {
        return Boolean.TRUE.equals(ReadMemo.get(() -> value(PACK_PRICING_SQL, org()), "pricing.packPricing", org()));
    }

    /**
     * The packs a line may be made of, the largest first: units of the product that are in use, sold and hold more than
     * one stock unit. {@code price}: the pack's own normal price, or null; that of a variant is its own, never the
     * product's. Empty while the company's switch is off.
     */
    private List<Pack> packs(Context c) {
        if (c.quantity().signum() <= 0 || !packPricing()) {
            return List.of();
        }
        return db.rows("SELECT u.\"uomId\", u.factor, CASE WHEN ?::text IS NULL THEN u.\"salePrice\" ELSE v.\"salePrice\""
                + " END AS price FROM \"ProductUom\" u LEFT JOIN \"ProductVariantUomPrice\" v ON v.\"variantId\" = ?"
                + " AND v.\"uomId\" = u.\"uomId\" AND v.\"organizationId\" = u.\"organizationId\""
                + " WHERE u.\"organizationId\" = ? AND u.\"productId\" = ? AND u.\"isActive\" AND u.\"isSales\""
                + " AND u.factor > 1 ORDER BY u.factor DESC, price NULLS LAST, u.\"uomId\"", c.variantId(), c.variantId(),
                org(), c.productId()).stream().map(u -> new Pack(str(u.get("uomId")), dec(u.get("factor")),
                        u.get("price") == null ? null : dec(u.get("price")))).toList();
    }

    /** The normal price of one unit; null for a pack without a price of its own, which is no pack at all. */
    private static Result normal(Line l) {
        return l.list() == null ? null : new Result(l.c().productId(), l.c().quantity(), l.list(), l.list(),
                BigDecimal.ZERO, "list", null, null, null, null, false, null, l.cost(), null, null);
    }

    /**
     * The price of a line by the pieces it holds, however they were entered: as many of the largest pack as fit, then of
     * the next smaller one, and the rest at the single price. {@code level} says what one unit costs on a price level
     * (null: it has no price there); a pack counts when it is cheaper there than the same number of single ones. The
     * line has one unit price, the average at six decimals.
     *
     * @return null when packs change nothing; also for a line in a pack that costs more than single ones, because
     *     somebody set that price on purpose
     */
    private static Parts byPieces(Line l, Function<Line, Result> level) {
        if (l.packs().isEmpty()) {
            return null;
        }
        Result single = level.apply(l.single());
        BigDecimal one = single == null ? l.piece() : single.net();
        Result entered = l.factor().compareTo(BigDecimal.ONE) == 0 ? single : level.apply(l);
        BigDecimal saved = entered == null ? BigDecimal.ZERO : one.multiply(l.factor()).subtract(entered.net());
        BigDecimal enough = SMALLEST_SAVING.multiply(l.factor());
        if (saved.negate().compareTo(enough) >= 0) {
            return null;
        }
        BigDecimal rest = l.pieces();
        List<Part> parts = new ArrayList<>();
        for (Pack p : l.packs()) {
            BigDecimal count = rest.divideToIntegralValue(p.factor());
            if (count.signum() == 0) {
                continue;
            }
            Result r = level.apply(l.in(p));
            if (r != null && one.multiply(p.factor()).subtract(r.net())
                    .compareTo(SMALLEST_SAVING.multiply(p.factor())) >= 0) {
                parts.add(new Part(count, r));
                rest = rest.subtract(count.multiply(p.factor()));
            }
        }
        // Half a carton holds no full one: its pieces have the single price, not half the price of the carton.
        if (parts.isEmpty() && saved.compareTo(enough) < 0) {
            return null;
        }
        if (rest.signum() > 0) {
            parts.add(new Part(rest, single != null ? single : normal(l.single())));
        }
        // One percentage for all of it stays a percentage; prices of different kinds are added up net.
        BigDecimal discount = parts.getFirst().price().discountPercent();
        boolean same = parts.stream().allMatch(p -> p.price().discountPercent().compareTo(discount) == 0);
        BigDecimal total = parts.stream().map(p -> p.count().multiply(same ? p.price().unitPrice() : p.price().net()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Parts(total.divide(l.c().quantity(), 6, RoundingMode.HALF_UP), same ? discount : BigDecimal.ZERO,
                parts.getFirst().price());
    }

    /**
     * Owner decision D1 (ADR-S003, audit P-2 / P-3): the list price of one line unit. {@code salesPrice} (the product's,
     * or its variant's) is the price per default sales unit and is never multiplied by that unit's factor. Another unit
     * takes its own {@code ProductUom.salePrice} when set (not for a variant: the variant's price wins), else the default
     * price scaled by the two units' factors.
     */
    private BigDecimal listPrice(Context c, BigDecimal salesPrice, BigDecimal factor, String baseUom, String salesUom,
            boolean variant) {
        if (blank(c.uomId()) || c.uomId().equals(salesUom)) {
            return salesPrice;
        }
        if (!variant && !c.uomId().equals(baseUom)) {
            Object own = value("SELECT \"salePrice\" FROM \"ProductUom\" WHERE \"organizationId\" = ? AND \"productId\" = ?"
                    + " AND \"uomId\" = ? AND \"isActive\"", org(), c.productId(), c.uomId());
            if (own != null) {
                return dec(own);
            }
        }
        BigDecimal salesFactor = salesUom == null || salesUom.equals(baseUom) ? BigDecimal.ONE
                : factorToBase(c.productId(), salesUom);
        return salesPrice.multiply(factor).divide(salesFactor, 10, RoundingMode.HALF_UP);
    }

    /** The active project agreement of this customer that covers this site, or null. */
    public String projectAgreement(String partnerId, String siteId, LocalDate on) {
        if (blank(partnerId) || blank(siteId)) {
            return null;
        }
        return str(value("SELECT id FROM \"SalesAgreement\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND status = 'active'"
                + " AND \"startDate\" <= ? AND \"endDate\" >= ? AND ? = ANY(\"siteIds\") ORDER BY \"startDate\" DESC LIMIT 1", org(),
                partnerId, on, on, siteId));
    }

    /** Best active promotion: product over category over everything, then priority, then the largest quantity break. */
    private Priced promotion(Line l, String taxId, boolean incl, String name, Floor floor) {
        Context c = l.c();
        Map<String, Object> p = db.row("""
                SELECT s.id, s.name, s.kind, s.value, s."buyQuantity", s."freeQuantity" FROM "SalesPromotion" s
                 WHERE s."organizationId" = ? AND s."isActive" AND s."startDate" <= ? AND s."endDate" >= ? AND s."minQuantity" <= ?
                   AND (s."productId" = ? OR s."productCategoryId" = ? OR (s."productId" IS NULL AND s."productCategoryId" IS NULL))
                   AND (s."variantId" IS NULL OR s."variantId" = ?)
                   AND (s."branchId" IS NULL OR s."branchId" = ?) AND (s."partnerCategoryId" IS NULL OR s."partnerCategoryId" = ?)
                 ORDER BY (s."variantId" IS NOT NULL) DESC, (s."productId" IS NOT NULL) DESC, (s."productCategoryId" IS NOT NULL) DESC, s.priority DESC, s."minQuantity" DESC
                 LIMIT 1""", org(), l.on(), l.on(), c.quantity(), c.productId(), str(l.product().get("categoryId")),
                c.variantId() == null ? "" : c.variantId(), c.branchId(), l.partnerCat());
        if (p == null) {
            return null;
        }
        BigDecimal v = dec(p.get("value"));
        BigDecimal unit = l.list();
        BigDecimal disc = BigDecimal.ZERO;
        switch (str(p.get("kind"))) {
            case "percent" -> disc = v;
            case "fixed_price" -> unit = v.multiply(l.factor()).setScale(6, RoundingMode.HALF_UP);
            case "buy_x_get_y" -> {
                // R-series: buy X get Y of the same item, as a line discount (free units / quantity), so tax, refunds
                // and receipts treat it like any other discount. "Buy 2 get 1": 3 → 1 free, 7 → 2 free.
                BigDecimal buy = dec(p.get("buyQuantity"));
                BigDecimal free = dec(p.get("freeQuantity"));
                BigDecimal qty = c.quantity();
                if (buy.signum() <= 0 || free.signum() <= 0 || qty == null || qty.signum() <= 0) {
                    return null;
                }
                BigDecimal sets = qty.divide(buy.add(free), 0, RoundingMode.DOWN);
                if (sets.signum() == 0) {
                    return null;
                }
                disc = sets.multiply(free).multiply(BigDecimal.valueOf(100)).divide(qty, 6, RoundingMode.HALF_UP);
            }
            default -> unit = l.list().subtract(v.multiply(l.factor())).max(BigDecimal.ZERO).setScale(6, RoundingMode.HALF_UP);
        }
        return new Priced(new Result(c.productId(), c.quantity(), l.list(), unit, disc, "promotion", null, str(p.get("name")),
                str(p.get("id")), taxId, incl, name, l.cost(), floor.min, floor.price), false);
    }

    private Priced agreement(Line l, String taxId, boolean incl, String name, Floor floor) {
        Context c = l.c();
        if (blank(c.agreementId())) {
            return null;
        }
        Map<String, Object> a = db.row("SELECT l.id, l.\"uomId\", l.\"unitPrice\", l.\"discountPercent\", a.name FROM"
                + " \"SalesAgreementLine\" l JOIN \"SalesAgreement\" a ON a.id = l.\"agreementId\" WHERE a.id = ? AND"
                + " a.\"organizationId\" = ? AND a.status = 'active' AND a.\"startDate\" <= ? AND a.\"endDate\" >= ? AND"
                + " l.\"productId\" = ? AND (l.\"variantId\" IS NULL OR l.\"variantId\" = ?)", c.agreementId(), org(), l.on(),
                l.on(), c.productId(), c.variantId() == null ? "" : c.variantId());
        if (a == null) {
            return null;
        }
        BigDecimal agreed = blank(str(a.get("uomId"))) ? BigDecimal.ONE
                : factorToBase(c.productId(), str(a.get("uomId")));
        BigDecimal unit = dec(a.get("unitPrice")).multiply(l.factor()).divide(agreed, 6, RoundingMode.HALF_UP);
        return new Priced(new Result(c.productId(), c.quantity(), l.list(), unit, dec(a.get("discountPercent")),
                "agreement", null, str(a.get("name")), str(a.get("id")), taxId, incl, name, l.cost(), floor.min,
                floor.price), false);
    }

    /**
     * The price of a line on one price level: the pricelist {@code id}, or the rules bound to the customer in any list
     * ({@code customerOnly}). Null when nothing there prices it.
     */
    private Priced pricelist(Line l, String id, boolean customerOnly, String taxId, boolean incl, String name,
            Floor floor) {
        Function<Line, Result> level = u -> {
            Map<String, Object> item = bestItem(u, id, customerOnly);
            return item == null ? null : result(u, item, taxId, incl, name, floor, 0);
        };
        Parts full = byPieces(l, level);
        if (full == null) {
            Result r = level.apply(l);
            return r == null ? null : new Priced(r, false);
        }
        Result by = full.by();
        return new Priced(new Result(l.c().productId(), l.c().quantity(), l.list(), full.unitPrice(),
                full.discountPercent(), "pricelist", by.pricelistId(), by.pricelistName(), by.itemId(), taxId, incl, name,
                l.cost(), floor.min, floor.price), false);
    }

    /** The active pricelist scoped to the customer site (ADR-S075), dates as any pricelist. */
    private Priced siteList(Line l, String siteId, String taxId, boolean incl, String name, Floor floor) {
        Object id = value("SELECT id FROM \"Pricelist\" WHERE \"organizationId\" = ? AND \"customerSiteId\" = ? AND"
                + " \"isActive\" AND \"deletedAt\" IS NULL AND (\"validFrom\" IS NULL OR \"validFrom\" <= ?) AND"
                + " (\"validTo\" IS NULL OR \"validTo\" >= ?) ORDER BY \"createdAt\", id LIMIT 1", org(), siteId, l.on(),
                l.on());
        return id == null ? null : pricelist(l, str(id), false, taxId, incl, name, floor);
    }

    private Priced defaultList(Line l, String branchId, String taxId, boolean incl, String name, Floor floor) {
        String id = defaultListId(branchId);
        return id == null ? null : pricelist(l, id, false, taxId, incl, name, floor);
    }

    /** The default pricelist of a branch, or of the organization ({@code branchId} null); null when there is none. */
    private String defaultListId(String branchId) {
        return str(branchId == null
                ? value("SELECT id FROM \"Pricelist\" WHERE \"organizationId\" = ? AND \"branchId\" IS NULL AND"
                        + " \"isDefault\" AND \"isActive\" AND \"deletedAt\" IS NULL AND \"customerSiteId\" IS NULL"
                        + " ORDER BY \"createdAt\", id LIMIT 1", org())
                : value("SELECT id FROM \"Pricelist\" WHERE \"organizationId\" = ? AND \"branchId\" = ? AND"
                        + " \"isDefault\" AND \"isActive\" AND \"deletedAt\" IS NULL AND \"customerSiteId\" IS NULL"
                        + " ORDER BY \"createdAt\", id LIMIT 1", org(), branchId));
    }

    /** The customer's category, pricelist and standing discount, and those of the category; null when there is none. */
    private Map<String, Object> customer(String partnerId) {
        return db.row("SELECT p.\"categoryId\", p.\"pricelistId\", p.\"discountPercentOverride\" AS disc,"
                + " pc.\"discountPercentOverride\" AS \"catDisc\", pc.\"pricelistId\" AS \"catPricelistId\""
                + " FROM \"Partner\" p LEFT JOIN \"PartnerCategory\" pc ON pc.id = p.\"categoryId\""
                + " WHERE p.id = ? AND p.\"organizationId\" = ?", partnerId, org());
    }

    // ------------------------------------------------------------------ pricelists at the till (ADR-S113)

    /**
     * The order for a sale whose pricelist was chosen by hand: that list comes in front of every other list and takes
     * the place of the customer's and the customer category's own ones. What the company puts first stays first:
     * agreements, promotions and what was agreed with this customer. An item that is not on the chosen list is priced
     * by the lists that follow, or at its catalogue price.
     */
    private static List<String> withChosenList(List<String> order) {
        int at = 0;
        while (at < order.size() && !AFTER_CHOSEN.contains(order.get(at))) {
            at++;
        }
        List<String> out = new ArrayList<>(order);
        out.add(at, CHOSEN_LIST);
        out.removeAll(List.of("customer_pricelist", "category_pricelist"));
        return out;
    }

    /** SQL: a pricelist that can price till sales on a day (the two parameters), in use or not. */
    private static final String FOR_TILL_SALES = " AND \"customerSiteId\" IS NULL"
            + " AND (\"validFrom\" IS NULL OR \"validFrom\" <= ?) AND (\"validTo\" IS NULL OR \"validTo\" >= ?)"
            // a till bill is in the company's currency, and so are the lists that may price it
            + " AND (\"currencyCode\" IS NULL OR upper(\"currencyCode\") = (SELECT upper(o.\"currencyCode\")"
            + " FROM \"Organization\" o WHERE o.id = \"Pricelist\".\"organizationId\"))";

    /** SQL: a pricelist that prices till sales on a day (the two parameters), whoever they are for. */
    private static final String VALID_LIST = " AND \"isActive\" AND \"deletedAt\" IS NULL" + FOR_TILL_SALES;

    /** SQL: what {@link #tillList} reads of a pricelist. */
    private static final String TILL_LIST = "SELECT id, code, name, (\"tillSelectable\" AND \"isActive\""
            + " AND \"deletedAt\" IS NULL) AS offered, \"basePricelistId\", \"validFrom\", \"validTo\""
            + " FROM \"Pricelist\" WHERE \"organizationId\" = ?";

    /** A pricelist as the tills see it; {@code standard}: the id of the company's default one. */
    private static TillList tillList(Map<String, Object> p, String standard) {
        boolean byDefault = str(p.get("id")).equals(standard);
        return new TillList(str(p.get("id")), str(p.get("code")), str(p.get("name")), byDefault,
                byDefault || Boolean.TRUE.equals(p.get("offered")), str(p.get("basePricelistId")),
                (LocalDate) p.get("validFrom"), (LocalDate) p.get("validTo"));
    }

    @Override
    @Transactional(readOnly = true)
    public List<TillList> tillLists(String branchId, LocalDate on) {
        LocalDate day = on == null ? BusinessZone.today() : on;
        String standard = defaultListId(null);
        return db.rows(TILL_LIST + VALID_LIST + " AND (\"branchId\" IS NULL OR \"branchId\" = ?)"
                + " ORDER BY (id = ?) DESC, name, id", org(), day, day, branchId == null ? "" : branchId,
                standard == null ? "" : standard).stream().map(p -> tillList(p, standard)).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public TillList soldWith(String pricelistId, String branchId, LocalDate on) {
        LocalDate day = on == null ? BusinessZone.today() : on;
        Map<String, Object> p = db.row(TILL_LIST + FOR_TILL_SALES + " AND (\"branchId\" IS NULL OR \"branchId\" = ?)"
                + " AND id = ?", org(), day, day, branchId == null ? "" : branchId, pricelistId);
        return p == null ? null : tillList(p, defaultListId(null));
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> automaticLists(String partnerId, LocalDate on) {
        LocalDate day = on == null ? BusinessZone.today() : on;
        Map<String, Object> partner = blank(partnerId) ? null : customer(partnerId);
        LinkedHashSet<String> tried = new LinkedHashSet<>();
        for (String tier : effectivePrecedence()) {
            switch (tier) {
                case "customer_pricelist" -> tried.add(partner == null ? null : str(partner.get("pricelistId")));
                case "category_pricelist" -> tried.add(partner == null ? null : str(partner.get("catPricelistId")));
                case "org_default" -> tried.add(defaultListId(null));
                default -> { }
            }
        }
        tried.remove(null);
        if (tried.isEmpty()) {
            return List.of();
        }
        List<String> valid = db.rows("SELECT id FROM \"Pricelist\" WHERE \"organizationId\" = ?"
                + " AND id = ANY(?::text[])" + VALID_LIST, org(), tried.toArray(String[]::new), day, day).stream()
                .map(r -> str(r.get("id"))).toList();
        return tried.stream().filter(valid::contains).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, List<Map<String, Object>>> tillRules(Collection<String> pricelistIds, LocalDate on) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        if (pricelistIds == null || pricelistIds.isEmpty()) {
            return out;
        }
        for (Map<String, Object> i : db.rows("SELECT id, \"pricelistId\", scope, \"productId\", \"productCategoryId\","
                + " \"partnerId\", \"partnerCategoryId\", \"variantId\", \"uomId\", \"minQuantity\", \"branchId\","
                + " \"validFrom\", \"validTo\", compute, CASE WHEN compute = 'cost_plus' THEN NULL ELSE value END AS"
                + " value, priority, \"createdAt\" FROM \"PricelistItem\" WHERE \"organizationId\" = ?"
                + " AND \"pricelistId\" = ANY(?::text[]) AND \"siteZone\" IS NULL"
                + " AND (\"validTo\" IS NULL OR \"validTo\" >= ?) ORDER BY \"createdAt\", id", org(),
                pricelistIds.toArray(String[]::new), on == null ? BusinessZone.today() : on)) {
            out.computeIfAbsent(str(i.remove("pricelistId")), k -> new ArrayList<>()).add(i);
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public BigDecimal smallestMargin(String productId, String partnerId, String branchId, LocalDate on) {
        LocalDate day = on == null ? BusinessZone.today() : on;
        Map<String, Object> partner = blank(partnerId) ? null : customer(partnerId);
        String partnerCat = partner == null ? null : str(partner.get("categoryId"));
        if (blank(productId)) {
            return smallestMargin("", null, partnerCat, branchId, day);
        }
        return smallestMargin(productId, str(value("SELECT \"categoryId\" FROM \"Product\" WHERE id = ? AND"
                + " \"organizationId\" = ?", productId, org())), partnerCat, branchId, day);
    }

    private Priced crm(Line l, String taxId, boolean incl, String name, Floor floor) {
        Map<String, Object> rule = crmRule(l);
        if (rule == null) {
            return null;
        }
        Context c = l.c();
        BigDecimal v = dec(rule.get("value"));
        boolean fixed = "fixed_price".equals(rule.get("kind"));
        return new Priced(new Result(c.productId(), c.quantity(), l.list(), fixed ? v.multiply(l.factor()) : l.list(),
                fixed ? BigDecimal.ZERO : v, "rule", null, str(rule.get("name")), str(rule.get("id")), taxId, incl, name,
                l.cost(), floor.min, floor.price), false);
    }

    /** SALES-3 named price lists, priced by {@link PriceListService#namedListPrice} in the caller's own unit. */
    private Priced named(Line l, PriceQuery original, String taxId, boolean incl, String name, Floor floor) {
        Context c = l.c();
        PriceQuery q = original != null ? original : new PriceQuery(c.partnerId(), c.productId(), c.quantity(),
                c.uomId(), c.branchId(), c.siteId(), l.on(), c.variantId());
        ListPrice lp = namedLists.namedListPrice(q);
        if (lp == null) {
            return null;
        }
        BigDecimal unit = lp.unitPrice() != null ? lp.unitPrice() : l.list();
        BigDecimal disc = lp.discountPercent() == null ? BigDecimal.ZERO : lp.discountPercent();
        return new Priced(new Result(c.productId(), c.quantity(), l.list(), unit, disc, "price_list", lp.priceListId(),
                lp.priceListName(), lp.priceListId(), taxId, incl, name, l.cost(), floor.min, floor.price),
                // with packs the caller's own catalogue price is not the normal price of this quantity
                lp.unitPrice() == null && l.packs().isEmpty());
    }

    private Priced standing(Line l, Map<String, Object> partner, String taxId, boolean incl, String name, Floor floor) {
        BigDecimal standing = partner == null ? BigDecimal.ZERO : dec(partner.get("disc"));
        if (standing.signum() == 0 && partner != null) {
            standing = dec(partner.get("catDisc"));
        }
        if (standing.signum() <= 0) {
            return null;
        }
        Context c = l.c();
        return new Priced(new Result(c.productId(), c.quantity(), l.list(), l.list(), standing.min(HUNDRED), "customer",
                null, null, null, taxId, incl, name, l.cost(), floor.min, floor.price), false);
    }

    // ------------------------------------------------------------------ precedence and breakdown

    /** The organization's tier order (ADR-S022 §4); the default when none is configured. */
    public List<String> precedence() {
        Map<String, Object> p = db.row("SELECT precedence FROM \"PricingPolicy\" WHERE \"organizationId\" = ?", org());
        List<String> configured = p == null ? List.of() : SalesDb.strings(p.get("precedence"));
        return configured.isEmpty() ? TIERS : configured;
    }

    /**
     * The order the engine applies: {@link #precedence()}, with {@code site_pricelist} inserted before the first
     * customer / branch / default tier when a configured order predates it (ADR-S075).
     */
    List<String> effectivePrecedence() {
        List<String> p = precedence();
        if (p.contains("site_pricelist")) {
            return p;
        }
        List<String> out = new ArrayList<>(p);
        int at = out.size();
        for (int i = 0; i < out.size(); i++) {
            if (!List.of("agreement", "promotion").contains(out.get(i))) {
                at = i;
                break;
            }
        }
        out.add(at, "site_pricelist");
        return out;
    }

    /**
     * {@code PUT /sales/pricing/policy}: {@code precedence} (see {@link #savePrecedence}), {@code packPricing} (ADR-S115:
     * full packs have the pack price), or both. What is not sent stays as it is.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> savePolicy(Map<String, Object> in) {
        Object packs = in.get("packPricing");
        if (packs == null || in.get("precedence") != null) {
            savePrecedence(in.get("precedence") instanceof List<?> l ? (List<String>) l : null);
        }
        if (packs != null) {
            if (!(packs instanceof Boolean on)) {
                throw ApiException.badRequest("packPricing must be a boolean value");
            }
            db.update("INSERT INTO \"PricingPolicy\" (\"organizationId\", \"packPricing\", \"updatedById\") VALUES (?, ?, ?)"
                    + " ON CONFLICT (\"organizationId\") DO UPDATE SET \"packPricing\" = EXCLUDED.\"packPricing\","
                    + " \"updatedById\" = EXCLUDED.\"updatedById\", \"updatedAt\" = now()", org(), on, SalesDb.user());
            ReadMemo.clear();
        }
        return pricingPolicy();
    }

    /** An order of {@link #TIERS} (a subset skips the tiers left out). */
    @Transactional
    public Map<String, Object> savePrecedence(List<String> tiers) {
        if (tiers == null || tiers.isEmpty()) {
            throw ApiException.badRequest("precedence should not be empty");
        }
        if (new LinkedHashSet<>(tiers).size() != tiers.size()) {
            throw ApiException.badRequest("precedence must not repeat a tier");
        }
        for (String t : tiers) {
            if (!TIERS.contains(t)) {
                throw ApiException.badRequest("Unknown pricing tier: " + t);
            }
        }
        db.update("INSERT INTO \"PricingPolicy\" (\"organizationId\", precedence, \"updatedById\") VALUES (?, ?, ?)"
                + " ON CONFLICT (\"organizationId\") DO UPDATE SET precedence = EXCLUDED.precedence, \"updatedById\" ="
                + " EXCLUDED.\"updatedById\", \"updatedAt\" = now()", org(), tiers.toArray(String[]::new), SalesDb.user());
        return pricingPolicy();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pricingPolicy() {
        return Obj.of("precedence", precedence(), "tiers", TIERS, "last", "list", "packPricing", packPricing());
    }

    /**
     * Price breakdown of a resolved line (ADR-S022 §4): base (list) price, unit price, discount, net, tax and final
     * price per unit and for the line. A tax-inclusive price carries its tax inside the net.
     */
    public Map<String, Object> breakdown(Result r) {
        BigDecimal rate = BigDecimal.ZERO;
        if (r.taxId() != null) {
            Object v = value("SELECT rate FROM \"Tax\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL",
                    r.taxId(), org());
            rate = v == null ? BigDecimal.ZERO : dec(v);
        }
        BigDecimal net = r.net();
        BigDecimal tax;
        BigDecimal fin;
        if (r.taxInclusive()) {
            BigDecimal excl = net.divide(BigDecimal.ONE.add(rate.divide(HUNDRED, 10, RoundingMode.HALF_UP)), 6,
                    RoundingMode.HALF_UP);
            tax = net.subtract(excl);
            fin = net;
        } else {
            tax = net.multiply(rate).divide(HUNDRED, 6, RoundingMode.HALF_UP);
            fin = net.add(tax);
        }
        BigDecimal qty = r.quantity() == null ? BigDecimal.ONE : r.quantity();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("source", r.source());
        b.put("ruleId", r.itemId());
        b.put("ruleName", r.pricelistName());
        b.put("basePrice", JsNumbers.js(r.listPrice()));
        b.put("unitPrice", JsNumbers.js(r.unitPrice()));
        b.put("discountPercent", JsNumbers.js(r.discountPercent()));
        b.put("discountAmount", JsNumbers.js(r.unitPrice().subtract(net).setScale(6, RoundingMode.HALF_UP)));
        b.put("netPrice", JsNumbers.js(net));
        b.put("taxId", r.taxId());
        b.put("taxRate", JsNumbers.js(rate));
        b.put("taxInclusive", r.taxInclusive());
        b.put("taxAmount", JsNumbers.js(tax));
        b.put("finalPrice", JsNumbers.js(fin));
        b.put("quantity", JsNumbers.js(qty));
        b.put("lineNet", JsNumbers.js(net.multiply(qty).setScale(2, RoundingMode.HALF_UP)));
        b.put("lineTax", JsNumbers.js(tax.multiply(qty).setScale(2, RoundingMode.HALF_UP)));
        b.put("lineTotal", JsNumbers.js(fin.multiply(qty).setScale(2, RoundingMode.HALF_UP)));
        return b;
    }

    /**
     * Commercial policy breaches of document lines ({@code productId, quantity, uomId, unitPrice, discountPercent}):
     * extra discount beyond the authorised (resolved) price above {@code maxDiscount}, and net prices below the margin
     * floor (when {@code marginCheck}). Returned as human-readable approval reasons.
     */
    @Transactional(readOnly = true)
    public List<String> breaches(String partnerId, String branchId, LocalDate on, List<Map<String, Object>> lines,
            BigDecimal maxDiscount, boolean marginCheck) {
        BigDecimal extra = BigDecimal.ZERO;
        List<String> out = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            if (l.get("productId") == null) {
                continue;
            }
            Result r = resolve(new Context(partnerId, str(l.get("productId")), dec(l.get("quantity")), str(l.get("uomId")),
                    null, branchId, null, on, null, blank(str(l.get("variantId"))) ? null : str(l.get("variantId"))));
            BigDecimal net = dec(l.get("unitPrice")).multiply(BigDecimal.ONE.subtract(dec(l.get("discountPercent"))
                    .divide(HUNDRED, 10, RoundingMode.HALF_UP)));
            BigDecimal authorised = r.net();
            if (authorised.signum() > 0 && net.compareTo(authorised) < 0) {
                extra = extra.max(BigDecimal.ONE.subtract(net.divide(authorised, 10, RoundingMode.HALF_UP)).multiply(HUNDRED));
            }
            String limit = limits.limitBreach(str(l.get("productId")), net, l.get("uomFactor") == null ? BigDecimal.ONE
                    : dec(l.get("uomFactor")), str(l.get("description")));
            if (limit != null) {
                out.add(limit);
            }
            if (marginCheck && r.floorPrice() != null && net.compareTo(r.floorPrice()) < 0) {
                out.add("Price of " + l.get("description") + " is below the " + r.minMarginPercent().stripTrailingZeros()
                        .toPlainString() + "% margin floor");
            }
        }
        if (extra.compareTo(maxDiscount) > 0) {
            out.addFirst("Discount " + extra.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                    + "% exceeds the " + maxDiscount.stripTrailingZeros().toPlainString() + "% limit");
        }
        return out;
    }

    /**
     * {@code chosen}: the pricelist chosen for the sale of this line (ADR-S113), or null. {@code pieces}: the stock units
     * the whole line holds, also when this is one unit of it. {@code piece}: the normal price of one stock unit.
     */
    private record Line(Context c, Map<String, Object> product, BigDecimal factor, BigDecimal list, BigDecimal cost,
            String partnerCat, String zone, LocalDate on, String chosen, BigDecimal pieces, BigDecimal piece,
            List<Pack> packs) {

        /** The same line at another normal price. */
        Line at(BigDecimal normalPrice) {
            return new Line(c, product, factor, normalPrice, cost, partnerCat, zone, on, chosen, pieces, piece, packs);
        }

        /** The pieces of the line as single ones. */
        Line single() {
            return unit(str(product.get("uomId")), BigDecimal.ONE, piece.setScale(6, RoundingMode.HALF_UP));
        }

        /** The pieces of the line in a pack; without a normal price of its own {@code list} is null. */
        Line in(Pack p) {
            return unit(p.uomId(), p.factor(), p.price());
        }

        private Line unit(String uomId, BigDecimal size, BigDecimal normalPrice) {
            return new Line(new Context(c.partnerId(), c.productId(), pieces.divide(size, 10, RoundingMode.HALF_UP), uomId,
                    c.siteId(), c.branchId(), c.currencyCode(), c.on(), c.agreementId(), c.variantId()), product, size,
                    normalPrice, SalesPricingEngine.cost(product, size), partnerCat, zone, on, chosen, pieces, piece,
                    packs);
        }
    }

    /** A unit of the product that holds more than one stock unit; {@code price}: its own normal price, or null. */
    private record Pack(String uomId, BigDecimal factor, BigDecimal price) {}

    /** So many of one unit, and what one of them costs. */
    private record Part(BigDecimal count, Result price) {}

    /** A line priced by its pieces: the average price of one line unit; {@code by}: the price of its largest pack. */
    private record Parts(BigDecimal unitPrice, BigDecimal discountPercent, Result by) {}

    private record Floor(BigDecimal min, BigDecimal price) {}

    /**
     * Best matching rule of one pricelist ({@code pricelistId}), or among customer-bound rules of every active
     * pricelist ({@code customerOnly}).
     */
    private Map<String, Object> bestItem(Line l, String pricelistId, boolean customerOnly) {
        Context c = l.c();
        // The chosen list was checked where it was chosen: it is in use, or an offline till sold with it while it was.
        List<Object> params = new ArrayList<>(List.of(org(), l.chosen() == null ? "" : l.chosen(), l.on(), l.on(),
                l.on(), l.on()));
        StringBuilder sql = new StringBuilder("""
                SELECT i.*, p.name AS "pricelistName", p."basePricelistId"
                  FROM "PricelistItem" i JOIN "Pricelist" p ON p.id = i."pricelistId"
                 WHERE i."organizationId" = ? AND (p.id = ? OR p."isActive" AND p."deletedAt" IS NULL)
                   AND (p."validFrom" IS NULL OR p."validFrom" <= ?) AND (p."validTo" IS NULL OR p."validTo" >= ?)
                   AND (i."validFrom" IS NULL OR i."validFrom" <= ?) AND (i."validTo" IS NULL OR i."validTo" >= ?)
                """);
        sql.append(" AND (p.\"currencyCode\" IS NULL OR ?::text IS NULL"
                + " OR upper(p.\"currencyCode\") = upper(?::text))");
        params.add(c.currencyCode());
        params.add(c.currencyCode());
        // ADR-S075: a site-scoped pricelist prices only deliveries to its site.
        sql.append(" AND (p.\"customerSiteId\" IS NULL OR p.\"customerSiteId\" = ?)");
        params.add(c.siteId() == null ? "" : c.siteId());
        sql.append(" AND ((i.scope = 'product' AND i.\"productId\" = ?) OR (i.scope = 'category' AND"
                + " i.\"productCategoryId\" = ?) OR i.scope = 'all')");
        params.add(c.productId());
        params.add(str(l.product().get("categoryId")) == null ? "" : str(l.product().get("categoryId")));
        // P-1: a rule naming a variant applies to that variant only, and beats the product's rule of the same priority.
        sql.append(" AND (i.\"variantId\" IS NULL OR i.\"variantId\" = ?)");
        params.add(c.variantId() == null ? "" : c.variantId());
        // Unit: a rule in the line's unit compares the line quantity; a base-unit rule compares base quantity.
        sql.append(" AND ((i.\"uomId\" IS NULL AND i.\"minQuantity\" <= ?) OR (i.\"uomId\" = ? AND i.\"minQuantity\" <= ?))");
        params.add(l.pieces());
        params.add(c.uomId() == null ? "" : c.uomId());
        params.add(c.quantity());
        sql.append(" AND (i.\"siteZone\" IS NULL OR i.\"siteZone\" = ?) AND (i.\"branchId\" IS NULL OR i.\"branchId\" = ?)");
        params.add(l.zone() == null ? "" : l.zone());
        params.add(c.branchId() == null ? "" : c.branchId());
        if (customerOnly) {
            sql.append(" AND (i.\"partnerId\" = ? OR i.\"partnerCategoryId\" = ?)");
            params.add(c.partnerId());
            params.add(l.partnerCat() == null ? "" : l.partnerCat());
        } else {
            sql.append(" AND i.\"pricelistId\" = ? AND ((i.\"partnerId\" IS NULL AND i.\"partnerCategoryId\" IS NULL) OR"
                    + " i.\"partnerId\" = ? OR i.\"partnerCategoryId\" = ?)");
            params.add(pricelistId);
            params.add(c.partnerId() == null ? "" : c.partnerId());
            params.add(l.partnerCat() == null ? "" : l.partnerCat());
        }
        sql.append(" ORDER BY i.priority DESC, (i.\"variantId\" IS NOT NULL) DESC, CASE i.scope WHEN 'product' THEN 3 WHEN 'category' THEN 2 ELSE 1 END DESC,"
                + " CASE WHEN i.\"partnerId\" IS NOT NULL THEN 2 WHEN i.\"partnerCategoryId\" IS NOT NULL THEN 1 ELSE 0 END"
                // ADR-S115: a price for the unit being sold goes before one per stock unit
                + " DESC, (i.\"uomId\" IS NOT NULL AND i.\"uomId\" IS DISTINCT FROM ?) DESC, i.\"minQuantity\" DESC,"
                + " i.\"createdAt\", i.id LIMIT 1");
        params.add(str(l.product().get("uomId")));
        return db.row(sql.toString(), params.toArray());
    }

    private Result result(Line l, Map<String, Object> item, String taxId, boolean incl, String name, Floor floor,
            int depth) {
        BigDecimal unitFactor = item.get("uomId") == null ? l.factor() : BigDecimal.ONE;
        BigDecimal v = dec(item.get("value"));
        BigDecimal base = base(l, str(item.get("basePricelistId")), depth);
        BigDecimal unit;
        BigDecimal disc = BigDecimal.ZERO;
        switch (str(item.get("compute"))) {
            case "fixed" -> unit = v.multiply(unitFactor);
            case "discount" -> {
                unit = base;
                disc = v;
            }
            case "surcharge" -> unit = base.multiply(BigDecimal.ONE.add(v.divide(HUNDRED, 10, RoundingMode.HALF_UP)));
            default -> unit = (l.cost() == null ? BigDecimal.ZERO : l.cost())
                    .multiply(BigDecimal.ONE.add(v.divide(HUNDRED, 10, RoundingMode.HALF_UP)));
        }
        return new Result(l.c().productId(), l.c().quantity(), l.list(), unit.setScale(6, RoundingMode.HALF_UP), disc,
                "pricelist", str(item.get("pricelistId")), str(item.get("pricelistName")), str(item.get("id")), taxId,
                incl, name, l.cost(), floor.min, floor.price);
    }

    /** Base price for % rules: the base pricelist's price (max depth 3) or the list price. */
    private BigDecimal base(Line l, String basePricelistId, int depth) {
        BigDecimal normal = l.list() != null ? l.list() : l.piece().multiply(l.factor()).setScale(6, RoundingMode.HALF_UP);
        if (basePricelistId == null || depth >= 3) {
            return normal;
        }
        Map<String, Object> item = bestItem(l, basePricelistId, false);
        if (item == null) {
            return normal;
        }
        return result(l, item, null, false, null, new Floor(null, null), depth + 1).net();
    }

    private Map<String, Object> crmRule(Line l) {
        Context c = l.c();
        return db.row("""
                SELECT id, name, kind, value FROM "CrmPriceRule"
                 WHERE "organizationId" = ? AND "isActive" AND "minQuantity" <= ?
                   AND ("validFrom" IS NULL OR "validFrom" <= ?) AND ("validTo" IS NULL OR "validTo" >= ?)
                   AND (("partnerId" IS NULL AND "partnerCategoryId" IS NULL) OR "partnerId" = ? OR "partnerCategoryId" = ?)
                   AND (("productId" IS NULL AND "productCategoryId" IS NULL) OR "productId" = ? OR "productCategoryId" = ?)
                 ORDER BY priority DESC,
                          CASE WHEN "partnerId" IS NOT NULL THEN 3 WHEN "partnerCategoryId" IS NOT NULL THEN 2 ELSE 1 END DESC,
                          CASE WHEN "productId" IS NOT NULL THEN 3 WHEN "productCategoryId" IS NOT NULL THEN 2 ELSE 1 END DESC,
                          "minQuantity" DESC
                 LIMIT 1""", org(), c.quantity(), l.on(), l.on(), c.partnerId() == null ? "" : c.partnerId(),
                l.partnerCat() == null ? "" : l.partnerCat(), c.productId(), l.product().get("categoryId") == null ? ""
                        : l.product().get("categoryId"));
    }

    private Floor floor(Context c, Map<String, Object> product, String partnerCat, BigDecimal cost, LocalDate on) {
        BigDecimal m = smallestMargin(c.productId(), str(product.get("categoryId")), partnerCat, c.branchId(), on);
        if (m == null) {
            return new Floor(null, null);
        }
        BigDecimal price = cost == null ? null : cost.divide(BigDecimal.ONE.subtract(m.divide(HUNDRED, 10,
                RoundingMode.HALF_UP)), 6, RoundingMode.HALF_UP);
        return new Floor(m, price);
    }

    /** Most specific active margin floor (product &gt; category &gt; all; customer category; branch), or null. */
    private BigDecimal smallestMargin(String productId, String categoryId, String partnerCat, String branchId,
            LocalDate on) {
        Map<String, Object> f = db.row("""
                SELECT "minMarginPercent" FROM "MarginFloor"
                 WHERE "organizationId" = ? AND "isActive"
                   AND ("validFrom" IS NULL OR "validFrom" <= ?) AND ("validTo" IS NULL OR "validTo" >= ?)
                   AND (("productId" IS NULL AND "productCategoryId" IS NULL) OR "productId" = ? OR "productCategoryId" = ?)
                   AND ("partnerCategoryId" IS NULL OR "partnerCategoryId" = ?) AND ("branchId" IS NULL OR "branchId" = ?)
                 ORDER BY CASE WHEN "productId" IS NOT NULL THEN 3 WHEN "productCategoryId" IS NOT NULL THEN 2 ELSE 1 END DESC,
                          ("partnerCategoryId" IS NOT NULL) DESC, ("branchId" IS NOT NULL) DESC
                 LIMIT 1""", org(), on, on, productId, categoryId == null ? "" : categoryId,
                partnerCat == null ? "" : partnerCat, branchId == null ? "" : branchId);
        return f == null ? null : dec(f.get("minMarginPercent"));
    }

    private Object value(String sql, Object... params) {
        Map<String, Object> r = db.row(sql, params);
        return r == null ? null : r.values().iterator().next();
    }
}
