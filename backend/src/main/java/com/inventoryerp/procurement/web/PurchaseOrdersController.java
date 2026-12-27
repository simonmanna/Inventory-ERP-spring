package com.inventoryerp.procurement.web;

import com.inventoryerp.shared.validation.ArrayMinSize;
import static com.inventoryerp.procurement.web.ProcurementDtos.ARR;
import static com.inventoryerp.procurement.web.ProcurementDtos.DATE_MSG;
import static com.inventoryerp.procurement.web.ProcurementDtos.ISO_DATE;
import static com.inventoryerp.procurement.web.ProcurementDtos.MIN1;
import static com.inventoryerp.procurement.web.ProcurementDtos.NUM;
import static com.inventoryerp.procurement.web.ProcurementDtos.STR;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.procurement.application.PurchaseOrdersService;
import com.inventoryerp.procurement.application.PurchaseOrdersService.CreateInput;
import com.inventoryerp.procurement.application.PurchaseOrdersService.LineInput;
import com.inventoryerp.procurement.application.PurchaseOrdersService.ListQuery;
import com.inventoryerp.procurement.application.PurchaseOrdersService.PayInput;
import com.inventoryerp.procurement.application.PurchaseOrdersService.ReceiveInput;
import com.inventoryerp.procurement.application.PurchaseOrdersService.ReceiveLineInput;
import com.inventoryerp.procurement.application.PurchaseOrdersService.UpdateInput;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /procurement/purchase-orders} (port of {@code purchase-orders.controller.ts}). */
@RestController
@RequestMapping("/procurement/purchase-orders")
public class PurchaseOrdersController {

    /** {@code POLineDto}. */
    public record POLineRequest(
            String productId,
            @NotNull(message = STR) String description,
            @NotNull(message = NUM) @DecimalMin(value = "0.001", message = "must not be less than 0.001")
            BigDecimal quantity,
            String unitOfMeasureId,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = "must not be less than 0") BigDecimal unitPrice,
            String taxId,
            // Purchase readiness H10b (2026-11-27): a percentage; with taxId it must match the tax master.
            @DecimalMin(value = "0", message = "taxRate must not be less than 0")
            @DecimalMax(value = "100", message = "taxRate must not be greater than 100")
            BigDecimal taxRate,
            String notes,
            // ADR-S058: product variant (required for a product with variants).
            String variantId) {}

    /** {@code CreatePODto}. */
    public record CreatePORequest(
            @NotNull(message = STR) String partnerId,
            String branchId,
            String description,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String expectedDeliveryDate,
            String currencyCode,
            BigDecimal exchangeRate,
            @OneOf({"cash", "credit"}) String paymentType,
            String notes,
            String terms,
            String warehouseId,
            String requestId,
            @NotNull(message = ARR) @ArrayMinSize(1) List<@Valid POLineRequest> lines,
            String departmentId) {}

    /** {@code ReceiveLineDto}. */
    public record ReceiveLineRequest(
            String purchaseOrderLineId,
            String productId,
            @NotNull(message = STR) String description,
            @NotNull(message = NUM) @DecimalMin(value = "0.001", message = "must not be less than 0.001")
            BigDecimal quantity,
            BigDecimal unitCost,
            String batchNumber,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String expiryDate,
            String notes,
            // ADR-S058: variant of a free receipt line (a PO line's own variant wins).
            String variantId,
            // IIP E7 (deviation: not in Nest's ReceiveLineDto): one serial number per base unit received.
            @Size(max = 10000) List<@NotBlank String> serialNumbers) {}

    /** {@code ReceivePODto}. */
    public record ReceivePORequest(
            @NotNull(message = STR) String warehouseId,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String receivedAt,
            String notes,
            @NotNull(message = ARR) @ArrayMinSize(1) List<@Valid ReceiveLineRequest> lines) {}

    /** {@code PayPODto}. */
    public record PayPORequest(
            @DecimalMin(value = "0.01", message = "must not be less than 0.01") BigDecimal amount,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String paidAt,
            String reference,
            String notes,
            /* How the supplier was paid (deviation: Nest knows cash and bank only); when is the order's paymentType. */
            @OneOf({"cash", "bank", "mobile_money", "cheque"}) String method,
            String cashRegisterId,
            /* FX-3: the payment-date rate for a foreign PO (else the rate table). */
            @jakarta.validation.constraints.Positive(message = "exchangeRate must be a positive number")
            BigDecimal exchangeRate,
            /* Purchase readiness H7: the supplier's verified bank account a bank transfer goes to. */
            String supplierBankAccountId,
            /* The bank account or mobile-money wallet the money leaves (else the one mapped for the method). */
            String accountId,
            /* ADR-S106 section 21: cash of another currency handed over, and the company's own cash that came back. */
            String tenderCurrency,
            @jakarta.validation.constraints.Positive(message = "tenderAmount must be a positive number")
            BigDecimal tenderAmount,
            @DecimalMin(value = "0", message = "changeAmount must not be less than 0") BigDecimal changeAmount) {}

    /** {@code UpdatePODto}. */
    public record UpdatePORequest(
            String description,
            @Pattern(regexp = ISO_DATE, message = DATE_MSG) String expectedDeliveryDate,
            String notes,
            String terms) {}

    private final PurchaseOrdersService svc;

    public PurchaseOrdersController(PurchaseOrdersService svc) {
        this.svc = svc;
    }

    @GetMapping
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__READ)
    public Map<String, Object> list(@RequestParam(required = false) String page,
            @RequestParam(required = false) String pageSize, @RequestParam(required = false) String search,
            @RequestParam(required = false) String status, @RequestParam(required = false) String paymentType,
            @RequestParam(required = false) String paymentStatus, @RequestParam(required = false) String partnerId,
            @RequestParam(required = false) String dateFrom, @RequestParam(required = false) String dateTo,
            @RequestParam(required = false) String toPay, @RequestParam(required = false) String paymentState) {
        int p = ProcurementDtos.parseInt(page, 1);
        int ps = ProcurementDtos.parseInt(pageSize, 25);
        return svc.list(new ListQuery(status, paymentType, paymentStatus, partnerId, search, p, ps, dateFrom, dateTo,
                "true".equals(toPay), paymentState));
    }

    /** Additive: the bank accounts and mobile-money wallets a payment can leave, for the Pay screen. */
    @GetMapping("/payment-accounts")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__PAY)
    public List<Map<String, Object>> paymentAccounts() {
        return svc.paymentAccounts();
    }

    /** Additive (ADR-S106 section 21): the currencies a cash payment out of a register's open shift can be made in. */
    @GetMapping("/payment-currencies")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__PAY)
    public Map<String, Object> paymentCurrencies(@RequestParam(required = false) String cashRegisterId) {
        return svc.paymentCurrencies(cashRegisterId == null || cashRegisterId.isBlank() ? null : cashRegisterId);
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__READ)
    public Map<String, Object> findOne(@PathVariable String id) {
        return svc.findOne(id);
    }

    /** Gap fix h06-F6 (additive): the server's payable figures for the Pay screen. */
    @GetMapping("/{id}/payable")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__READ)
    public Map<String, Object> payable(@PathVariable String id) {
        return svc.payable(id);
    }

    /** Step 1: register a purchase order. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__CREATE)
    public Map<String, Object> create(@Valid @RequestBody CreatePORequest dto) {
        return svc.create(new CreateInput(dto.partnerId(), dto.branchId(), dto.description(),
                dto.expectedDeliveryDate(), dto.currencyCode(), dto.exchangeRate(), dto.paymentType(), dto.notes(),
                dto.terms(), dto.warehouseId(), dto.requestId(), dto.lines().stream().map(l -> new LineInput(
                        l.productId(), l.description(), l.quantity(), l.unitOfMeasureId(), l.unitPrice(), l.taxId(),
                        l.taxRate(), l.notes(), l.variantId())).toList(), dto.departmentId()));
    }

    @PatchMapping("/{id}")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__UPDATE)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody UpdatePORequest dto) {
        return svc.update(id, new UpdateInput(dto.description(), dto.expectedDeliveryDate(), dto.notes(), dto.terms()));
    }

    /** Step 2: receive products against an active PO (idempotent: a retry must not receive twice). */
    @PostMapping("/{id}/receive")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__RECEIVE)
    public Map<String, Object> receive(@PathVariable String id, @Valid @RequestBody ReceivePORequest dto) {
        return svc.receive(id, new ReceiveInput(dto.warehouseId(), dto.receivedAt(), dto.notes(),
                dto.lines().stream().map(l -> new ReceiveLineInput(l.purchaseOrderLineId(), l.productId(),
                        l.description(), l.quantity(), l.unitCost(), l.batchNumber(), l.expiryDate(), l.notes(),
                        l.variantId(), l.serialNumbers()))
                        .toList()));
    }

    /** Step 3: record a payment made to the supplier for received goods. */
    @PostMapping("/{id}/pay")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__PAY)
    public Map<String, Object> pay(@PathVariable String id, @Valid @RequestBody PayPORequest dto) {
        return svc.pay(id, new PayInput(dto.amount(), dto.paidAt(), dto.reference(), dto.notes(), dto.method(),
                dto.cashRegisterId(), dto.exchangeRate(), dto.supplierBankAccountId(), dto.accountId(),
                dto.tenderCurrency(), dto.tenderAmount(), dto.changeAmount()));
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__CANCEL)
    public Map<String, Object> cancel(@PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        Object reason = body == null ? null : body.get("reason");
        if (reason != null && !(reason instanceof String)) {
            throw new IllegalStateException("Invalid value for PurchaseOrder.notes");
        }
        return svc.cancel(id, (String) reason);
    }

    @PostMapping("/{id}/activate")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__APPROVE)
    public Map<String, Object> activate(@PathVariable String id) {
        return svc.activate(id);
    }

    @DeleteMapping("/{id}")
    @RequirePermissions(Permissions.PROCUREMENT__PURCHASE_ORDER__DELETE)
    public Map<String, Object> remove(@PathVariable String id) {
        return svc.remove(id);
    }
}
