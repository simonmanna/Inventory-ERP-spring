package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.performance.application.PerfEvaluationService;
import com.inventoryerp.performance.application.PerfPlanningService;
import com.inventoryerp.performance.web.PerfRequests.CommentRequest;
import com.inventoryerp.performance.web.PerfRequests.EvaluationRequest;
import com.inventoryerp.performance.web.PerfRequests.ReasonRequest;
import com.inventoryerp.performance.web.PerfRequests.VersionRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /performance/scorecards/{id}}: from the review to the next period (docs/spec/performance.md sections 9, 11). */
@RestController
@RequestMapping("/performance/scorecards/{id}")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
public class PerfEvaluationController {

    private final PerfEvaluationService evaluations;
    private final PerfPlanningService planning;

    public PerfEvaluationController(PerfEvaluationService evaluations, PerfPlanningService planning) {
        this.evaluations = evaluations;
        this.planning = planning;
    }

    /** Saves what the manager wrote; a goal that is left out keeps its text. */
    @PutMapping("/evaluation")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> write(@PathVariable String id, @Valid @RequestBody EvaluationRequest b) {
        return evaluations.write(id, b.version(), b.summary(), b.judgements());
    }

    /** EVA-6: the comment of the responsible person; an empty one takes it back. */
    @PutMapping("/evaluation/comment")
    @RequirePermissions(Permissions.PERFORMANCE__SELF)
    public Map<String, Object> comment(@PathVariable String id, @Valid @RequestBody CommentRequest b) {
        return evaluations.comment(id, b.comment());
    }

    @PostMapping("/evaluation/submit")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> submit(@PathVariable String id, @Valid @RequestBody VersionRequest b) {
        return evaluations.submit(id, b.version());
    }

    @PostMapping("/reopen")
    @RequirePermissions(Permissions.PERFORMANCE__APPROVE)
    public Map<String, Object> reopen(@PathVariable String id, @Valid @RequestBody ReasonRequest b) {
        return evaluations.reopen(id, b.version(), b.reason());
    }

    /** LIF-8: the person has left; figures stop at their last working day. */
    @PostMapping("/end-early")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> endEarly(@PathVariable String id, @Valid @RequestBody VersionRequest b) {
        return evaluations.endEarly(id, b.version());
    }

    /** Answers with the id of the next scorecard, the new draft or the one that exists, and the goals left out. */
    @PostMapping("/next-period")
    @RequirePermissions(value = {Permissions.PERFORMANCE__MANAGE, Permissions.PERFORMANCE__MANAGE_ALL}, anyOf = true)
    public Map<String, Object> nextPeriod(@PathVariable String id) {
        return planning.nextPeriod(id);
    }
}
