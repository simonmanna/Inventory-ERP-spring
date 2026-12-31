package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.NUM;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosShiftService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /pos/shift} (port of {@code pos-shift.controller.ts}). */
@RestController
@RequestMapping("/pos/shift")
public class PosShiftController {

    static final String MIN0 = "must not be less than 0";

    /** {@code HandoverBody}. */
    public record HandoverRequest(
            @NotNull(message = STR) String cashRegisterId,
            @NotNull(message = NUM) @DecimalMin(value = "0", message = MIN0) BigDecimal closingCounted,
            @NotNull(message = STR) String incomingUserId,
            @NotNull(message = STR) String incomingPin,
            // needed unless the company switched it off (POS Settings, handoverNeedsManager)
            String approvedById,
            String managerPin,
            String varianceReason,
            @DecimalMin(value = "0", message = MIN0) BigDecimal openingFloat,
            String notes,
            Map<String, Object> closingDenomination,
            Map<String, Object> closingAccounts,
            Map<String, Object> uncountedAccounts,
            // ADR-S106: the count of each drawer of another currency; the incoming cashier opens with these.
            @Valid List<CurrencyCount> closingCurrencies) {}

    /** ADR-S106: the count of one drawer of another currency ({@code denomination}: face value → count). */
    public record CurrencyCount(
            @NotNull(message = "currency must be a string") String currency,
            @NotNull(message = "counted " + NUM) @DecimalMin(value = "0", message = "counted " + MIN0)
            BigDecimal counted,
            Map<String, Object> denomination) {}

    private final PosShiftService svc;

    public PosShiftController(PosShiftService svc) {
        this.svc = svc;
    }

    @PostMapping("/handover")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__CLOSE_SESSION)
    public Map<String, Object> handover(@Valid @RequestBody HandoverRequest b) {
        return svc.handover(b.cashRegisterId(), b.closingCounted(), b.incomingUserId(), b.incomingPin(),
                b.approvedById(), b.managerPin(), b.varianceReason(), b.openingFloat(), b.notes(),
                b.closingDenomination(), b.closingAccounts(), b.uncountedAccounts(), counts(b.closingCurrencies()));
    }

    private static List<Map<String, Object>> counts(List<CurrencyCount> rows) {
        if (rows == null) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (CurrencyCount c : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("currency", c.currency());
            m.put("counted", c.counted());
            m.put("denomination", c.denomination());
            out.add(m);
        }
        return out;
    }
}
