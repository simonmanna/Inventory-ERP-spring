package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.DcIntelligenceService;
import com.inventoryerp.decision.application.DcJobs;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Demand planning and customer intelligence (ADR-S107 DC-4). */
@RestController
@RequestMapping("/decision")
@RequiresModule("decision")
public class DecisionIntelligenceController {

    public record Line(@NotBlank String productId, @NotNull @DecimalMin(value = "0", inclusive = false)
            BigDecimal quantity) {}

    /** Body of {@code POST /decision/demand/requisition}. */
    public record DraftRequisition(@NotEmpty @Size(max = 100) List<@Valid Line> lines, @Size(max = 500) String note) {}

    private final DcIntelligenceService intelligence;

    public DecisionIntelligenceController(DcIntelligenceService intelligence) {
        this.intelligence = intelligence;
    }

    @PostMapping("/intelligence/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @RequirePermissions({Permissions.DECISION__VIEW, Permissions.DECISION__SIMULATE})
    public DcJobs.Job run() {
        return intelligence.request();
    }

    @GetMapping("/demand")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public DcIntelligenceService.Demand demand(@RequestParam(required = false) String status) {
        return intelligence.demandView(status);
    }

    @PostMapping("/demand/requisition")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions({Permissions.DECISION__APPROVE, Permissions.PROCUREMENT__PURCHASE_REQUEST__CREATE})
    public Map<String, Object> requisition(@Valid @RequestBody DraftRequisition body) {
        return intelligence.draftRequisition(body.lines().stream()
                .map(l -> new DcIntelligenceService.RequisitionLine(l.productId(), l.quantity())).toList(), body.note());
    }

    @GetMapping("/customers")
    @RequirePermissions(Permissions.DECISION__CUSTOMERS)
    public DcIntelligenceService.Customers customers(@RequestParam(required = false) String band,
            @RequestParam(required = false) String segment) {
        return intelligence.customersView(band, segment);
    }

    @GetMapping("/customers/{partnerId}")
    @RequirePermissions(Permissions.DECISION__CUSTOMERS)
    public DcIntelligenceService.CustomerRow customer(@PathVariable String partnerId) {
        return intelligence.customer(partnerId);
    }
}
