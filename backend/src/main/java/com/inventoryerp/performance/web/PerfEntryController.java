package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfEntryService;
import com.inventoryerp.performance.web.PerfRequests.EntryRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance/goals/:goalId/entries}: typed-in figures (KPI-5). Every change answers with the new list. */
@RestController
@RequestMapping("/performance/goals/{goalId}/entries")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
public class PerfEntryController {

    private final PerfEntryService entries;

    public PerfEntryController(PerfEntryService entries) {
        this.entries = entries;
    }

    @GetMapping
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> list(@PathVariable String goalId) {
        return entries.list(goalId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__MANAGE,
        Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> add(@PathVariable String goalId, @Valid @RequestBody EntryRequest b) {
        return entries.add(goalId, b.toInput());
    }

    @PatchMapping("/{entryId}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__MANAGE,
        Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> update(@PathVariable String goalId, @PathVariable String entryId,
            @Valid @RequestBody EntryRequest b) {
        return entries.update(goalId, entryId, b.toInput());
    }

    @DeleteMapping("/{entryId}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__MANAGE,
        Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> delete(@PathVariable String goalId, @PathVariable String entryId) {
        return entries.delete(goalId, entryId);
    }
}
