package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.lossprevention.application.LpVisionModelService;
import com.inventoryerp.lossprevention.application.LpVisionModelService.EvaluationInput;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI-3 (ADR-S102): {@code /loss-prevention/vision/models}: this organization's registry of detector models —
 * evaluation on its own footage, approval by a second person, retirement. {@code lp:configure}.
 */
@RestController
@RequestMapping("/loss-prevention/vision/models")
@RequiresModule("loss-prevention")
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionModelController {

    /** {@code report}: precision, recall (0–1), samples, optionally f1, perClass, dataset, tool. */
    public record EvaluationRequest(@NotNull(message = "report is required") Map<String, Object> report,
            @Size(max = 4000) String notes) {}

    public record RetireRequest(@Size(max = 4000) String reason) {}

    private final LpVisionModelService registry;

    public LossPreventionModelController(LpVisionModelService registry) {
        this.registry = registry;
    }

    @GetMapping
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> list() {
        return registry.list();
    }

    @PostMapping("/{version}/evaluation")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> evaluate(@PathVariable String version, @Valid @RequestBody EvaluationRequest dto) {
        return registry.evaluate(version, new EvaluationInput(dto.report(), dto.notes()));
    }

    @PostMapping("/{version}/approve")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> approve(@PathVariable String version) {
        return registry.approve(version);
    }

    @PostMapping("/{version}/retire")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__CONFIGURE)
    public Map<String, Object> retire(@PathVariable String version,
            @Valid @RequestBody(required = false) RetireRequest dto) {
        return registry.retire(version, dto == null ? null : dto.reason());
    }
}
