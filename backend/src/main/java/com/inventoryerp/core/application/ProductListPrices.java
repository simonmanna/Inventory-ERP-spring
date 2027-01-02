package com.inventoryerp.core.application;

import java.math.BigDecimal;
import java.util.List;

/**
 * The prices of one product on the pricelists, implemented by the {@code sales} module (core cannot depend on it).
 * {@link ProductService} saves them with the product, in the same transaction (ADR-S115, "Saving").
 */
public interface ProductListPrices {

    /**
     * The product's own price on a pricelist, for one unit of {@code uomId} (null: the stock unit), of every variant or of
     * {@code variantId} only. {@code price} null takes the own price away; what the list says about more than this
     * product then holds. {@code was}: the own price the user saw, null when there was none.
     */
    record ListPrice(String pricelistId, String variantId, String uomId, BigDecimal price, BigDecimal was) {}

    /** The product's own price on a pricelist for one unit, null when it has none; its row is locked. */
    BigDecimal own(String productId, String pricelistId, String variantId, String uomId);

    /**
     * Saves them in the caller's transaction and fails without one. Refuses a user who may not manage prices (403) and a
     * price that is no longer {@code was} (409).
     */
    void save(String productId, List<ListPrice> prices);
}
