package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.ARR;
import static com.inventoryerp.pos.web.PosDtos.DATE_MSG;
import static com.inventoryerp.pos.web.PosDtos.ISO_DATE;
import static com.inventoryerp.pos.web.PosDtos.NUM;
import static com.inventoryerp.pos.web.PosDtos.POSITIVE;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;

/** Request records of {@code order/dto/order.dto.ts} (shared by the orders, billing, tab and split controllers). */
final class PosOrderDtos {

    private PosOrderDtos() {}

    static final String MIN0 = "must not be less than 0";
    static final String MIN1 = "must not be less than 1";

    /** {@code OrderLineModifierDto}. */
    public record OrderLineModifierRequest(
            @NotNull(message = STR) String modifierId,
            @NotNull(message = STR) String name,
            @NotNull(message = NUM) Double priceDelta,
            String kitchenPrintName) {}

    /** {@code OrderLineDto}. */
    public record OrderLineRequest(
            String productId,
            String menuItemId,
            String sku,
            @NotNull(message = STR) String description,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = MIN0) Double quantity,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = MIN0) Double unitPrice,
            String taxId,
            Double discountPercent,
            @OneOf({"percentage", "fixed_amount"}) String discountType,
            @DecimalMin(value = "0", message = MIN0) Double discountAmount,
            String discountReason,
            String note,
            @Valid List<OrderLineModifierRequest> modifiers,
            String variantId,
            String variantName,
            Double variantPrice,
            List<String> accompanimentOptionIds,
            List<String> accompanimentNames,
            Double accompanimentPriceImpact,
            String comboId,
            Boolean taxInclusive,
            Double course,
            // R-series (docs/spec/pos-retail.md): serials / lot sold, and a manager-approved line price.
            List<String> serialNumbers,
            String lotId,
            @DecimalMin(value = "0", message = MIN0) Double overridePrice,
            String priceOverrideReason) {}

    /** {@code CreateOrderDto}. */
    public record CreateOrderRequest(
            @OneOf({"percentage", "fixed_amount"}) String transactionDiscountType,
            @DecimalMin(value = "0", message = MIN0) Double transactionDiscountAmount,
            String discountReason,
            Double transactionDiscountPercent,
            @OneOf({"dine_in", "takeaway", "delivery"}) String orderType,
            String tableId,
            String partnerId,
            String waiterId,
            String branchId,
            String cashSessionId,
            @NotNull(message = NUM) @DecimalMin(value = "1", message = MIN1) Double guestCount,
            String notes,
            String overrideById,
            @Valid List<OrderLineRequest> lines,
            // ADR-S113: the price list the cashier chose; none = priced as always (customer's list, else the default)
            String pricelistId) {}

    /** {@code SaveOrderItemsDto}. */
    public record SaveOrderItemsRequest(
            @OneOf({"percentage", "fixed_amount"}) String transactionDiscountType,
            @DecimalMin(value = "0", message = MIN0) Double transactionDiscountAmount,
            String discountReason,
            @NotNull(message = ARR) @Valid List<OrderLineRequest> lines,
            Double expectedVersion,
            Double guestCount,
            String partnerId,
            String overrideById,
            Double transactionDiscountPercent,
            // ADR-S113: the price list the cashier chose; null = none any more, left out = as it was
            String pricelistId,
            // the manager who agreed that items leave the sale, where the company asks for one
            String removalApprovedById,
            String removalPin) {}

    /** {@code AddOrderItemsDto}. */
    public record AddOrderItemsRequest(
            @NotNull(message = ARR) @Valid List<OrderLineRequest> lines,
            Boolean sendToKitchen,
            Double guestCount,
            String overrideById,
            Double transactionDiscountPercent) {}

    /** {@code VoidOrderItemDto}. */
    public record VoidOrderItemRequest(
            @NotNull(message = STR) String reason,
            @DecimalMin(value = "0", message = MIN0) Double quantity,
            String overrideById,
            String overridePin) {}

    /** {@code CancelOrderDto}. */
    public record CancelOrderRequest(String reason, String overrideById, String overridePin) {}

    /** {@code MoveTableDto}. */
    public record MoveTableRequest(@NotNull(message = STR) String targetTableId) {}

    /** {@code MergeOrderDto}. */
    public record MergeOrderRequest(@NotNull(message = STR) String sourceOrderId) {}

    /** {@code FireKitchenDto}. */
    /** {@code course}: that course (and lines without one); {@code uncoursedOnly} (#111): lines without a course only. */
    public record FireKitchenRequest(Double course, Boolean uncoursedOnly) {}

    /** {@code GenerateInvoiceDto}. */
    public record GenerateInvoiceRequest(
            String cashSessionId,
            Double expectedVersion,
            String approvalToken,
            @DecimalMin(value = "0", message = MIN0) Double expectedTotal,
            String overridePin,
            @OneOf({"cash", "card", "mobile_money", "mixed", "credit"}) String paymentMode,
            String paymentTermId,
            Double transactionDiscountPercent,
            @OneOf({"percentage", "fixed_amount"}) String transactionDiscountType,
            @DecimalMin(value = "0", message = MIN0) Double transactionDiscountAmount,
            String discountReason,
            String overrideById,
            // R-series: why a line goes for less than it costs (retail.belowCostRequiresApproval)
            String belowCostReason,
            String branchId,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String occurredAt) {}

    /**
     * ADR-S113: a manager approves a saved sale with a chosen price list as it stands. Without {@code managerId} the
     * user signed in at the till does. {@code expectedVersion}: the sale the manager saw.
     */
    public record ApproveSaleRequest(
            String managerId,
            String pin,
            @NotNull(message = ARR) List<@OneOf({"price_list", "price_change", "discount", "below_cost"}) String> kinds,
            String reason,
            @NotNull(message = NUM) Double expectedVersion) {}

    /** {@code QuoteOrderDto extends GenerateInvoiceDto}. */
    public record QuoteOrderRequest(
            String cashSessionId,
            // R-series: the bill's customer — pricelist prices and tax exemption (docs/spec/pos-retail.md)
            String partnerId,
            Double expectedVersion,
            String approvalToken,
            @DecimalMin(value = "0", message = MIN0) Double expectedTotal,
            String overridePin,
            @OneOf({"cash", "card", "mobile_money", "mixed", "credit"}) String paymentMode,
            String paymentTermId,
            Double transactionDiscountPercent,
            @OneOf({"percentage", "fixed_amount"}) String transactionDiscountType,
            @DecimalMin(value = "0", message = MIN0) Double transactionDiscountAmount,
            String discountReason,
            String overrideById,
            String branchId,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String occurredAt,
            @NotNull(message = ARR) @Valid List<OrderLineRequest> lines,
            // ADR-S099 (additive): what the cart will be sold as, so the quote carries any service charge.
            String tableId,
            @OneOf({"dine_in", "takeaway", "delivery"}) String orderType,
            // ADR-S113: the price list the cashier chose
            String pricelistId) {}

    /** {@code TenderDto}. */
    public record TenderRequest(
            String accountId,
            @NotNull(message = "method must be one of the following values: cash, bank, card, mobile_money, store_credit,"
                    + " gift_card")
            @OneOf({"cash", "bank", "card", "mobile_money", "store_credit", "gift_card"}) String method,
            @NotNull(message = NUM) @Positive(message = POSITIVE) Double amount,
            String reference,
            // ADR-S106 (optional): the currency the customer handed over, how much of it, and the till rate shown.
            // amount stays what this tender pays of the bill in the company's currency.
            @Pattern(regexp = "^[A-Za-z]{3}$", message = "tenderCurrency must be a 3-letter currency code")
            String tenderCurrency,
            @Positive(message = "tenderAmount must be a positive number") java.math.BigDecimal tenderAmount,
            String rateId) {}

    /** ADR-S106: one leg of the change, in the company's currency or in a till currency that may be given out. */
    public record ChangeLegRequest(
            @NotNull(message = "currency must be a string")
            @Pattern(regexp = "^[A-Za-z]{3}$", message = "currency must be a 3-letter currency code") String currency,
            @NotNull(message = NUM) @Positive(message = POSITIVE) java.math.BigDecimal amount,
            String rateId) {}

    /** {@code ReceivePaymentDto}. */
    public record ReceivePaymentRequest(
            @DecimalMin(value = "0", message = MIN0) Double expectedTotal,
            String approvalToken,
            @Valid List<TenderRequest> tenders,
            @OneOf({"cash", "bank", "card", "mobile_money"}) String paymentMethod,
            Double amountTendered,
            String cashSessionId,
            Boolean allowPartial,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String occurredAt,
            @Valid TipRequest tip,
            @Valid List<ChangeLegRequest> change) {}

    /** ADR-S100: a tip taken with the payment (not revenue; never on the invoice). */
    public record TipRequest(
            @NotNull(message = NUM) @Positive(message = POSITIVE) Double amount,
            @NotNull(message = "method must be one of the following values: cash, card, mobile_money, bank")
            @OneOf({"cash", "card", "mobile_money", "bank"}) String method,
            String accountId,
            String staffUserId) {}

    /** {@code SettleCreditDto}. */
    public record SettleCreditRequest(String partnerId, String notes) {}

    /** {@code WriteOffDto}. */
    public record WriteOffRequest(@NotNull(message = STR) String reason) {}

    /** {@code RefundLineDto}. */
    public record RefundLineRequest(
            @NotNull(message = STR) String lineId,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = MIN0) java.math.BigDecimal quantity) {}

    /** {@code RefundInvoiceDto}. */
    public record RefundInvoiceRequest(
            String approvalToken,
            String overridePin,
            @NotNull(message = "stockDisposition must be one of the following values: restock, waste, no_return")
            @OneOf({"restock", "waste", "no_return"}) String stockDisposition,
            String reason,
            @NotNull(message = STR) String overrideById,
            String cashSessionId,
            @Valid List<RefundLineRequest> lines,
            // R-series: original (default) or store_credit (exchange flow).
            @OneOf({"original", "store_credit"}) String refundTo,
            // ADR-S106: how cash taken in another currency goes back (default: the company's setting).
            @OneOf({"base_original", "tender_original", "tender_current"}) String refundPolicy) {}
}
