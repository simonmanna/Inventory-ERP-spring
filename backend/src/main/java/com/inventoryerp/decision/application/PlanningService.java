package com.inventoryerp.decision.application;

import java.math.BigDecimal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Today's financial position for the planning screens (ADR-S107 DC-2): cash, working-capital ratios as
 * {@code mgmt.ratios} computes them, receivable and payable aging, and the company's planning settings, all from one
 * frozen baseline. Read-only.
 */
@Service
public class PlanningService {

    public record Position(String baselineId, java.time.LocalDate asOf, String currency, BigDecimal cash,
            WorkingCapitalEngine.Ratios ratios, BusinessState.Aging receivablesAging, BigDecimal receivablesOpen,
            BusinessState.Aging payablesAging, BigDecimal payablesOpen, BigDecimal minimumCash,
            BigDecimal discountRate) {}

    private final BaselineService baselines;
    private final DcSettingsService settings;

    PlanningService(BaselineService baselines, DcSettingsService settings) {
        this.baselines = baselines;
        this.settings = settings;
    }

    /** DC-WC-1: the position of a baseline over the last {@code lookbackMonths} months (1–24). */
    @Transactional(readOnly = true)
    public Position position(String baselineId, Integer lookbackMonths) {
        int lookback = lookbackMonths == null ? 12 : lookbackMonths;
        PlanningModel.validate(new PlanningModel.WorkingCapitalAssumptions(lookback, null, null, null, null, null));
        BaselineService.Detail d = baselines.get(baselineId);
        BusinessState s = d.state();
        DcSettingsService.Settings set = settings.get();
        return new Position(baselineId, s.asOf(), s.currency(), s.cash().balance(),
                WorkingCapitalEngine.ratios(s, lookback), s.receivables().aging(), s.receivables().total(),
                s.payables().aging(), s.payables().total(), set.minimumCash(), set.discountRate());
    }
}
