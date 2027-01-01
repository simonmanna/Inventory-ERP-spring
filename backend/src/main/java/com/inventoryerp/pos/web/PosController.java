package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.OBJ;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.accounting.application.PosPaymentMethodService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.Throttle;
import com.inventoryerp.pos.application.PosOverridesService;
import com.inventoryerp.pos.application.PosSettingsService;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /pos} terminal settings, approvals, payment accounts and lookup (part of {@code pos.controller.ts}). */
@RestController
@RequestMapping("/pos")
public class PosController {

    public record UpdatePosSettingsRequest(
            @OneOf({"cafe", "retail", "rental", "restaurant", "takeaway", "bar", "erp", "hotel"}) String posMode,
            Boolean sharedDrawer,
            // Whether the cash of the tills goes to a bank (absent = yes); off = no bank is named at the tills.
            Boolean tillBanking,
            // Whether a manager approves a shift handover with a PIN (absent = yes), and whether that may be the one who
            // hands over or takes over the till (absent = no).
            Boolean handoverNeedsManager,
            Boolean handoverCashierMayApprove,
            @OneOf({"offline", "online"}) String connectionMode,
            Boolean showClosingAmounts,
            // Sidebar visibility of optional Point of Sale pages (web only; absent = shown).
            Boolean showDashboard,
            Boolean showKitchenDisplay,
            Boolean showKitchenReports,
            // ADR-S098: per-organisation capability overrides ({} = mode defaults).
            Map<String, Object> capabilities,
            // ADR-S099: restaurant service charge (partial patches merge into the stored setting).
            @Valid ServiceChargeSettings serviceCharge,
            // R-series: retail till settings (partial patches merge into the stored setting).
            @Valid RetailSettingsRequest retail,
            // ADR-S106: tills that take other currencies (partial patches merge into the stored setting).
            @Valid MultiCurrencySettingsRequest multiCurrency) {}

    /**
     * ADR-S106 {@code multiCurrency} setting: how a refund of a sale paid in another currency may be paid out, and from
     * which age on a till shows its rate as an old one (hours, 0 = never).
     */
    public record MultiCurrencySettingsRequest(
            List<@OneOf({"base_original", "tender_original", "tender_current"}) String> refundPolicies,
            @OneOf({"base_original", "tender_original", "tender_current"}) String defaultRefundPolicy,
            @Min(value = 0, message = "multiCurrency.rateOldAfterHours must not be less than 0")
            @Max(value = 720, message = "multiCurrency.rateOldAfterHours must not be greater than 720")
            Integer rateOldAfterHours) {}

    /** R-series {@code retail} setting (docs/spec/pos-retail.md); every field optional. */
    public record RetailSettingsRequest(
            @Valid CashRoundingSettings cashRounding,
            @OneOf({"off", "prompt", "required"}) String serialCapture,
            @OneOf({"auto", "prompt"}) String lotCapture,
            @OneOf({"allow", "warn", "block"}) String expiredStock,
            @Valid ScaleBarcodeSettings scaleBarcode,
            @Min(value = 1, message = "retail.returnWindowDays must not be less than 1")
            @Max(value = 3650, message = "retail.returnWindowDays must not be greater than 3650") Integer returnWindowDays,
            Boolean refundToStoreCredit,
            Boolean noSaleRequiresApproval,
            // a sale below cost needs a manager's approval and a reason
            Boolean belowCostRequiresApproval,
            // ADR-S113: and so does one below the smallest margin the company set (its margin floors)
            Boolean minimumMarginRequiresApproval,
            Boolean autoPrintReceipt,
            Boolean taxExemptCustomers,
            @OneOf({"off", "store_credit", "any"}) String noReceiptReturns,
            // taking items off a sale, or giving up a parked one, needs a manager's PIN
            Boolean removalsRequireApproval,
            // the till goes back to its PIN screen after this many minutes without a touch; empty = never
            @Min(value = 1, message = "retail.idleLockMinutes must not be less than 1")
            @Max(value = 240, message = "retail.idleLockMinutes must not be greater than 240") Integer idleLockMinutes,
            // only a device registered under Point of Sale > Devices may take a payment
            Boolean registeredTillsOnly) {}

    /** {@code retail.cashRounding}: increment 0 = off. */
    public record CashRoundingSettings(
            @DecimalMin(value = "0", message = "retail.cashRounding.increment must not be less than 0")
            @DecimalMax(value = "100000", message = "retail.cashRounding.increment must not be greater than 100000")
            BigDecimal increment,
            @OneOf({"nearest", "down", "up"}) String mode,
            @OneOf({"cash", "all"}) String appliesTo) {}

    /** {@code retail.scaleBarcode}: in-store EAN-13 scale labels. */
    public record ScaleBarcodeSettings(
            Boolean enabled,
            List<@jakarta.validation.constraints.Pattern(regexp = "\\d{1,3}",
                    message = "retail.scaleBarcode.prefixes must be 1-3 digits") String> prefixes,
            @Min(value = 1, message = "retail.scaleBarcode.itemDigits must not be less than 1")
            @Max(value = 8, message = "retail.scaleBarcode.itemDigits must not be greater than 8") Integer itemDigits,
            @Min(value = 1, message = "retail.scaleBarcode.valueDigits must not be less than 1")
            @Max(value = 8, message = "retail.scaleBarcode.valueDigits must not be greater than 8") Integer valueDigits,
            @OneOf({"weight", "price"}) String valueType,
            @Min(value = 0, message = "retail.scaleBarcode.valueDecimals must not be less than 0")
            @Max(value = 4, message = "retail.scaleBarcode.valueDecimals must not be greater than 4") Integer valueDecimals) {}

    /** ADR-S099 {@code serviceCharge} setting; every field optional. {@code taxId} "" = the default sales tax. */
    public record ServiceChargeSettings(
            Boolean enabled,
            @DecimalMin(value = "0", message = "serviceCharge.percent must not be less than 0")
            @DecimalMax(value = "100", message = "serviceCharge.percent must not be greater than 100") BigDecimal percent,
            Boolean taxable,
            @Size(max = 60, message = "serviceCharge.label must be shorter than or equal to 60 characters") String label,
            @OneOf({"dine_in", "all"}) String appliesTo,
            String taxId) {}

    public record OperationApprovalRequest(
            @NotNull(message = STR) String managerId,
            @NotNull(message = STR) String pin,
            @NotNull(message = STR) String operationKey,
            @NotNull(message = STR) String endpoint,
            @NotNull(message = OBJ) Map<String, Object> payload,
            @OneOf({"discount", "price_change", "below_cost", "price_list", "void", "manual_refund", "write_off"})
            String overrideKind) {}

    private final PosSettingsService settings;
    private final PosOverridesService overrides;
    private final PosPaymentMethodService paymentMethods;

    public PosController(PosSettingsService settings, PosOverridesService overrides,
            PosPaymentMethodService paymentMethods) {
        this.settings = settings;
        this.overrides = overrides;
        this.paymentMethods = paymentMethods;
    }

    @GetMapping("/settings")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> getSettings() {
        return settings.getTillSettings();
    }

    @PostMapping("/operation-approval")
    @ResponseStatus(HttpStatus.CREATED)
    @Throttle(limit = 10, ttlMs = 60_000)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> operationApproval(@Valid @RequestBody OperationApprovalRequest dto) {
        return overrides.authorizeOperation(dto.managerId(), dto.pin(), dto.operationKey(), dto.endpoint(),
                dto.payload(), dto.overrideKind());
    }

    @GetMapping("/payment-accounts")
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public List<Map<String, Object>> paymentAccounts() {
        return settings.paymentAccounts();
    }

    @GetMapping("/payment-methods")
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public List<Map<String, Object>> listPaymentMethods() {
        return paymentMethods.terminalPaymentMethods().stream().map(PosPaymentMethodService.View::toMap).toList();
    }

    @PatchMapping("/settings")
    @RequirePermissions(Permissions.SETTING__UPDATE)
    public Map<String, Object> updateSettings(@Valid @RequestBody UpdatePosSettingsRequest dto) {
        return settings.updatePosSettings(PosDtos.data(dto));
    }

    @GetMapping("/lookup")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> lookup(@RequestParam(required = false) String sku) {
        return settings.findBySku(sku);
    }
}
