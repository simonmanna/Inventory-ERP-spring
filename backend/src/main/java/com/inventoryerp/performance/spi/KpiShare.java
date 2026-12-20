package com.inventoryerp.performance.spi;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one person did in a period, for a source that reads its records once for everybody (OPS-3).
 *
 * @param person user id, or employee id of somebody without a login; null holds what belongs to nobody (SRC-5)
 * @param whole the second part, ignored for a KPI that has one part
 */
public record KpiShare(String person, BigDecimal part, BigDecimal whole) {

    /**
     * Adds the shares up for every owner they belong to. Only for records that belong to one person: a record that
     * several people share would count twice for an owner they are both in (ORG-6).
     */
    public static Map<String, KpiParts> perOwner(List<KpiOwner> owners, List<KpiShare> shares, boolean twoParts) {
        Map<String, KpiParts> out = new LinkedHashMap<>();
        for (KpiOwner o : owners) {
            Set<String> own = new HashSet<>(o.userIds());
            own.addAll(o.employeeIds());
            BigDecimal part = BigDecimal.ZERO;
            BigDecimal whole = BigDecimal.ZERO;
            for (KpiShare s : shares) {
                if (o.wholeCompany() || own.contains(s.person())) {
                    part = part.add(s.part());
                    whole = s.whole() == null ? whole : whole.add(s.whole());
                }
            }
            out.put(o.key(), KpiParts.of(part, twoParts ? whole : null));
        }
        return out;
    }
}
