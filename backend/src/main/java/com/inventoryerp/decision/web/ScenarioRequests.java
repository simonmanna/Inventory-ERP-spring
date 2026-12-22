package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.PricingModel;
import com.inventoryerp.decision.application.ScenarioModel;
import com.inventoryerp.decision.application.ScenarioService.AssumptionSet;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Request bodies of scenarios (DC-SCN); unknown fields are rejected globally, also inside the assumptions. */
public final class ScenarioRequests {

    private ScenarioRequests() {}

    /** Give {@code business} for a business scenario, {@code pricing} for a pricing scenario. */
    public record CreateScenario(@NotBlank @Size(max = 120) String name, @Size(max = 2000) String description,
            @NotBlank String kind, String baselineId, ScenarioModel.Assumptions business,
            PricingModel.Assumptions pricing, @Size(max = 500) String note) {

        AssumptionSet assumptions() {
            return new AssumptionSet(business, pricing);
        }
    }

    public record UpdateScenario(@Size(max = 120) String name, @Size(max = 2000) String description,
            ScenarioModel.Assumptions business, PricingModel.Assumptions pricing, @Size(max = 500) String note) {

        AssumptionSet assumptions() {
            return new AssumptionSet(business, pricing);
        }
    }

    public record Preview(ScenarioModel.Assumptions business, PricingModel.Assumptions pricing) {

        AssumptionSet assumptions() {
            return new AssumptionSet(business, pricing);
        }
    }

    public record Copy(@Size(max = 120) String name) {}

    public record Compare(@NotNull @Size(min = 2, max = 5) List<String> scenarioIds) {}
}
