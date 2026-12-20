package com.inventoryerp.performance.spi;

import java.util.Set;

/**
 * An automatic KPI as its module offers it (spec KPI-4: method, unit and direction are the source's, not the company's).
 *
 * @param key stable key, e.g. {@code sales.net_sales}
 * @param area sales, finance, stock, purchasing, staff or projects
 * @param lowerIsBetter expenses, overdue debt
 * @param people can be measured for the owner's own people
 * @param company can be measured for the whole company (or one filter value)
 * @param filters filters it honours
 * @param requiredFilters filters a goal must state, such as the budget
 * @param minPeriod shortest period it makes sense for: week, month, quarter or year (KPI-11)
 * @param permissions what somebody must hold to put it on a scorecard: the permission of the report it must equal, and
 *     the cost permission when it shows cost (SEC-5); empty when every manager may
 * @param report name of the report it must equal (SRC-2), and where to open it
 */
public record KpiDescriptor(String key, String area, String name, String description, KpiMethod method, KpiUnit unit,
        boolean lowerIsBetter, boolean people, boolean company, Set<KpiFilter> filters, Set<KpiFilter> requiredFilters,
        String minPeriod, Set<String> permissions, String report, String reportRoute) {

    public KpiDescriptor {
        filters = filters == null ? Set.of() : Set.copyOf(filters);
        requiredFilters = requiredFilters == null ? Set.of() : Set.copyOf(requiredFilters);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
    }
}
