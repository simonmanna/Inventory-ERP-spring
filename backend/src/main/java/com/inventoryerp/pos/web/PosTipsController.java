package com.inventoryerp.pos.web;

import static com.inventoryerp.pos.web.PosDtos.NUM;
import static com.inventoryerp.pos.web.PosDtos.POSITIVE;
import static com.inventoryerp.pos.web.PosDtos.STR;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosTipsService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** ADR-S100 (post-parity, owner-approved 2026-11-30): a shift's tips and their pay-out to staff from the drawer. */
@RestController
@RequestMapping("/pos/tips")
public class PosTipsController {

    /** Pay tips out of the shift's drawer cash. */
    public record TipPayoutRequest(
            @NotNull(message = STR) String cashSessionId,
            @NotNull(message = NUM) @Positive(message = POSITIVE) BigDecimal amount,
            @Size(max = 200, message = "reason must be shorter than or equal to 200 characters") String reason,
            String staffUserId) {}

    /** Wave C: reverse a tip (mistake or charge-back). */
    public record TipReverseRequest(
            @Size(max = 200, message = "reason must be shorter than or equal to 200 characters") String reason) {}

    private final PosTipsService tips;

    public PosTipsController(PosTipsService tips) {
        this.tips = tips;
    }

    @GetMapping
    @RequirePermissions(Permissions.CASH_SESSION__READ)
    public Map<String, Object> summary(@RequestParam String cashSessionId) {
        return tips.summary(cashSessionId);
    }

    /** 200 like {@code POST /cash-sessions/movement}, the drawer movement it records. */
    @PostMapping("/payout")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.CASH_SESSION__CASH_OUT)
    public Map<String, Object> payout(@Valid @RequestBody TipPayoutRequest dto) {
        return tips.payout(dto.cashSessionId(), dto.amount(), dto.reason(), dto.staffUserId());
    }

    /** 200 like the pay-out: a reversal is a drawer movement or a mirrored journal entry on the tip's open shift. */
    @PostMapping("/{id}/reverse")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.CASH_SESSION__CASH_OUT)
    public Map<String, Object> reverse(@PathVariable String id, @Valid @RequestBody(required = false) TipReverseRequest dto) {
        return tips.reverse(id, dto == null ? null : dto.reason());
    }
}
