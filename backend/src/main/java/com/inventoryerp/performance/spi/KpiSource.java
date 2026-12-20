package com.inventoryerp.performance.spi;

import java.util.List;
import java.util.Map;

/**
 * The figures one module supplies (ADR-S104 §1). Called in the company's tenant scope as the system, not as the person
 * looking (CAL-11), so an implementation must neither check permissions nor limit branches, and must not write.
 */
public interface KpiSource {

    /** The automatic KPIs this module offers. */
    List<KpiDescriptor> kpis();

    /**
     * Why this company cannot use a KPI yet, as a sentence for the screen, or null when it can: attendance waits for the
     * confirmed rules (ATT-13).
     */
    default String closed(String key) {
        return null;
    }

    /**
     * The raw parts of one KPI, by {@link KpiOwner#key()}. An owner without records is a real zero for a sum or count;
     * an owner left out of the answer has no data (CAL-6). An exception keeps the last figures (SRC-4).
     */
    Map<String, KpiParts> measure(KpiQuery query);

    /** Targets this module already holds for the KPI, for a goal to copy (LIF-11); none by default. */
    default List<KpiTarget> targets(KpiTargetQuery query) {
        return List.of();
    }
}
