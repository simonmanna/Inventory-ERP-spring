package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfActionService;
import com.inventoryerp.performance.application.PerfActionService.Filter;
import com.inventoryerp.performance.web.PerfRequests.ActionChangeRequest;
import com.inventoryerp.performance.web.PerfRequests.ActionRequest;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance/actions}: corrective actions (EVA-5). */
@RestController
@RequestMapping("/performance/actions")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfActionController {

    private final PerfActionService actions;

    public PerfActionController(PerfActionService actions) {
        this.actions = actions;
    }

    @GetMapping
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public PageResult<Map<String, Object>> list(
            @RequestParam(required = false) @OneOf(value = {"open", "overdue", "done", "cancelled"},
                    message = "must be one of the following values: open, overdue, done, cancelled") String status,
            @RequestParam(required = false) String ownerId,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "must not be less than 1") int page,
            @RequestParam(defaultValue = "25") @Min(value = 1, message = "must not be less than 1")
            @Max(value = 200, message = "must not be greater than 200") int pageSize) {
        return actions.list(new Filter(status, ownerId, mine, search), page, pageSize);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> create(@Valid @RequestBody ActionRequest b) {
        return actions.create(b.goalId(), b.toInput());
    }

    /** The manager changes everything; the owner of the action only reports it done. The service decides. */
    @PatchMapping("/{id}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__MANAGE,
        Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody ActionChangeRequest b) {
        return actions.update(id, b.toInput());
    }
}
