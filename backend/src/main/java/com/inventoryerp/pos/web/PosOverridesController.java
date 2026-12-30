package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.EMAIL;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.security.AuthUser;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.Throttle;
import com.inventoryerp.pos.application.PosOverridesService;
import com.inventoryerp.pos.application.RefusedSaleDiscards;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /pos/override} (port of {@code pos-overrides.controller.ts}). */
@RestController
@RequestMapping("/pos/override")
public class PosOverridesController {

    public record SetPinRequest(@NotNull(message = STR) String pin) {}

    public record VerifyPinRequest(@NotNull(message = STR) String pin) {}

    public record VerifyOverrideRequest(
            @Email(message = EMAIL) String email,
            String pin,
            String password,
            @NotNull(message = "must be one of the following values: discount, void, manual_refund")
            // R-series (docs/spec/pos-retail.md): price_change, the retail till's manual price approval; no_sale and
            // cash_out, opening the drawer without a sale and taking cash out of it; below_cost, selling for less than
            // cost; price_list, a price list chosen at the till (ADR-S113); discard_sale, giving up a refused sale
            @OneOf({"discount", "price_change", "below_cost", "price_list", "void", "manual_refund", "no_sale",
                    "cash_out", "discard_sale"})
            String overrideKind) {}

    /** A refused sale the till gives up, as the till holds it, with the manager who approves that. */
    public record DiscardRefusedSaleRequest(
            @NotNull(message = STR) String operationKey,
            @NotNull(message = STR) String reason,
            @NotNull(message = STR) String managerId,
            @NotNull(message = STR) String pin,
            String endpoint,
            String label,
            BigDecimal amount,
            String recordedAt,
            String refusal,
            Map<String, Object> sale) {}

    private final PosOverridesService svc;
    private final RefusedSaleDiscards discards;

    public PosOverridesController(PosOverridesService svc, RefusedSaleDiscards discards) {
        this.svc = svc;
        this.discards = discards;
    }

    /** Recorded before the till deletes its copy of a sale the server refused. */
    @PostMapping("/discard-refused-sale")
    @Throttle(limit = 30, ttlMs = 60_000)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> discardRefusedSale(@Valid @RequestBody DiscardRefusedSaleRequest dto) {
        return discards.record(new RefusedSaleDiscards.Input(dto.operationKey(), dto.endpoint(), dto.label(), dto.amount(),
                dto.recordedAt(), dto.refusal(), dto.reason(), dto.sale(), dto.managerId(), dto.pin()));
    }

    @PostMapping("/pin")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> setPin(AuthUser user, @Valid @RequestBody SetPinRequest dto) {
        if (user == null || user.sub() == null) {
            throw ApiException.badRequest("No user in context");
        }
        return svc.setPin(user.sub(), dto.pin());
    }

    @PostMapping("/verify")
    @ResponseStatus(HttpStatus.CREATED)
    @Throttle(limit = 10, ttlMs = 60_000)
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> verify(@Valid @RequestBody VerifyOverrideRequest dto) {
        return svc.verify(dto.email(), dto.pin(), dto.password(), dto.overrideKind());
    }

    @PostMapping("/verify-pin")
    @Throttle(limit = 30, ttlMs = 60_000)
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> verifyPin(AuthUser user, @Valid @RequestBody VerifyPinRequest dto) {
        if (user == null || user.sub() == null) {
            throw ApiException.badRequest("No user in context");
        }
        return svc.verifyCurrentUserPin(user.sub(), dto.pin());
    }
}
