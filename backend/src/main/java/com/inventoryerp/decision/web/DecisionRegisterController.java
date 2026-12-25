package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcActionService;
import com.inventoryerp.decision.application.DcDecisionService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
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

/** Action Board and Decision Register (ADR-S107 DC-ACT, DC-DEC). */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionRegisterController {

    /** Body of {@code PUT /decision/actions/{id}/status}. */
    public record SetStatus(@NotBlank String status, @Size(max = 1000) String note) {}

    public record Metric(@NotBlank String metric, @NotBlank String month, @NotNull BigDecimal expected) {}

    /** Body of {@code POST /decision/decisions} and {@code PUT /decision/decisions/{id}}. */
    public record DecisionBody(@NotBlank @Size(max = 200) String title, @Size(max = 4000) String justification,
            String ownerId, String scenarioRunId, String recommendationId, LocalDate implementationDate,
            LocalDate reviewDate, @Size(max = 240) List<@Valid Metric> metrics) {}

    /** Body of the approve / reject / cancel routes. */
    public record Note(@Size(max = 2000) String note) {}

    /** Body of {@code POST /decision/decisions/{id}/implement}. */
    public record Implement(LocalDate date) {}

    /** Body of {@code POST /decision/decisions/{id}/review}. */
    public record Review(@NotBlank @Size(max = 4000) String outcome, @Size(max = 4000) String lessons) {}

    private final DcActionService actions;
    private final DcDecisionService decisions;

    public DecisionRegisterController(DcActionService actions, DcDecisionService decisions) {
        this.actions = actions;
        this.decisions = decisions;
    }

    @GetMapping("/actions")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcActionService.Board board(@RequestParam(required = false) String status,
            @RequestParam(required = false) Integer horizon) {
        return actions.board(status, horizon);
    }

    @PutMapping("/actions/{id}/status")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcActionService.Recommendation setStatus(@PathVariable String id, @Valid @RequestBody SetStatus b) {
        return actions.setStatus(id, b.status(), b.note());
    }

    @GetMapping("/decisions")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public List<DcDecisionService.Summary> list(@RequestParam(required = false) String status) {
        return decisions.list(status);
    }

    @GetMapping("/decisions/{id}")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcDecisionService.Detail get(@PathVariable String id) {
        return decisions.get(id);
    }

    @PostMapping("/decisions")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcDecisionService.Detail create(@Valid @RequestBody DecisionBody b) {
        return decisions.create(input(b));
    }

    @PutMapping("/decisions/{id}")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcDecisionService.Detail update(@PathVariable String id, @Valid @RequestBody DecisionBody b) {
        return decisions.update(id, input(b));
    }

    @PostMapping("/decisions/{id}/submit")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcDecisionService.Detail submit(@PathVariable String id) {
        return decisions.submit(id);
    }

    @PostMapping("/decisions/{id}/approve")
    @RequirePermissions(Permissions.DECISION__APPROVE)
    public DcDecisionService.Detail approve(@PathVariable String id, @Valid @RequestBody(required = false) Note b) {
        return decisions.decide(id, true, b == null ? null : b.note());
    }

    @PostMapping("/decisions/{id}/reject")
    @RequirePermissions(Permissions.DECISION__APPROVE)
    public DcDecisionService.Detail reject(@PathVariable String id, @Valid @RequestBody Note b) {
        return decisions.decide(id, false, b.note());
    }

    @PostMapping("/decisions/{id}/implement")
    @RequirePermissions(Permissions.DECISION__APPROVE)
    public DcDecisionService.Detail implement(@PathVariable String id,
            @Valid @RequestBody(required = false) Implement b) {
        return decisions.implement(id, b == null ? null : b.date());
    }

    @PostMapping("/decisions/{id}/review")
    @RequirePermissions(Permissions.DECISION__APPROVE)
    public DcDecisionService.Detail review(@PathVariable String id, @Valid @RequestBody Review b) {
        return decisions.review(id, b.outcome(), b.lessons());
    }

    @PostMapping("/decisions/{id}/cancel")
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcDecisionService.Detail cancel(@PathVariable String id, @Valid @RequestBody(required = false) Note b) {
        return decisions.cancel(id, b == null ? null : b.note());
    }

    private static DcDecisionService.Input input(DecisionBody b) {
        return new DcDecisionService.Input(b.title(), b.justification(), b.ownerId(), b.scenarioRunId(), b
                .recommendationId(), b.implementationDate(), b.reviewDate(), b.metrics() == null ? null : b.metrics()
                        .stream().map(m -> new DcDecisionService.MetricInput(m.metric(), m.month(), m.expected()))
                        .toList());
    }
}
