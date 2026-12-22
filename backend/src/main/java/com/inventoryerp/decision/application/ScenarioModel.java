package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The assumptions of a business scenario (DC-SCN-1..4): a horizon, the base profile the projection starts from and a
 * list of drivers. Drivers are the only way a figure moves; each says from which month it applies and over how many
 * months it ramps up. Stored as canonical JSON in {@code DcScenarioVersion}, so the record order is part of the hash.
 */
public final class ScenarioModel {

    private ScenarioModel() {}

    /** Longest horizon (extension point 5 of ADR-S107): five years, monthly. */
    public static final int MAX_HORIZON = 60;

    public static final int MAX_DRIVERS = 50;

    /**
     * Driver types (DC-SCN-2). Percentages are changes against the base ({@code 10} = +10 %); {@code deductions_pts}
     * is in percentage points of gross revenue; amounts are per month in base currency.
     */
    public static final Set<String> TYPES = Set.of("volume_pct", "price_pct", "deductions_pts", "unit_cost_pct",
            "fixed_cost_pct", "account_pct", "account_amount", "new_fixed_cost", "new_income");

    private static final Set<String> PCT_TYPES = Set.of("volume_pct", "price_pct", "unit_cost_pct", "fixed_cost_pct",
            "account_pct");

    /**
     * @param horizonMonths months projected, 1–60 (default 12)
     * @param profile {@code average} (mean of the base months) or {@code last_year} (the same calendar month a year
     *     earlier, seasonal; needs 12 complete months)
     * @param baseMonths complete months the average is taken over, 1–24 (default 12, fewer when the history is
     *     shorter)
     */
    public record Assumptions(Integer horizonMonths, String profile, Integer baseMonths, List<Driver> drivers) {

        public int horizon() {
            return horizonMonths == null ? 12 : horizonMonths;
        }

        public String profileOrDefault() {
            return profile == null ? "average" : profile;
        }

        public int base() {
            return baseMonths == null ? 12 : baseMonths;
        }

        public List<Driver> driversOrEmpty() {
            return drivers == null ? List.of() : drivers;
        }
    }

    /**
     * One driver.
     *
     * @param startMonth first projected month it applies to, 1-based (default 1)
     * @param rampMonths months to reach the full value, linearly (0 = at once)
     * @param accountId {@code account_pct} / {@code account_amount} only
     * @param label {@code new_fixed_cost} / {@code new_income} only: what it is ("Second shop rent")
     * @param elasticity {@code price_pct} only, entered by the user: volume changes by (price factor)^elasticity;
     *     absent = volume is not moved by the price change (DC-SCN-3)
     */
    public record Driver(String type, BigDecimal value, Integer startMonth, Integer rampMonths, String accountId,
            String label, BigDecimal elasticity) {

        int start() {
            return startMonth == null ? 1 : startMonth;
        }

        int ramp() {
            return rampMonths == null ? 0 : rampMonths;
        }
    }

    /** DC-SCN-1: refuses assumptions the engine cannot run on this state. */
    public static void validate(Assumptions a, BusinessState s) {
        if (a == null) {
            throw ApiException.badRequest("business assumptions are required");
        }
        int h = a.horizon();
        if (h < 1 || h > MAX_HORIZON) {
            throw ApiException.badRequest("horizonMonths must be between 1 and " + MAX_HORIZON);
        }
        if (!List.of("average", "last_year").contains(a.profileOrDefault())) {
            throw ApiException.badRequest("profile must be average or last_year");
        }
        if (a.base() < 1 || a.base() > 24) {
            throw ApiException.badRequest("baseMonths must be between 1 and 24");
        }
        if (a.driversOrEmpty().size() > MAX_DRIVERS) {
            throw ApiException.badRequest("A scenario has at most " + MAX_DRIVERS + " drivers");
        }
        Set<String> accounts = new HashSet<>();
        if (s != null) {
            s.accounts().forEach(l -> accounts.add(l.id()));
        }
        for (Driver d : a.driversOrEmpty()) {
            if (d == null || d.type() == null || !TYPES.contains(d.type())) {
                throw ApiException.badRequest("driver type must be one of account_amount, account_pct, deductions_pts,"
                        + " fixed_cost_pct, new_fixed_cost, new_income, price_pct, unit_cost_pct, volume_pct");
            }
            if (d.value() == null) {
                throw ApiException.badRequest("driver value is required");
            }
            if (PCT_TYPES.contains(d.type()) && (d.value().compareTo(BigDecimal.valueOf(-100)) <= 0
                    || d.value().compareTo(BigDecimal.valueOf(1000)) > 0)) {
                throw ApiException.badRequest("A percentage driver must be above -100 and at most 1000");
            }
            if (d.type().equals("deductions_pts") && d.value().abs().compareTo(BigDecimal.valueOf(100)) > 0) {
                throw ApiException.badRequest("deductions_pts must be between -100 and 100");
            }
            if (d.start() < 1 || d.start() > h) {
                throw ApiException.badRequest("startMonth must be between 1 and the horizon");
            }
            if (d.ramp() < 0 || d.ramp() > h) {
                throw ApiException.badRequest("rampMonths must be between 0 and the horizon");
            }
            boolean accountType = d.type().startsWith("account_");
            if (accountType && (d.accountId() == null || (s != null && !accounts.contains(d.accountId())))) {
                throw ApiException.badRequest("accountId must be an income-statement account of the baseline");
            }
            if (!accountType && d.accountId() != null) {
                throw ApiException.badRequest("accountId is only for account drivers");
            }
            boolean labelled = d.type().equals("new_fixed_cost") || d.type().equals("new_income");
            if (labelled && (d.label() == null || d.label().isBlank() || d.label().length() > 120)) {
                throw ApiException.badRequest("label is required for a new cost or income (at most 120 characters)");
            }
            if (d.elasticity() != null && (!d.type().equals("price_pct")
                    || d.elasticity().abs().compareTo(BigDecimal.TEN) > 0)) {
                throw ApiException.badRequest("elasticity is only for price_pct and must be between -10 and 10");
            }
        }
    }

    /**
     * DC-SCN-4: the three starting points offered for a new scenario. Proposed values, awaiting the owner's sign-off.
     */
    public static Map<String, Assumptions> templates() {
        return Map.of(
                "optimistic", new Assumptions(12, "average", 12, List.of(
                        driver("volume_pct", "10"), driver("price_pct", "3"), driver("unit_cost_pct", "2"),
                        driver("fixed_cost_pct", "3"))),
                "realistic", new Assumptions(12, "average", 12, List.of(
                        driver("volume_pct", "3"), driver("unit_cost_pct", "5"), driver("fixed_cost_pct", "5"))),
                "pessimistic", new Assumptions(12, "average", 12, List.of(
                        driver("volume_pct", "-10"), driver("unit_cost_pct", "10"), driver("fixed_cost_pct", "8"))));
    }

    private static Driver driver(String type, String value) {
        return new Driver(type, new BigDecimal(value), 1, 0, null, null, null);
    }
}
