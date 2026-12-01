package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosFiscalService;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** R-series (docs/spec/pos-retail.md "EFRIS"): fiscal status and recovery of POS invoices. */
@RestController
@RequestMapping("/pos")
public class PosFiscalController {

    /** Manual reconciliation of an operation whose outcome is unknown. */
    public record ResolveFiscalRequest(
            @NotNull(message = "resolution must be one of the following values: issued, not_received")
            @OneOf({"issued", "not_received"}) String resolution,
            String fiscalNumber,
            String externalRef,
            @NotBlank(message = "note should not be empty") String note) {}

    private final PosFiscalService fiscal;

    public PosFiscalController(PosFiscalService fiscal) {
        this.fiscal = fiscal;
    }

    @GetMapping("/invoices/{id}/fiscal")
    @RequirePermissions(Permissions.POS__READ)
    public List<Map<String, Object>> operations(@PathVariable String id) {
        return fiscal.operations(id);
    }

    @PostMapping("/invoices/{id}/fiscal/retry")
    @Idempotent
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public List<Map<String, Object>> retry(@PathVariable String id) {
        return fiscal.retry(id);
    }

    @PostMapping("/invoices/{id}/fiscal/{fiscalId}/resolve")
    @Idempotent
    @RequirePermissions(Permissions.POS__OVERRIDE)
    public Map<String, Object> resolve(@PathVariable String id, @PathVariable String fiscalId,
            @Valid @RequestBody ResolveFiscalRequest dto) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resolution", dto.resolution());
        in.put("note", dto.note());
        if (dto.fiscalNumber() != null) {
            in.put("fiscalNumber", dto.fiscalNumber());
        }
        if (dto.externalRef() != null) {
            in.put("externalRef", dto.externalRef());
        }
        return fiscal.resolve(id, fiscalId, in);
    }

    @GetMapping("/fiscal/queue")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> queue(@RequestParam(required = false) String status) {
        return fiscal.queue(status);
    }
}
