package com.inventoryerp.fleet.application;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * A document fleet can deliver, provided by the module that owns it (ADR-S011 S5: sales orders). Fleet owns the
 * port, the source module implements it — fleet never depends on the source module.
 */
public interface DeliverySourcePort {

    /** Does this provider own {@code sourceId} of {@code sourceType}? */
    boolean supports(String sourceType, String sourceId);

    /** The source as fleet needs it: header and the open quantity of each line (line unit + factor to base). */
    Source load(String sourceId);

    /** Refuse delivery when the source is not deliverable now (on hold, cancelled, closed). */
    void assertDeliverable(String sourceId);

    /**
     * SF-20: refuse to let the goods leave (dispatch) while the source must be paid first and is not. Called in the
     * dispatching transaction. Default: no condition.
     */
    default void assertReleasable(String sourceId) {}

    /**
     * Sales readiness R4d (DEL-7): how far (percent) a dispatch may go over a source line's quantity (weighed or
     * loaded goods). Default none.
     */
    /**
     * Sales readiness DEL-8: refuse to issue stock that is held by a firm reservation of another source line. Called
     * inside the issuing transaction, before the stock leaves; {@code baseQty} is in the product's base unit.
     */
    default void assertIssuable(String sourceLineId, String productId, String variantId, String locationId,
            BigDecimal baseQty) {}

    /**
     * Sales readiness DEL-9b: where goods the customer rejected at delivery come back. Default: the dispatch location
     * (back into saleable stock).
     */
    default String rejectedGoodsLocation(String dispatchLocationId) {
        return dispatchLocationId;
    }

    /**
     * Sales readiness DEL-9a: the account the cost of goods damaged or missing at delivery moves to (out of cost of
     * goods sold), or null to leave it in cost of goods sold.
     */
    default String deliveryLossAccount() {
        return null;
    }

    /**
     * SF-24: the warehouse a source line is to be issued from, when it differs from the delivery order's; null to use
     * the delivery order's location.
     */
    default String lineLocation(String sourceLineId) {
        return null;
    }

    default BigDecimal overDeliveryTolerancePct(String sourceLineId) {
        return BigDecimal.ZERO;
    }

    /**
     * ADR-S094 C2b: goods of {@code sourceId} left on, or came back from, trip {@code loadId} at {@code at} (dispatch,
     * proof of delivery with goods returned, load returned). Called inside that transaction after the trip's quantities
     * and status are written, so the source books what follows from it (revenue invoiced before the goods left is
     * released, or held again on a bring-back) atomically with the movement. Default: nothing.
     */
    default void deliveryChanged(String sourceId, String loadId, Instant at) {}

    /**
     * IIP J2 (S3): lock the source document and its lines ({@code FOR UPDATE}) before a trip moves stock (dispatch,
     * proof of delivery, load return), so the lock order is source → source lines → stock, the order a sales return's
     * receive uses. Called inside that transaction after the delivery order and the trip are locked. Default: nothing.
     */
    default void lockForStock(String sourceId) {}

    record Source(String number, String partnerId, String branchId, String locationId, String siteId,
            LocalDate requestedDate, List<SourceLine> lines) {}

    record SourceLine(String sourceLineId, String productId, String description, String uomId, BigDecimal uomFactor,
            BigDecimal quantity, BigDecimal unitPrice, BigDecimal discountPercent, String taxId, String variantId) {

        public SourceLine(String sourceLineId, String productId, String description, String uomId, BigDecimal uomFactor,
                BigDecimal quantity, BigDecimal unitPrice, BigDecimal discountPercent, String taxId) {
            this(sourceLineId, productId, description, uomId, uomFactor, quantity, unitPrice, discountPercent, taxId,
                    null);
        }
    }
}
