package com.inventoryerp.decision.web;

import com.inventoryerp.decision.application.CostClassService;
import com.inventoryerp.decision.application.DcSettingsService;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Request bodies of the Decision Center (unknown fields are rejected globally). */
public final class DecisionRequests {

    private DecisionRequests() {}

    public record SettingsRequest(@DecimalMin("0") BigDecimal minimumCash,
            @DecimalMin("0") @DecimalMax(value = "1", inclusive = false) BigDecimal discountRate,
            @Min(12) @Max(60) Integer historyMonths, @Min(1) @Max(365) Integer staleDays,
            @Min(7) @Max(3650) Integer retentionDays) {

        DcSettingsService.Change toChange() {
            return new DcSettingsService.Change(minimumCash, discountRate, historyMonths, staleDays, retentionDays);
        }
    }

    public record CostClassRequest(String behaviour, String directness, @DecimalMin(value = "0", inclusive = false)
            BigDecimal stepCapacity, @Size(max = 500) String note) {

        CostClassService.Change toChange() {
            return new CostClassService.Change(behaviour, directness, stepCapacity, note);
        }
    }

    public record BaselineRequest(LocalDate asOf, @Size(max = 50) List<String> branchIds, String purpose,
            @Size(max = 500) String note) {}
}
