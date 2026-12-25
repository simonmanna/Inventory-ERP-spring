package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.BaselineService;
import com.inventoryerp.decision.application.CostClassService;
import com.inventoryerp.decision.application.DataQuality;
import com.inventoryerp.decision.application.DcSettingsService;
import com.inventoryerp.decision.application.OverviewService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Decision Center overview, data quality, settings and cost classes (ADR-S107, docs/spec/decision-center.md). */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionController {

    private final OverviewService overview;
    private final BaselineService baselines;
    private final DcSettingsService settings;
    private final CostClassService costClasses;

    public DecisionController(OverviewService overview, BaselineService baselines, DcSettingsService settings,
            CostClassService costClasses) {
        this.overview = overview;
        this.baselines = baselines;
        this.settings = settings;
        this.costClasses = costClasses;
    }

    @GetMapping("/overview")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public OverviewService.Overview overview() {
        return overview.overview();
    }

    @GetMapping("/data-quality")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DataQuality dataQuality() {
        return baselines.currentQuality();
    }

    @GetMapping("/settings")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcSettingsService.Settings settings() {
        return settings.get();
    }

    @PutMapping("/settings")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public DcSettingsService.Settings updateSettings(@Valid @RequestBody DecisionRequests.SettingsRequest body) {
        return settings.update(body.toChange());
    }

    @GetMapping("/cost-classes")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public List<CostClassService.Row> costClasses() {
        return costClasses.list();
    }

    @PutMapping("/cost-classes/{accountId}")
    @RequirePermissions(Permissions.DECISION__CONFIGURE)
    public CostClassService.Row setCostClass(@PathVariable String accountId,
            @Valid @RequestBody DecisionRequests.CostClassRequest body) {
        return costClasses.set(accountId, body.toChange());
    }
}
