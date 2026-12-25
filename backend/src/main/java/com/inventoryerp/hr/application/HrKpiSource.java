package com.inventoryerp.hr.application;

import com.inventoryerp.hr.application.HrAttendanceFigures.Figures;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiMethod;
import com.inventoryerp.performance.spi.KpiOwner;
import com.inventoryerp.performance.spi.KpiParts;
import com.inventoryerp.performance.spi.KpiQuery;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.performance.spi.KpiUnit;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Attendance and lateness for the performance module (docs/spec/performance.md section 7): the days of HR's check list,
 * added up and not averaged (ATT-9). A manager may always use them for their own people, so they ask for no permission
 * (SEC-5), but only after somebody confirmed the rules (ATT-13).
 */
@Component
class HrKpiSource implements KpiSource {

    static final String ATTENDANCE = "staff.attendance";
    static final String LATENESS = "staff.lateness";

    private final HrAttendanceCheckService check;

    HrKpiSource(HrAttendanceCheckService check) {
        this.check = check;
    }

    @Override
    public List<KpiDescriptor> kpis() {
        return List.of(
                kpi(ATTENDANCE, "Attendance", "Days present as a share of the days expected. Days off, holidays and approved"
                        + " leave are not expected.", false),
                kpi(LATENESS, "Lateness", "Days late as a share of the days present that have a shift to compare with.",
                        true));
    }

    private static KpiDescriptor kpi(String key, String name, String description, boolean lowerIsBetter) {
        return new KpiDescriptor(key, "staff", name, description, KpiMethod.RATIO, KpiUnit.PERCENT, lowerIsBetter, true, true,
                Set.of(), Set.of(), "week", Set.of(), "Attendance check list", "/hr/attendance/check");
    }

    @Override
    public String closed(String key) {
        return check.confirmed() ? null
                : "Confirm the two attendance rules in the performance setup first. Until then this KPI cannot be used.";
    }

    @Override
    public Map<String, KpiParts> measure(KpiQuery q) {
        Map<String, Figures> everybody = q.owners().stream().anyMatch(KpiOwner::wholeCompany)
                ? check.figures(q.from(), q.to()) : Map.of();
        Set<String> people = new LinkedHashSet<>();
        q.owners().stream().filter(o -> !o.wholeCompany()).forEach(o -> people.addAll(o.employeeIds()));
        Map<String, Figures> figures = check.figures(people, q.from(), q.to(), check.current());
        Map<String, KpiParts> out = new LinkedHashMap<>();
        for (KpiOwner o : q.owners()) {
            Collection<String> ids = o.wholeCompany() ? everybody.keySet() : o.employeeIds();
            Map<String, Figures> of = o.wholeCompany() ? everybody : figures;
            List<Figures> with = ids.stream().map(of::get).filter(f -> f != null && f.hasRecords()).toList();
            if (with.isEmpty()) {
                continue; // nobody has a record: no data, which is not 0% (ATT-11)
            }
            Figures sum = with.stream().reduce(Figures.NONE, Figures::plus);
            out.put(o.key(), new KpiParts(BigDecimal.valueOf(ATTENDANCE.equals(q.key()) ? sum.present() : sum.late()),
                    BigDecimal.valueOf(ATTENDANCE.equals(q.key()) ? sum.expected() : sum.judged()),
                    with.size() == ids.size() ? Map.of()
                            : Obj.of("people", ids.size(), "withoutRecords", ids.size() - with.size())));
        }
        return out;
    }
}
