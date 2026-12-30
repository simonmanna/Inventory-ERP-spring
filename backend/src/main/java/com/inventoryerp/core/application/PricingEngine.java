package com.inventoryerp.core.application;

import com.inventoryerp.core.application.PriceListService.PriceQuery;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The one sales pricing engine (ADR-S022), seen from {@code core}. Implemented by the sales module's
 * {@code SalesPricingEngine}; POS orders, invoices and delivery orders reach it through
 * {@link PriceListService#resolve}, so every channel prices with the same tiers, precedence and rules.
 */
public interface PricingEngine {

    /**
     * Price one line, or {@code null} when the product does not exist in this organization.
     *
     * @return the winning tier ({@code source}): {@code agreement}, {@code customer_rule}, {@code crm_rule},
     *     {@code customer_pricelist}, {@code category_pricelist}, {@code price_list}, {@code branch_default},
     *     {@code org_default}, {@code standing_discount}, {@code pack_price} (ADR-S115: the normal price, with full packs)
     *     or {@code list}
     */
    Quote quote(PriceQuery query);

    /**
     * ADR-S115: the normal price of a line that holds full packs, and nothing else: no list, no rule, no promotion. For a
     * till that uses no price lists. Null when the company has not switched packs on, or they change nothing here.
     */
    default Quote packPrice(PriceQuery query) {
        return null;
    }

    /**
     * R-series: as {@link #quote} for a retail till bill, where active promotions also apply (a sales document keeps
     * its prices: promotions stay off there). Default: {@link #quote}.
     */
    default Quote quoteWithPromotions(PriceQuery query) {
        return quoteInCompanyCurrency(query);
    }

    /**
     * As {@link #quote} for a bill in the company's currency (a till bill): a price list that states another currency
     * does not apply. {@link #quote} does not know the currency of the document and looks at every list.
     */
    default Quote quoteInCompanyCurrency(PriceQuery query) {
        return quote(query);
    }

    /**
     * ADR-S113: the pricelists a till of {@code branchId} (null: a till of no branch) can price a sale with on that
     * day, the company's default one first. They are active, valid, in the company's own currency, of no customer site
     * and of no other branch. A cashier may choose those that are {@link TillList#offered}; the others price a
     * customer's sale or are what the percentages of another list are taken from.
     */
    default List<TillList> tillLists(String branchId, LocalDate on) {
        return List.of();
    }

    /**
     * ADR-S113: the pricelist a till of {@code branchId} sold with on that day while it had no connection, or null when
     * the company has none that could price a till sale then. The customer has paid by it, so it counts although it was
     * switched off or deleted since; it is then not {@link TillList#offered} any more.
     */
    default TillList soldWith(String pricelistId, String branchId, LocalDate on) {
        return null;
    }

    /**
     * ADR-S113: the pricelists that price a sale to this customer on that day when nobody chooses one, in the order
     * they are tried: the customer's own, the one of the customer's category, the company's default. {@code partnerId}
     * null is a sale to nobody in particular.
     */
    default List<String> automaticLists(String partnerId, LocalDate on) {
        return List.of();
    }

    /**
     * ADR-S113: the rules of these pricelists that apply on that day or later, by pricelist id, for a till that shows
     * prices of its own. A price made from the cost names no value: what an item costs is not the till's to know.
     */
    default Map<String, List<Map<String, Object>>> tillRules(Collection<String> pricelistIds, LocalDate on) {
        return Map.of();
    }

    /**
     * ADR-S113: the smallest margin the company wants when it sells this product to this customer on that day, in
     * percent of the price without tax: its margin floor for the product, else for the product's category, else for
     * everything. Null when it set none. {@code productId} null is something that is no product (a menu item, a combo),
     * {@code partnerId} null a sale to nobody in particular.
     */
    default BigDecimal smallestMargin(String productId, String partnerId, String branchId, LocalDate on) {
        return null;
    }

    /**
     * {@code unitPrice} is per the requested unit; null (named price lists only) means the catalogue price with
     * {@code discountPercent}. {@code breakdown}: base price, discount, net, tax and final price.
     */
    record Quote(String source, BigDecimal unitPrice, BigDecimal discountPercent, String ruleId, String ruleName,
            Map<String, Object> breakdown) {}

    /**
     * ADR-S113: a pricelist at a till. {@code standard}: the company's default list. {@code offered}: a cashier may
     * choose it, because it is the default one or ticked for the tills ({@code Pricelist.tillSelectable}).
     */
    record TillList(String id, String code, String name, boolean standard, boolean offered, String basePricelistId,
            LocalDate validFrom, LocalDate validTo) {}
}
