package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfKpiService;
import com.inventoryerp.performance.application.PerfSetup;
import com.inventoryerp.performance.web.PerfRequests.KpiRequest;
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

/** {@code /performance/kpis}: the KPI library (docs/spec/performance.md section 5). */
@RestController
@RequestMapping("/performance/kpis")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
@Validated
public class PerfKpiController {

    private final PerfKpiService kpis;
    private final PerfSetup setup;

    public PerfKpiController(PerfKpiService kpis, PerfSetup setup) {
        this.kpis = kpis;
        this.setup = setup;
    }

    @GetMapping
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL,
        Permissions.PERFORMANCE__CONFIGURE, Permissions.PERFORMANCE__READ}, anyOf = true)
    public PageResult<Map<String, Object>> list(@RequestParam(required = false) String search,
            @RequestParam(required = false) String area, @RequestParam(required = false) Boolean isActive,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "must not be less than 1") int page,
            @RequestParam(defaultValue = "100") @Min(value = 1, message = "must not be less than 1")
            @Max(value = 200, message = "must not be greater than 200") int pageSize) {
        setup.ensure();
        return kpis.list(search, area, isActive, page, pageSize);
    }

    @GetMapping("/{id}")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL,
        Permissions.PERFORMANCE__CONFIGURE, Permissions.PERFORMANCE__READ}, anyOf = true)
    public Map<String, Object> get(@PathVariable String id) {
        return kpis.get(id);
    }

    /** A typed-in KPI; the automatic ones come with the module. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public Map<String, Object> create(@Valid @RequestBody KpiRequest b) {
        setup.ensure();
        return kpis.create(b.toInput());
    }

    @PatchMapping("/{id}")
    @RequirePermissions(Permissions.PERFORMANCE__CONFIGURE)
    public Map<String, Object> update(@PathVariable String id, @Valid @RequestBody KpiRequest b) {
        return kpis.update(id, b.toInput());
    }
}
