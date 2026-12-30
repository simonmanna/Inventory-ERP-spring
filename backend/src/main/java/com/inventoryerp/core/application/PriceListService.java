package com.inventoryerp.core.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The price of a line for the channels outside sales: invoices, orders, deliveries and tills. It lives in {@code core}
 * because they need it and {@code sales} sits above them. The price itself comes from the one sales pricing engine
 * (ADR-S022) through {@link PricingEngine}. Callers ask only for lines with no price of their own (a POS terminal price
 * is kept). Price lists are kept under {@code /sales/pricelists} (ADR-S115: there is no other kind).
 */
@Service
public class PriceListService {

    /**
     * One line to price; {@code uomId} null means the product's default sales unit. {@code variantId} (ADR-S058
     * addendum, audit P-1) prices that product variant: its list price, and the rules that name it.
     * {@code pricelistId} (ADR-S113): the pricelist chosen for this sale, which then takes the place of the customer's
     * own one; null, as from every caller that knows no chosen list, prices the line as always.
     */
    public record PriceQuery(String partnerId, String productId, BigDecimal quantity, String uomId, String branchId,
            String siteId, LocalDate on, String variantId, String pricelistId) {

        public PriceQuery(String partnerId, String productId, BigDecimal quantity, String uomId, String branchId,
                String siteId, LocalDate on, String variantId) {
            this(partnerId, productId, quantity, uomId, branchId, siteId, on, variantId, null);
        }

        public PriceQuery(String partnerId, String productId, BigDecimal quantity, String uomId, String branchId,
                String siteId, LocalDate on) {
            this(partnerId, productId, quantity, uomId, branchId, siteId, on, null, null);
        }
    }

    /** The match. {@code unitPrice} is per the requested unit; {@code priceListId} is the rule that gave it. */
    public record ListPrice(BigDecimal unitPrice, BigDecimal discountPercent, String priceListId, String priceListName) {}

    private final ObjectProvider<PricingEngine> engine;

    public PriceListService(ObjectProvider<PricingEngine> engine) {
        this.engine = engine;
    }

    /** ADR-S115: the normal price of a line with full packs, for a till without price lists; null when none applies. */
    @Transactional(readOnly = true)
    public ListPrice packPrice(PriceQuery q) {
        PricingEngine e = engine.getIfAvailable();
        PricingEngine.Quote quote = e == null ? null : e.packPrice(q);
        return quote == null ? null : new ListPrice(quote.unitPrice(), quote.discountPercent(), null, null);
    }

    /** R-series: {@link #resolve} for a retail till line, active promotions included. */
    @Transactional(readOnly = true)
    public ListPrice resolveWithPromotions(PriceQuery q) {
        PricingEngine e = engine.getIfAvailable();
        return e == null ? null : found(e.quoteWithPromotions(q));
    }

    /**
     * The price of one line from the central pricing engine, or {@code null} when only the catalogue price applies
     * (the caller keeps its own catalogue fallback, in its own unit).
     */
    @Transactional(readOnly = true)
    public ListPrice resolve(PriceQuery q) {
        PricingEngine e = engine.getIfAvailable();
        return e == null ? null : found(e.quote(q));
    }

    private static ListPrice found(PricingEngine.Quote quote) {
        return quote == null || "list".equals(quote.source()) ? null
                : new ListPrice(quote.unitPrice(), quote.discountPercent(), quote.ruleId(), quote.ruleName());
    }
}
