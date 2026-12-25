package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfScorecardService;
import com.inventoryerp.performance.web.PerfRequests.CreateRequest;
import com.inventoryerp.performance.web.PerfRequests.GoalRequest;
import com.inventoryerp.performance.web.PerfRequests.ReasonRequest;
import com.inventoryerp.performance.web.PerfRequests.TargetChangeRequest;
import com.inventoryerp.performance.web.PerfRequests.UpdateRequest;
import com.inventoryerp.performance.web.PerfRequests.VersionRequest;
import com.inventoryerp.performance.web.PerfRequests.WithdrawRequest;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /performance/scorecards}: lists and the lifecycle of a scorecard (docs/spec/performance.md sections 9 and 10). The
 * permission opens the route; whose scorecard somebody may see or change is decided by the service (SEC-1, SEC-2). Not
 * part of the Nest contract.
 */
@RestController
@RequestMapping("/performance/scorecards")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfScorecardController {

    private final PerfScorecardService scorecards;

    public PerfScorecardController(PerfScorecardService scorecards) {
        this.scorecards = scorecards;
    }

    /** {@code startDate} is the first day of the period; {@code status} may name several, separated by commas. */
    @GetMapping
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public PageResult<Map<String, Object>> list(
            @RequestParam(required = false) @OneOf(value = {"week", "month", "quarter", "year"},
                    message = PerfRequests.PERIOD) String periodType,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) @OneOf(value = {"company", "department", "team", "employee"},
                    message = PerfRequests.LEVEL) String level,
            @RequestParam(required = false) String ownerId,
            @RequestParam(required = false) String departmentId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "must not be less than 1") int page,
            @RequestParam(defaultValue = "25") @Min(value = 1, message = "must not be less than 1")
            @Max(value = 200, message = "must not be greater than 200") int pageSize) {
        return scorecards.list(periodType, startDate, level, ownerId, departmentId, status, search, page, pageSize);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> create(@Valid @RequestBody CreateRequest b) {
        return scorecards.create(b.level(), b.ownerId(), b.periodType(), b.date(), b.expectations(),
                GoalRequest.inputs(b.goals()));
    }

    @PatchMapping("/{id}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody UpdateRequest b) {
        return scorecards.update(id, b.version(), b.expectations(), GoalRequest.inputs(b.goals()));
    }

    @DeleteMapping("/{id}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> delete(@PathVariable String id) {
        scorecards.delete(id);
        return Map.of("id", id, "deleted", true);
    }

    @PostMapping("/{id}/submit")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> submit(@PathVariable String id, @Valid @RequestBody VersionRequest b) {
        return scorecards.submit(id, b.version());
    }

    @PostMapping("/{id}/withdraw")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> withdraw(@PathVariable String id, @Valid @RequestBody WithdrawRequest b) {
        return scorecards.withdraw(id, b.version(), b.reason());
    }

    @PostMapping("/{id}/cancel")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL,
        Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> cancel(@PathVariable String id, @Valid @RequestBody ReasonRequest b) {
        return scorecards.cancel(id, b.version(), b.reason());
    }

    @PostMapping("/{id}/target-changes")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> changeTargets(@PathVariable String id, @Valid @RequestBody TargetChangeRequest b) {
        return scorecards.changeTargets(id, b.version(), b.reason(), GoalRequest.inputs(b.goals()));
    }

    @PostMapping("/{id}/refresh")
    @RequirePermissions(value = {Permissions.PERFORMANCE__SELF, Permissions.PERFORMANCE__READ,
        Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL, Permissions.PERFORMANCE__APPROVE}, anyOf = true)
    public Map<String, Object> refresh(@PathVariable String id) {
        return scorecards.refresh(id);
    }
}
