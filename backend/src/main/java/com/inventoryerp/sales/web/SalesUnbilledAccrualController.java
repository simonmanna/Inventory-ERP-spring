package com.inventoryerp.sales.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.sales.application.SalesUnbilledAccrualService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-S094 C7b (AD-3): the period-end accrual of revenue for goods delivered but not invoiced. Reading needs
 * {@code report:accounting}; posting needs {@code journal_entry:post} and cancelling {@code journal_entry:reverse}.
 * Both commands post journal entries, so an Idempotency-Key is required.
 */
@RestController
@RequestMapping("/sales/unbilled-accruals")
public class SalesUnbilledAccrualController {

    private static final String DATE = "\\d{4}-\\d{2}-\\d{2}";

    private final SalesUnbilledAccrualService accruals;

    public SalesUnbilledAccrualController(SalesUnbilledAccrualService accruals) {
        this.accruals = accruals;
    }

    /** Accrue the revenue of goods delivered but not invoiced by the end of {@code periodEnd}. */
    public record AccrueRequest(
            @NotBlank @Pattern(regexp = DATE, message = "periodEnd must be a date (YYYY-MM-DD)") String periodEnd,
            @Pattern(regexp = DATE, message = "reverseOn must be a date (YYYY-MM-DD)") String reverseOn,
            @Size(max = 500) String notes) {}

    /** Cancel an accrual (both its entries are reversed). */
    public record CancelRequest(@NotBlank @Size(max = 500) String reason) {}

    @GetMapping
    @RequirePermissions(Permissions.REPORT__ACCOUNTING)
    public List<Map<String, Object>> list() {
        return accruals.list();
    }

    @GetMapping("/preview")
    @RequirePermissions(Permissions.REPORT__ACCOUNTING)
    public Map<String, Object> preview(@RequestParam String periodEnd) {
        return accruals.preview(periodEnd);
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.REPORT__ACCOUNTING)
    public Map<String, Object> get(@PathVariable String id) {
        return accruals.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true)
    @RequirePermissions(Permissions.JOURNAL_ENTRY__POST)
    public Map<String, Object> accrue(@Valid @RequestBody AccrueRequest in) {
        return accruals.accrue(in.periodEnd(), in.reverseOn(), in.notes());
    }

    @PostMapping("/{id}/cancel")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.JOURNAL_ENTRY__REVERSE)
    public Map<String, Object> cancel(@PathVariable String id, @Valid @RequestBody CancelRequest in) {
        return accruals.cancel(id, in.reason());
    }
}
