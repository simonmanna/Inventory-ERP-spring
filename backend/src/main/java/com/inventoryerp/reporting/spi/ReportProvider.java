package com.inventoryerp.reporting.spi;

import java.util.List;
import java.util.Map;

/**
 * A module's engine reports. Called in the caller's tenant scope with the permission already checked; an
 * implementation reads only and filters every query by {@link ReportContext#organizationId()} and the branches in
 * {@link ReportContext#request()}.
 */
public interface ReportProvider {

    List<ReportDefinition> definitions();

    ReportBody run(ReportContext context);

    /** Whether the caller may know these reports: false where the company does not use the module they come from. */
    default boolean available() {
        return true;
    }

    /** What a {@code choice} option offers, by option key; only what the caller may see. */
    default Map<String, List<Choice>> choices(ReportDefinition definition) {
        return Map.of();
    }

    /** The period preset the viewer opens the report with. */
    default String defaultPeriod(ReportDefinition definition) {
        return "THIS_MONTH";
    }

    record Choice(String id, String name) {}
}
