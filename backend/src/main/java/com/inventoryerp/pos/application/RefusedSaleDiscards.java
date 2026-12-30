package com.inventoryerp.pos.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * A sale the server refused and the till still holds is given up by a manager. The till deletes its copy only after this
 * was recorded: who gave it up, who approved, why, and what the sale was.
 */
@Service
public class RefusedSaleDiscards {

    /** The sale as the till holds it; {@code operationKey} is the key it was sent under. */
    public record Input(String operationKey, String endpoint, String label, BigDecimal amount, String recordedAt,
            String refusal, String reason, Map<String, Object> sale, String managerId, String pin) {}

    private final PosOverridesService overrides;
    private final AuditService audit;

    public RefusedSaleDiscards(PosOverridesService overrides, AuditService audit) {
        this.overrides = overrides;
        this.audit = audit;
    }

    public Map<String, Object> record(Input in) {
        if (in.reason() == null || in.reason().isBlank()) {
            throw ApiException.badRequest("A reason is required");
        }
        PosOverridesService.Manager manager = overrides.verifyPinForOverride(in.managerId(), in.pin(), "discard_sale");
        audit.record(AuditInput.of("PosRefusedSale", in.operationKey(), "delete", Obj.of("endpoint", in.endpoint(), "label",
                in.label(), "amount", PosSql.js(in.amount()), "recordedAt", in.recordedAt(), "refusal", in.refusal(),
                "sale", withoutSecrets(in.sale())), Obj.of("reason", in.reason().trim(), "approvedById", manager.id())));
        return Obj.of("recorded", true);
    }

    /** The lines and the money of the sale; never a PIN or an approval token the till may still have had with it. */
    private static Map<String, Object> withoutSecrets(Map<String, Object> sale) {
        return sale == null ? null : Obj.of("lines", sale.get("lines"), "tenders", sale.get("tenders"), "change",
                sale.get("change"), "partnerId", sale.get("partnerId"), "cashSessionId", sale.get("cashSessionId"),
                "expectedTotal", sale.get("expectedTotal"), "settleMode", sale.get("settleMode"), "notes",
                sale.get("notes"));
    }
}
