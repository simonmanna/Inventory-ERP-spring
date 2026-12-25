package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.ElasticityEstimator;
import com.inventoryerp.decision.application.PricingModel;
import com.inventoryerp.decision.application.PricingService;
import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Products and elasticity estimates for the pricing simulator (DC-PRC-5, DC-PRC-6). */
@RestController
@RequestMapping("/decision/pricing")
@RequiresModule("decision")
public class PricingController {

    private final PricingService pricing;

    public PricingController(PricingService pricing) {
        this.pricing = pricing;
    }

    @GetMapping("/products")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public List<PricingModel.ProductFacts> products(@RequestParam String baselineId,
            @RequestParam(required = false) String search, @RequestParam(required = false) String categoryId,
            @RequestParam(required = false, defaultValue = "12") int lookbackMonths,
            @RequestParam(required = false, defaultValue = "50") int limit) {
        return pricing.products(baselineId, search, categoryId, lookbackMonths, limit);
    }

    @GetMapping("/products/{productId}/elasticity")
    @RequirePermissions(Permissions.DECISION__FINANCE)
    public PricingService.ElasticityView elasticity(@PathVariable String productId, @RequestParam String baselineId,
            @RequestParam(required = false, defaultValue = "24") int lookbackMonths) {
        return pricing.elasticity(baselineId, productId, lookbackMonths);
    }

    /** Thresholds of the estimate, for the screen's explanation. */
    @GetMapping("/elasticity-rules")
    @RequirePermissions(Permissions.DECISION__VIEW)
    public ElasticityEstimator.Estimate rules() {
        return ElasticityEstimator.estimate(List.of());
    }
}
