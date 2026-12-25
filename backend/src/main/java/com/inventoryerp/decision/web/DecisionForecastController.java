package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcForecastService;
import com.inventoryerp.decision.application.DcJobs;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Forecasts and their monitoring, and the Decision Center's jobs (ADR-S107 DC-3). */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionForecastController {

    /** Body of {@code POST /decision/forecasts/runs}; empty = 12 months. */
    public record RunForecasts(@Min(1) @Max(24) Integer horizonMonths) {}

    private final DcForecastService forecasts;
    private final DcJobs jobs;

    public DecisionForecastController(DcForecastService forecasts, DcJobs jobs) {
        this.forecasts = forecasts;
        this.jobs = jobs;
    }

    @GetMapping("/forecasts")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public DcForecastService.Overview overview() {
        return forecasts.overview();
    }

    @PostMapping("/forecasts/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RequirePermissions({Permissions.DECISION__FINANCE, Permissions.DECISION__SIMULATE})
    public DcJobs.Job run(@Valid @RequestBody(required = false) RunForecasts body) {
        return forecasts.request(body == null ? null : body.horizonMonths());
    }

    @GetMapping("/forecasts/runs/{id}")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public DcForecastService.Detail get(@PathVariable String id) {
        return forecasts.get(id);
    }

    @PostMapping("/forecasts/runs/{id}/verify")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public DcForecastService.Verification verify(@PathVariable String id) {
        return forecasts.verify(id);
    }

    @GetMapping("/forecasts/monitoring")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public List<DcForecastService.Monitor> monitoring() {
        return forecasts.monitoring();
    }

    @GetMapping("/jobs/{id}")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public DcJobs.Job job(@PathVariable String id) {
        return jobs.get(id);
    }
}
