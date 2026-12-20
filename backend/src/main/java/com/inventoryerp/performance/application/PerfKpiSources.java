package com.inventoryerp.performance.application;

import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiTarget;
import com.inventoryerp.performance.spi.KpiTargetQuery;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** The automatic KPIs of every module that is part of this installation, by key (ADR-S104 §1). */
@Component
class PerfKpiSources {

    private final ObjectProvider<KpiSource> beans;
    private volatile Map<String, KpiSource> sources;
    private volatile Map<String, KpiDescriptor> kpis;

    PerfKpiSources(ObjectProvider<KpiSource> beans) {
        this.beans = beans;
    }

    /** In a fixed order: by area, then as their module lists them. */
    Collection<KpiDescriptor> all() {
        load();
        return kpis.values();
    }

    /** The descriptor, or null when no module offers this figure any more. */
    KpiDescriptor find(String key) {
        load();
        return key == null ? null : kpis.get(key);
    }

    /** Why the company cannot use it yet, or null (ATT-13). */
    String closed(String key) {
        load();
        KpiSource source = sources.get(key);
        return source == null ? null : source.closed(key);
    }

    /** Whether everything this KPI cannot do without is chosen, such as the budget; only a draft may lack it (LIF-2). */
    boolean complete(String key, Map<String, String> filters) {
        KpiDescriptor d = find(key);
        return d == null || d.requiredFilters().stream().allMatch(f -> filters.containsKey(f.key()));
    }

    Map<String, KpiParts> measure(KpiQuery query) {
        load();
        KpiSource source = sources.get(query.key());
        if (source == null) {
            throw new IllegalStateException("No module measures " + query.key());
        }
        return source.measure(query);
    }

    /** The targets other modules hold for this KPI; none for a typed-in one. */
    List<KpiTarget> targets(KpiTargetQuery query) {
        load();
        KpiSource source = sources.get(query.key());
        return source == null ? List.of() : source.targets(query);
    }

    /** On first use and not at start-up: the sources need half of the application. */
    private void load() {
        if (kpis != null) {
            return;
        }
        synchronized (this) {
            if (kpis == null) {
                Map<String, KpiSource> byKey = new LinkedHashMap<>();
                Map<String, KpiDescriptor> descriptors = new LinkedHashMap<>();
                for (String area : List.of("sales", "finance", "stock", "purchasing", "staff", "projects")) {
                    beans.orderedStream().forEach(source -> source.kpis().stream().filter(k -> area.equals(k.area()))
                            .forEach(k -> {
                                if (byKey.put(k.key(), source) != null) {
                                    throw new IllegalStateException("Two modules offer the KPI " + k.key());
                                }
                                descriptors.put(k.key(), k);
                            }));
                }
                sources = byKey;
                kpis = descriptors;
            }
        }
    }
}
