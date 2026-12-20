package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.modules.ModuleAccess;
import com.inventoryerp.performance.application.PerfSetup.Band;
import com.inventoryerp.performance.spi.ClosedResults;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** HRA-2 and HRA-3: the average of an employee's closed scorecards and the score it stands for. */
@Component
@ConditionalOnProperty(name = {"app.modules.performance", "app.modules.hr"}, havingValue = "true")
class PerfClosedResults implements ClosedResults {

    private final PerfDb db;
    private final PerfSetup setup;
    private final ModuleAccess modules;

    PerfClosedResults(PerfDb db, PerfSetup setup, ModuleAccess modules) {
        this.db = db;
        this.setup = setup;
        this.modules = modules;
    }

    @Override
    public boolean available() {
        return modules.allowed(PerformanceModule.NAME);
    }

    @Override
    @Transactional(readOnly = true)
    public Summary of(String employeeId, String periodType, LocalDate from, LocalDate to) {
        PerfPeriod period = PerfPeriod.containing(PerfPeriod.Type.of(periodType), from, setup.calendar());
        if (period.start().isBefore(from)) {
            period = period.next();
        }
        int periods = 0;
        for (; !period.end().isAfter(to); period = period.next()) {
            periods++;
        }
        // one with no data at all has no result to average
        List<Card> cards = db.rows("SELECT s.id, s.\"startDate\", s.\"endDate\", v.revision, v.overall FROM"
                + " \"PerfScorecard\" s JOIN \"PerfEvaluation\" v ON v.\"scorecardId\" = s.id AND v.state = 'approved' WHERE"
                + " s.\"organizationId\" = ? AND s.level = 'employee' AND s.\"employeeId\" = ? AND s.\"periodType\" = ? AND"
                + " s.status = 'closed' AND s.\"startDate\" >= ? AND s.\"endDate\" <= ? AND v.overall IS NOT NULL ORDER BY"
                + " s.\"startDate\"", org(), employeeId, periodType, from, to).stream().map(r -> new Card((String) r.get("id"),
                        ((Number) r.get("revision")).intValue(), (LocalDate) r.get("startDate"), (LocalDate) r.get("endDate"),
                        dec(r.get("overall")))).toList();
        if (cards.isEmpty()) {
            return new Summary(periods, cards, null, null, null);
        }
        BigDecimal average = cards.stream().map(Card::overall).reduce(BigDecimal.ZERO, BigDecimal::add).divide(
                BigDecimal.valueOf(cards.size()), 1, RoundingMode.HALF_UP);
        Band band = PerfSetup.rate(setup.bands(), average);
        return new Summary(periods, cards, average, band == null ? null : band.name(), band == null ? null : band.score());
    }
}
