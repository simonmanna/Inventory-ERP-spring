package com.inventoryerp.rental.application;

import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.modules.ModuleRegistry;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.pos.application.PosDb;
import com.inventoryerp.pos.application.PosInvoiceService;
import com.inventoryerp.pos.domain.Order;
import com.inventoryerp.pos.domain.OrderItem;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stock + invoice mechanics of a rental (port of {@code rental-posting.service.ts}). Checkout moves stock RENT-STOCK →
 * RENT-OUT as a plain internal transfer (no COGS, no revenue); the counter return moves what came back RENT-OUT →
 * RENT-CLEAN (IPR M-7) and inspection RENT-CLEAN → RENT-STOCK or RENT-DAMAGED. Fees ride the POS invoice spine (one Order + one Invoice per
 * billing event), so the GL and COA mapping stay those of an ordinary sale.
 */
@Service
public class RentalPostingService {

    /** One fee line ({@code {productId, description, quantity, unitPrice, rentalFeeType}}). */
    public record FeeLine(String productId, String description, double quantity, double unitPrice,
            String rentalFeeType) {}

    private final PosDb db;
    private final SequenceService sequence;
    private final StockService stock;
    private final RentalLocationConfigService locations;
    private final PosInvoiceService posInvoice;
    private final ModuleRegistry modules;

    public RentalPostingService(RentalRows rows, SequenceService sequence, StockService stock,
            RentalLocationConfigService locations, PosInvoiceService posInvoice, ModuleRegistry modules) {
        this.db = rows.db();
        this.sequence = sequence;
        this.stock = stock;
        this.locations = locations;
        this.posInvoice = posInvoice;
        this.modules = modules;
    }

    /** Checkout transfer for one agreement line: RENT-STOCK → RENT-OUT. */
    @Transactional
    public void checkoutTransfer(String agreementId, String productId, Object lineQuantity) {
        checkoutTransfer(agreementId, productId, lineQuantity, null);
    }

    /**
     * Checkout transfer for one agreement line: RENT-STOCK → RENT-OUT. Hardening R5b (P2-7): with the line's rental
     * unit, the transfer moves the unit's variant and its serial (when it has one).
     */
    @Transactional
    public void checkoutTransfer(String agreementId, String productId, Object lineQuantity, String unitId) {
        String orgId = RentalRows.org();
        String stockLoc = locations.resolve(orgId, "stock");
        String outLoc = locations.resolve(orgId, "out");
        double q = RentalRows.num(lineQuantity);
        double quantity = q == 0 || Double.isNaN(q) ? 1 : q;
        if (quantity <= 0) {
            throw ApiException.badRequest("Line quantity must be positive");
        }
        move(productId, unitId, stockLoc, outLoc, quantity, "rental_checkout", agreementId,
                "Rental checkout " + agreementId, null, true);
    }

    /** Return transfer: RENT-OUT → destination by disposition (damaged / repair / otherwise cleaning). */
    @Transactional
    public void returnTransfer(String agreementId, String productId, double quantity, String disposition) {
        returnTransfer(agreementId, productId, quantity, disposition, null);
    }

    /** {@link #returnTransfer(String, String, double, String)} moving the rental unit's variant and serial (R5b). */
    @Transactional
    public void returnTransfer(String agreementId, String productId, double quantity, String disposition,
            String unitId) {
        returnTransfer(agreementId, productId, quantity, disposition, unitId, false);
    }

    /**
     * Inspection disposition of a returned line. IPR M-7: when the counter return already moved the line to RENT-CLEAN
     * ({@code fromCleaning}), the disposition moves it on from RENT-CLEAN, so RENT-OUT is not decremented a second time.
     */
    @Transactional
    public void returnTransfer(String agreementId, String productId, double quantity, String disposition,
            String unitId, boolean fromCleaning) {
        String orgId = RentalRows.org();
        String from = locations.resolve(orgId, fromCleaning ? "cleaning" : "out");
        String role = "damaged".equals(disposition) ? "damaged" : "repair".equals(disposition) ? "repair" : "cleaning";
        String dest = locations.resolve(orgId, role);
        move(productId, unitId, from, dest, quantity, "rental_return", agreementId,
                "Rental return (" + disposition + ") " + agreementId, null);
    }

    /**
     * IPR M-7 (deviation from Nest): the counter return moves what physically came back RENT-OUT → RENT-CLEAN, once per
     * return line ({@code sourceLineId} = the return line, which {@link #counterReturned} reads back at inspection).
     */
    @Transactional
    public void counterReturnTransfer(String agreementId, String productId, double quantity, String unitId,
            String returnLineId) {
        String orgId = RentalRows.org();
        move(productId, unitId, locations.resolve(orgId, "out"), locations.resolve(orgId, "cleaning"), quantity,
                "rental_return", agreementId, "Rental return (counter) " + agreementId, returnLineId);
    }

    /** IPR M-7: whether the counter return of this return line moved its stock RENT-OUT → RENT-CLEAN. */
    public boolean counterReturned(String returnLineId) {
        return counterReturnedQuantity(returnLineId) > 0;
    }

    /** IPR M-7: the quantity the counter return of this return line put into RENT-CLEAN. */
    public double counterReturnedQuantity(String returnLineId) {
        String orgId = RentalRows.org();
        BigDecimal q = db.jdbc().sql("SELECT COALESCE(SUM(\"quantityChange\"), 0) FROM \"InventoryLedger\" WHERE"
                + " \"organizationId\" = ? AND \"referenceType\" = 'rental_return' AND \"sourceLineId\" = ? AND"
                + " \"locationId\" = ? AND \"quantityChange\" > 0").params(orgId, returnLineId,
                        locations.resolve(orgId, "cleaning")).query(BigDecimal.class).single();
        return q.doubleValue();
    }

    /**
     * IPR M-7: a clean line returned before the fix never left RENT-OUT, so its inspection moves it RENT-OUT →
     * RENT-STOCK (Nest moved RENT-CLEAN → RENT-STOCK, taking another unit's cleaning stock or failing).
     */
    @Transactional
    public void legacyReturnToStockTransfer(String agreementId, String productId, double quantity, String unitId) {
        String orgId = RentalRows.org();
        move(productId, unitId, locations.resolve(orgId, "out"), locations.resolve(orgId, "stock"), quantity,
                "rental_inspect", agreementId, "Rental inspection passed " + agreementId, null);
    }

    /** Cleaning complete: RENT-CLEAN → RENT-STOCK (inspection passed). */
    @Transactional
    public void cleaningCompleteTransfer(String agreementId, String productId, double quantity) {
        cleaningCompleteTransfer(agreementId, productId, quantity, null);
    }

    /** {@link #cleaningCompleteTransfer(String, String, double)} moving the rental unit's variant and serial (R5b). */
    @Transactional
    public void cleaningCompleteTransfer(String agreementId, String productId, double quantity, String unitId) {
        String orgId = RentalRows.org();
        String stockLoc = locations.resolve(orgId, "stock");
        String cleanLoc = locations.resolve(orgId, "cleaning");
        move(productId, unitId, cleanLoc, stockLoc, quantity, "rental_inspect", agreementId,
                "Rental inspection passed " + agreementId, null);
    }

    /**
     * Hardening R5b (P2-7): a line's rental unit moves its own stock — the unit's variant (the quant it sits in) and
     * its serial unit first (the engine moves other units only for what the serial does not cover). Without a unit
     * the transfer moves the product's units as before.
     */
    private void move(String productId, String unitId, String from, String to, double quantity, String sourceType,
            String sourceId, String notes, String sourceLineId) {
        move(productId, unitId, from, to, quantity, sourceType, sourceId, notes, sourceLineId, false);
    }

    /**
     * {@link #move} that, with {@code honourReservations}, leaves stock reserved for sales orders at {@code from}
     * alone (K1 / F5: a checkout out of rental stock; the moves between the rental custody locations do not).
     */
    private void move(String productId, String unitId, String from, String to, double quantity, String sourceType,
            String sourceId, String notes, String sourceLineId, boolean honourReservations) {
        StockMove m = StockMove.transfer(productId, from, to, RentalRows.dec(quantity));
        if (honourReservations) {
            m.honourReservations(null);
        }
        m.sourceType = sourceType;
        m.sourceId = sourceId;
        m.notes = notes;
        m.sourceLineId = sourceLineId;
        Map<String, Object> unit = unitId == null ? null : db.first(com.inventoryerp.rental.domain.RentalUnit.class,
                "id = ? AND \"organizationId\" = ? AND \"productId\" = ?", unitId, RentalRows.org(), productId);
        if (unit != null) {
            m.variantId = (String) unit.get("variantId");
            if (unit.get("inventorySerialId") != null) {
                // IIP X-7: the unit's own serial moves (pinned): a unit whose serial is not at the source location is
                // refused instead of moving another unit's serial.
                String serial = db.jdbc().sql("SELECT \"serialNumber\" FROM \"InventorySerial\" WHERE id = ? AND"
                        + " \"organizationId\" = ?").params(unit.get("inventorySerialId"), RentalRows.org())
                        .query(String.class).optional().orElse(null);
                if (serial != null) {
                    m.serials(List.of(serial));
                }
            }
        }
        stock.transfer(m);
    }

    /** Checkout invoice: one order + one invoice covering every line of the agreement (fee product RENT-FEE). */
    @Transactional
    public Map<String, Object> checkoutInvoice(Map<String, Object> agreement, List<Map<String, Object>> lines) {
        String feeProductId = requireFeeProduct("RENT-FEE");
        List<FeeLine> fees = new java.util.ArrayList<>();
        for (Map<String, Object> l : lines) {
            double qty = RentalRows.num(l.get("quantity"));
            double divisor = qty == 0 || Double.isNaN(qty) ? 1 : qty;
            String description = "Rental " + l.get("ratePeriod") + " — " + agreement.get("agreementNumber");
            // Wave C: a line total that does not divide evenly by its quantity (100,000 over 3 days) is billed as one
            // unit at the exact total; a double unit price of 33,333.33… made the invoice differ from the agreement
            java.math.BigDecimal total = com.inventoryerp.kernel.common.Money.dec(l.get("lineTotal"));
            java.math.BigDecimal q = java.math.BigDecimal.valueOf(divisor);
            java.math.BigDecimal unit = total.divide(q, 10, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
            if (l.get("quantity") != null && unit.multiply(q).compareTo(total) == 0 && unit.scale() <= 6) {
                fees.add(new FeeLine(feeProductId, description, qty, unit.doubleValue(), "rental"));
            } else if (l.get("quantity") == null) {
                fees.add(new FeeLine(feeProductId, description, 1, total.doubleValue(), "rental"));
            } else {
                fees.add(new FeeLine(feeProductId, description + " × " + q.stripTrailingZeros().toPlainString(), 1,
                        total.doubleValue(), "rental"));
            }
        }
        return createFeeInvoice((String) agreement.get("id"), (String) agreement.get("partnerId"),
                (String) agreement.get("branchId"), "rental", fees, null);
    }

    /** {@code product.findFirst({where: {organizationId, code, isActive: true}})}. */
    Map<String, Object> feeProduct(String code) {
        return db.first(com.inventoryerp.core.domain.Product.class, "\"organizationId\" = ? AND code = ? AND"
                + " \"isActive\" = true AND \"deletedAt\" IS NULL", RentalRows.org(), code);
    }

    /**
     * R1 (P0-1, owner-approved 2026-11-23): the id of the active fee product {@code code}. A fee line never falls back
     * to the rented product — billing that product would issue the rented item a second time — so a missing (deleted
     * or deactivated) fee product is refused. The four fee products are created with the rental locations
     * ({@link RentalLocationConfigService#ensureForOrg}).
     */
    public String requireFeeProduct(String code) {
        Map<String, Object> p = feeProduct(code);
        if (p == null) {
            throw ApiException.badRequest("Rental fee product " + code + " is not configured");
        }
        return (String) p.get("id");
    }

    /**
     * Fee order + invoice: an Order marked {@code transactionKind = rental} (source document = the agreement) with
     * one item per fee line, billed through {@link PosInvoiceService#generateInvoice} inside this transaction.
     * Returns {@code {orderId, invoiceId, order, invoice}}.
     */
    @Transactional
    public Map<String, Object> createFeeInvoice(String agreementId, String partnerId, String branchId, String feeType,
            List<FeeLine> lines, String paymentMode) {
        String orgId = RentalRows.org();
        modules.assertKnownOrderKind("rental");
        String orderNumber = sequence.next("pos_order", "OR-", 6);
        Map<String, Object> order = db.insert(Order.class, Obj.of("organizationId", orgId, "orderNumber", orderNumber,
                "orderType", "takeaway", "status", "confirmed", "partnerId", partnerId, "branchId", branchId,
                "notes", "Rental " + feeType + " — agreement " + agreementId, "transactionKind", "rental",
                "sourceDocumentType", "rental_agreement", "sourceDocumentId", agreementId,
                "rentalAgreementId", agreementId));
        int idx = 0;
        for (FeeLine l : lines) {
            db.insert(OrderItem.class, Obj.of("organizationId", orgId, "orderId", order.get("id"),
                    "productId", l.productId(),
                    "description", l.description() != null ? l.description() : "Rental " + feeType,
                    "quantity", RentalRows.dec(l.quantity()), "unitPrice", RentalRows.dec(l.unitPrice()),
                    "discountPercent", BigDecimal.ZERO, "discountType", "percentage", "discountAmount", BigDecimal.ZERO,
                    "taxInclusive", false, "lineNumber", idx++,
                    "rentalFeeType", l.rentalFeeType() != null ? l.rentalFeeType() : feeType));
        }
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("paymentMode", paymentMode != null ? paymentMode : "cash");
        Map<String, Object> invoice = posInvoice.generateInvoice((String) order.get("id"), dto, true);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderId", order.get("id"));
        out.put("invoiceId", invoice.get("id"));
        out.put("order", order);
        out.put("invoice", invoice);
        return out;
    }
}
