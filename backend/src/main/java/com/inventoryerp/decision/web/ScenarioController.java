package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.ScenarioModel;
import com.inventoryerp.decision.application.ScenarioService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Business and pricing scenarios (DC-SCN-7..13). */
@RestController
@RequestMapping("/decision/scenarios")
@RequiresModule("decision")
public class ScenarioController {

    private final ScenarioService scenarios;

    public ScenarioController(ScenarioService scenarios) {
        this.scenarios = scenarios;
    }

    @GetMapping
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public List<ScenarioService.Summary> list(@RequestParam(required = false) String status,
            @RequestParam(required = false) String kind) {
        return scenarios.list(status, kind);
    }

    @GetMapping("/templates")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public Map<String, ScenarioModel.Assumptions> templates() {
        return scenarios.templates();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public ScenarioService.Detail create(@Valid @RequestBody ScenarioRequests.CreateScenario body) {
        return scenarios.create(body.name(), body.description(), body.kind(), body.baselineId(), body.assumptions(),
                body.note());
    }

    @PostMapping("/compare")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public ScenarioService.Comparison compare(@Valid @RequestBody ScenarioRequests.Compare body) {
        return scenarios.compare(body.scenarioIds());
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public ScenarioService.Detail get(@PathVariable String id) {
        return scenarios.get(id);
    }

    @PutMapping("/{id}")
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public ScenarioService.Detail update(@PathVariable String id,
            @Valid @RequestBody ScenarioRequests.UpdateScenario body) {
        return scenarios.update(id, body.name(), body.description(), body.assumptions(), body.note());
    }

    @PostMapping("/{id}/run")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public ScenarioService.Run run(@PathVariable String id) {
        return scenarios.run(id, true);
    }

    @PostMapping("/{id}/preview")
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public Object preview(@PathVariable String id, @Valid @RequestBody ScenarioRequests.Preview body) {
        return scenarios.preview(id, body.assumptions());
    }

    @PostMapping("/{id}/finalize")
    @RequirePermissions({Permissions.DECISION__APPROVE, Permissions.DECISION__FINANCE})
    public ScenarioService.Detail finalizeScenario(@PathVariable String id) {
        return scenarios.finalizeScenario(id);
    }

    @PostMapping("/{id}/archive")
    @RequirePermissions(Permissions.DECISION__SIMULATE)
    public ScenarioService.Detail archive(@PathVariable String id) {
        return scenarios.archive(id);
    }

    @PostMapping("/{id}/copy")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public ScenarioService.Detail copy(@PathVariable String id, @Valid @RequestBody(required = false)
            ScenarioRequests.Copy body) {
        return scenarios.copy(id, body == null ? null : body.name());
    }

    /** DC-BUD-1: a final business scenario becomes a draft budget; needs the budget module's own permission too. */
    @PostMapping("/{id}/adopt-budget")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__APPROVE, Permissions.DECISION__FINANCE, Permissions.BUDGET__CREATE})
    public ScenarioService.BudgetAdoption adoptBudget(@PathVariable String id, @Valid @RequestBody(required = false)
            ScenarioRequests.AdoptBudget body) {
        return scenarios.adoptAsBudget(id, body == null ? null : body.name());
    }
}
