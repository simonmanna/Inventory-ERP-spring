package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.NUM;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosLoyaltyService;
import com.inventoryerp.pos.application.PosTabPaymentService;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /pos/loyalty} (port of {@code pos-loyalty.controller.ts}). */
@RestController
@RequestMapping("/pos/loyalty")
public class PosLoyaltyController {

    static final String MIN0 = "must not be less than 0";
    static final String MIN1 = "must not be less than 1";
    static final String MIN001 = "must not be less than 0.01";

    /** {@code EarnPointsDto}. */
    public record EarnPointsRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = STR) String documentId,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = MIN0) Double amount,
            String reason) {}

    /** {@code RedeemPointsDto}. */
    public record RedeemPointsRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = NUM) @DecimalMin(value = "1", message = MIN1) Double points,
            String documentId) {}

    /** {@code IssueCreditDto}. */
    public record IssueCreditRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = NUM) @DecimalMin(value = "0.01", message = MIN001) BigDecimal amount,
            @NotNull(message = STR) String source,
            @NotNull(message = STR) String fundingAccountId,
            String notes) {}

    /** {@code RedeemCreditDto}. */
    public record RedeemCreditRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = NUM) @DecimalMin(value = "0.01", message = MIN001) BigDecimal amount,
            String documentId) {}

    /** {@code ChargeTabDto}. */
    public record ChargeTabRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = STR) String documentId,
            @NotNull(message = NUM) @DecimalMin(value = "0.01", message = MIN001) BigDecimal amount,
            String reason) {}

    /** {@code SettleTabDto}. */
    public record SettleTabRequest(
            @NotNull(message = STR) String partnerId,
            @NotNull(message = NUM) @DecimalMin(value = "0.01", message = MIN001) BigDecimal amount,
            String paymentId,
            String reason,
            // Readiness 2026-12-08: the tender of the payment (default cash, in the caller's open shift).
            @OneOf({"cash", "card", "mobile_money", "bank"}) String method,
            String accountId,
            String reference,
            String cashSessionId) {}

    /** {@code OpenTabDto}. */
    public record OpenTabRequest(
            @NotNull(message = STR) String partnerId,
            Double creditLimit,
            String cashSessionId) {}

    private final PosLoyaltyService svc;
    private final PosTabPaymentService tabPayments;

    public PosLoyaltyController(PosLoyaltyService svc, PosTabPaymentService tabPayments) {
        this.svc = svc;
        this.tabPayments = tabPayments;
    }

    @GetMapping("/program")
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> getProgram() {
        return svc.getProgram();
    }

    @PostMapping("/program/ensure")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> ensure() {
        return svc.ensureProgram();
    }

    @GetMapping("/balance/{partnerId}")
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> balance(@PathVariable String partnerId) {
        return svc.getBalance(partnerId);
    }

    @GetMapping("/earned/{partnerId}")
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> earned(@PathVariable String partnerId) {
        return svc.getEarnedLifetime(partnerId);
    }

    /**
     * R-series (audit P1-4, deviation from Nest's {@code pos:checkout}): a manual points award is a back-office
     * adjustment ({@code partner:update}); a sale earns its points at settle. A document already awarded is not
     * awarded twice.
     */
    @PostMapping("/earn")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(keepStatus = true)
    @RequirePermissions(Permissions.PARTNER__UPDATE)
    public Map<String, Object> earn(@Valid @RequestBody EarnPointsRequest dto) {
        return svc.earnManual(dto.partnerId(), dto.documentId(), dto.amount(), dto.reason());
    }

    /**
     * Accounting Wave D4 (deviation: Nest has no idempotency here): redeeming points issues store credit with a
     * journal, so the route requires an {@code Idempotency-Key}; a retried request replays instead of redeeming twice.
     */
    @PostMapping("/redeem")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> redeem(@Valid @RequestBody RedeemPointsRequest dto) {
        return svc.redeemPoints(dto.partnerId(), dto.points(), dto.documentId());
    }

    @GetMapping("/credit/{partnerId}")
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> credit(@PathVariable String partnerId) {
        return svc.getCredit(partnerId);
    }

    /** Accounting Wave D4 (deviation from Nest): a money route, so it requires an {@code Idempotency-Key}. */
    @PostMapping("/credit/issue")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> issueCredit(@Valid @RequestBody IssueCreditRequest dto) {
        return svc.issueCredit(dto.partnerId(), dto.amount(), dto.source(), dto.fundingAccountId(), dto.notes());
    }

    /**
     * R-series (audit P2-16): spending store credit outside a sale is a manager adjustment ({@code pos:override}).
     * Accounting Wave D4 (deviation from Nest): it writes the liability off, so it requires an {@code Idempotency-Key}.
     */
    @PostMapping("/credit/redeem")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> redeemCredit(@Valid @RequestBody RedeemCreditRequest dto) {
        return svc.redeemCredit(dto.partnerId(), dto.amount(), dto.documentId());
    }

    @GetMapping("/tab/{partnerId}")
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> tab(@PathVariable String partnerId) {
        return svc.getTab(partnerId);
    }

    @PostMapping("/tab/open")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PARTNER__READ)
    public Map<String, Object> openTab(@Valid @RequestBody OpenTabRequest dto) {
        return svc.openTab(dto.partnerId(), dto.creditLimit(), dto.cashSessionId());
    }

    @PostMapping("/tab/charge")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(keepStatus = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> chargeTab(@Valid @RequestBody ChargeTabRequest dto) {
        return svc.chargeTab(dto.partnerId(), dto.documentId(), dto.amount(), dto.reason());
    }

    /**
     * Readiness 2026-12-08 (finding 5, owner decision; deviation from Nest): a tab payment is a real receipt in the
     * caller's open shift ({@link PosTabPaymentService}), so it needs an {@code Idempotency-Key} like every money route.
     */
    @PostMapping("/tab/settle")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> settleTab(@Valid @RequestBody SettleTabRequest dto) {
        return tabPayments.settle(dto.partnerId(), dto.amount(), new PosTabPaymentService.Tender(dto.method(),
                dto.accountId(), dto.reference(), dto.cashSessionId()), dto.reason());
    }
}
