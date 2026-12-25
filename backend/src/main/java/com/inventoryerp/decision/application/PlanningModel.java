package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * Assumptions of the DC-2 planning scenarios (ADR-S107): cash flow (DC-CF), working capital (DC-WC) and expansion
 * (DC-EXP). Stored as canonical JSON in {@code DcScenarioVersion}; every field is optional unless said otherwise, and
 * a missing field means the documented default.
 */
public final class PlanningModel {

    private PlanningModel() {}

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal MAX_DAYS = BigDecimal.valueOf(730);

    // ------------------------------------------------------------------------------------------------ cash flow

    public static final Set<String> ITEM_TYPES = Set.of("loan_in", "loan_repayment", "capex", "tax", "owner",
            "asset_sale", "other");

    /**
     * DC-CF-1. {@code business}: drivers of the P&L the cash flow follows (its own horizon is ignored).
     * {@code collectionDays} / {@code paymentDays}: average days from sale to cash and from purchase to payment
     * (default: today's DSO and DPO). {@code delay}: a share of every collection arrives some days later.
     * {@code overdueCollectionPct}: share of open receivables overdue 1–90 days collected in the first month (default
     * 100); {@code over90CollectionPct}: same for those overdue more than 90 days (default 0, treated as doubtful).
     * {@code minimumCash}: the floor (default: the company setting).
     */
    public record CashFlowAssumptions(Integer horizonMonths, ScenarioModel.Assumptions business,
            BigDecimal collectionDays, BigDecimal paymentDays, Delay delay, BigDecimal overdueCollectionPct,
            BigDecimal over90CollectionPct, BigDecimal minimumCash, List<Item> items) {

        public int horizon() {
            return horizonMonths == null ? 12 : horizonMonths;
        }

        public List<Item> itemsOrEmpty() {
            return items == null ? List.of() : items;
        }

        public BigDecimal overduePct() {
            return overdueCollectionPct == null ? HUNDRED : overdueCollectionPct;
        }

        public BigDecimal over90Pct() {
            return over90CollectionPct == null ? BigDecimal.ZERO : over90CollectionPct;
        }
    }

    /** DC-CF-6: {@code sharePct} of each collection (by value) arrives {@code days} later than planned. */
    public record Delay(BigDecimal sharePct, Integer days) {}

    /**
     * DC-CF-7: a cash item outside the P&L, in month {@code month} (1 = first projected month) or every month from
     * {@code month} to {@code endMonth}. Positive = money in, negative = money out.
     */
    public record Item(String type, String label, BigDecimal amount, Integer month, Integer endMonth) {}

    public static void validate(CashFlowAssumptions a, BusinessState s) {
        if (a == null) {
            throw ApiException.badRequest("Give the cash-flow assumptions");
        }
        int h = a.horizon();
        if (h < 1 || h > 24) {
            throw ApiException.badRequest("horizonMonths must be between 1 and 24");
        }
        if (a.business() != null) {
            ScenarioModel.validate(withHorizon(a.business(), h), s);
        }
        days(a.collectionDays(), "collectionDays");
        days(a.paymentDays(), "paymentDays");
        if (a.delay() != null) {
            share(a.delay().sharePct(), "delay.sharePct", true);
            if (a.delay().days() == null || a.delay().days() < 1 || a.delay().days() > 365) {
                throw ApiException.badRequest("delay.days must be between 1 and 365");
            }
        }
        share(a.overdueCollectionPct(), "overdueCollectionPct", false);
        share(a.over90CollectionPct(), "over90CollectionPct", false);
        if (a.minimumCash() != null && a.minimumCash().signum() < 0) {
            throw ApiException.badRequest("minimumCash must not be negative");
        }
        if (a.itemsOrEmpty().size() > 100) {
            throw ApiException.badRequest("A cash-flow scenario has at most 100 items");
        }
        for (Item i : a.itemsOrEmpty()) {
            if (i == null || i.type() == null || !ITEM_TYPES.contains(i.type())) {
                throw ApiException.badRequest("item type must be one of " + String.join(", ",
                        new java.util.TreeSet<>(ITEM_TYPES)));
            }
            if (i.label() == null || i.label().isBlank() || i.label().length() > 120) {
                throw ApiException.badRequest("Each cash item needs a label (at most 120 characters)");
            }
            if (i.amount() == null || i.amount().signum() == 0) {
                throw ApiException.badRequest("Each cash item needs an amount other than zero");
            }
            if (i.month() == null || i.month() < 1 || i.month() > h) {
                throw ApiException.badRequest("item month must be between 1 and " + h);
            }
            if (i.endMonth() != null && (i.endMonth() < i.month() || i.endMonth() > h)) {
                throw ApiException.badRequest("item endMonth must be between month and " + h);
            }
        }
    }

    /** The business drivers with the cash flow's horizon. */
    static ScenarioModel.Assumptions withHorizon(ScenarioModel.Assumptions b, int h) {
        ScenarioModel.Assumptions x = b == null ? new ScenarioModel.Assumptions(h, null, null, List.of()) : b;
        return new ScenarioModel.Assumptions(h, x.profile(), x.baseMonths(), x.drivers());
    }

    // ------------------------------------------------------------------------------------------ working capital

    /**
     * DC-WC-2. {@code lookbackMonths}: months the ratios are measured over (1–24, default 12, from the first month
     * with postings). Targets in days; a missing target keeps today's figure. The change is reached linearly over
     * {@code rampMonths} (0–24, default 3) and shown over {@code horizonMonths} (1–24, default 12).
     */
    public record WorkingCapitalAssumptions(Integer lookbackMonths, BigDecimal targetDso, BigDecimal targetDio,
            BigDecimal targetDpo, Integer rampMonths, Integer horizonMonths) {

        public int lookback() {
            return lookbackMonths == null ? 12 : lookbackMonths;
        }

        public int ramp() {
            return rampMonths == null ? 3 : rampMonths;
        }

        public int horizon() {
            return horizonMonths == null ? 12 : horizonMonths;
        }
    }

    public static void validate(WorkingCapitalAssumptions a) {
        if (a == null) {
            throw ApiException.badRequest("Give the working-capital assumptions");
        }
        if (a.lookback() < 1 || a.lookback() > 24) {
            throw ApiException.badRequest("lookbackMonths must be between 1 and 24");
        }
        if (a.ramp() < 0 || a.ramp() > 24) {
            throw ApiException.badRequest("rampMonths must be between 0 and 24");
        }
        if (a.horizon() < 1 || a.horizon() > 24) {
            throw ApiException.badRequest("horizonMonths must be between 1 and 24");
        }
        days(a.targetDso(), "targetDso");
        days(a.targetDio(), "targetDio");
        days(a.targetDpo(), "targetDpo");
    }

    // ------------------------------------------------------------------------------------------------ expansion

    public static final Set<String> PROJECT_TYPES = Set.of("branch", "warehouse", "hire", "equipment", "product",
            "market", "other");

    /**
     * DC-EXP-1. One project: {@code investment} paid at the start of {@code investmentMonth} (default 1); revenue
     * from {@code startMonth} (default 1), ramping linearly from {@code rampStartPct} (default 0) to the full
     * {@code monthlyRevenue} over {@code rampMonths} (default 6), then growing {@code growthPct} a year; contribution
     * = revenue × {@code grossMarginPct}; {@code monthlyFixedCost} from {@code startMonth}; working capital tied up =
     * {@code workingCapitalPct} % of a month's revenue, released in the last month with {@code residualValue}.
     * {@code discountRatePct} a year (default: the company setting).
     */
    public record ExpansionAssumptions(String type, String label, BigDecimal investment, Integer investmentMonth,
            Integer horizonMonths, BigDecimal monthlyRevenue, BigDecimal grossMarginPct, BigDecimal monthlyFixedCost,
            Integer startMonth, Integer rampMonths, BigDecimal rampStartPct, BigDecimal growthPct,
            BigDecimal workingCapitalPct, BigDecimal residualValue, BigDecimal discountRatePct) {

        public int horizon() {
            return horizonMonths == null ? 60 : horizonMonths;
        }

        public int investAt() {
            return investmentMonth == null ? 1 : investmentMonth;
        }

        public int start() {
            return startMonth == null ? 1 : startMonth;
        }

        public int ramp() {
            return rampMonths == null ? 6 : rampMonths;
        }
    }

    public static void validate(ExpansionAssumptions a) {
        if (a == null) {
            throw ApiException.badRequest("Give the expansion assumptions");
        }
        if (a.type() == null || !PROJECT_TYPES.contains(a.type())) {
            throw ApiException.badRequest("type must be one of " + String.join(", ",
                    new java.util.TreeSet<>(PROJECT_TYPES)));
        }
        if (a.label() == null || a.label().isBlank() || a.label().length() > 120) {
            throw ApiException.badRequest("label is required (at most 120 characters)");
        }
        int h = a.horizon();
        if (h < 6 || h > 120) {
            throw ApiException.badRequest("horizonMonths must be between 6 and 120");
        }
        nonNegative(a.investment(), "investment", true);
        nonNegative(a.monthlyRevenue(), "monthlyRevenue", true);
        nonNegative(a.monthlyFixedCost(), "monthlyFixedCost", false);
        nonNegative(a.residualValue(), "residualValue", false);
        if (a.grossMarginPct() == null || a.grossMarginPct().compareTo(HUNDRED.negate()) < 0
                || a.grossMarginPct().compareTo(HUNDRED) > 0) {
            throw ApiException.badRequest("grossMarginPct must be between -100 and 100");
        }
        if (a.investAt() < 1 || a.investAt() > h) {
            throw ApiException.badRequest("investmentMonth must be between 1 and " + h);
        }
        if (a.start() < 1 || a.start() > h) {
            throw ApiException.badRequest("startMonth must be between 1 and " + h);
        }
        if (a.ramp() < 0 || a.ramp() > 60) {
            throw ApiException.badRequest("rampMonths must be between 0 and 60");
        }
        share(a.rampStartPct(), "rampStartPct", false);
        if (a.growthPct() != null && (a.growthPct().compareTo(BigDecimal.valueOf(-50)) < 0
                || a.growthPct().compareTo(BigDecimal.valueOf(200)) > 0)) {
            throw ApiException.badRequest("growthPct must be between -50 and 200");
        }
        if (a.workingCapitalPct() != null && (a.workingCapitalPct().signum() < 0
                || a.workingCapitalPct().compareTo(BigDecimal.valueOf(1200)) > 0)) {
            throw ApiException.badRequest("workingCapitalPct must be between 0 and 1200");
        }
        if (a.discountRatePct() != null && (a.discountRatePct().signum() < 0
                || a.discountRatePct().compareTo(HUNDRED) >= 0)) {
            throw ApiException.badRequest("discountRatePct must be at least 0 and below 100");
        }
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private static void days(BigDecimal v, String name) {
        if (v != null && (v.signum() < 0 || v.compareTo(MAX_DAYS) > 0)) {
            throw ApiException.badRequest(name + " must be between 0 and 730 days");
        }
    }

    private static void share(BigDecimal v, String name, boolean required) {
        if (v == null) {
            if (required) {
                throw ApiException.badRequest(name + " is required");
            }
            return;
        }
        if (v.signum() < 0 || v.compareTo(HUNDRED) > 0) {
            throw ApiException.badRequest(name + " must be between 0 and 100");
        }
    }

    private static void nonNegative(BigDecimal v, String name, boolean required) {
        if (v == null) {
            if (required) {
                throw ApiException.badRequest(name + " is required");
            }
            return;
        }
        if (v.signum() < 0) {
            throw ApiException.badRequest(name + " must not be negative");
        }
    }
}
