package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.BaselineService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Frozen baselines (DC-BASE-1..7): create, list, read, verify. */
@RestController
@RequestMapping("/decision/baselines")
@RequiresModule("decision")
public class BaselineController {

    private final BaselineService baselines;

    public BaselineController(BaselineService baselines) {
        this.baselines = baselines;
    }

    @GetMapping
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public List<BaselineService.Summary> list(@RequestParam(required = false, defaultValue = "50") int limit) {
        return baselines.list(limit);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__SIMULATE, Permissions.DECISION__FINANCE})
    public BaselineService.Summary create(@Valid @RequestBody DecisionRequests.BaselineRequest body) {
        return baselines.create(body.asOf(), body.branchIds(), body.purpose(), body.note());
    }

    @GetMapping("/{id}")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public BaselineService.Detail get(@PathVariable String id) {
        return baselines.get(id);
    }

    @PostMapping("/{id}/verify")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public BaselineService.Verification verify(@PathVariable String id) {
        return baselines.verify(id);
    }
}
