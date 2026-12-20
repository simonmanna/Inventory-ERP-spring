package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The module's settings and rating bands, and what a company starts with: the bands of CAL-8, the automatic KPIs, the
 * reasons of EVA-3, and the approval rules for employees and teams (APR-2). Departments and the company get none (APR-13).
 */
@Service
public class PerfSetup {

    /** One rating band (CAL-8); it ends where the next one begins. */
    public record Band(String name, BigDecimal lowerLimit, int score) {}

    /** The settings of one company. */
    record Settings(DayOfWeek firstWeekday, BigDecimal achievementCap, BigDecimal actionBelow, int entryReminderDays,
            int evaluationReminderDays, int trendPeriods, BigDecimal trendPoints, String generalManagerId) {}

    /** What the settings form sends. */
    public record SettingsInput(int firstWeekday, BigDecimal achievementCap, BigDecimal actionBelow,
            int entryReminderDays, int evaluationReminderDays, int trendPeriods, BigDecimal trendPoints,
            String generalManagerId) {}

    private static final List<Band> BANDS = List.of(new Band("Exceeded", BigDecimal.valueOf(110), 5),
            new Band("On target", BigDecimal.valueOf(100), 4), new Band("Below target", BigDecimal.valueOf(80), 3),
            new Band("Well below", BigDecimal.valueOf(60), 2), new Band("Poor", BigDecimal.ZERO, 1));

    private final PerfDb db;
    private final PerfKpiSources sources;
    private final PerfApprovalGrid grid;
    private final PerfReasons reasons;
    private final SettingResolverService companySettings;
    private final AuditService audit;
    private final TransactionTemplate newTx;

    PerfSetup(PerfDb db, PerfKpiSources sources, PerfApprovalGrid grid, PerfReasons reasons,
            SettingResolverService companySettings, AuditService audit, PlatformTransactionManager txm) {
        this.db = db;
        this.sources = sources;
        this.grid = grid;
        this.reasons = reasons;
        this.companySettings = companySettings;
        this.audit = audit;
        this.newTx = new TransactionTemplate(txm);
        this.newTx.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
    }

    /**
     * Writes what a company starts with, once, and adds automatic KPIs a new release brought. Call it before the
     * transaction of a use case: it commits on its own, and the settings row keeps two first users apart.
     */
    public void ensure() {
        Set<String> offered = new HashSet<>();
        sources.all().forEach(k -> offered.add(k.key()));
        boolean ready = Boolean.TRUE.equals(newTx.execute(s -> db.exists("SELECT 1 FROM \"PerfSettings\" WHERE"
                + " \"organizationId\" = ?", org()) && reasons.exist() && db.count("SELECT count(*) FROM \"PerfKpi\" WHERE"
                + " \"organizationId\" = ? AND \"sourceKey\" = ANY(?)", org(), offered) == offered.size()));
        if (ready) {
            return;
        }
        newTx.executeWithoutResult(s -> {
            if (db.update("INSERT INTO \"PerfSettings\" (\"organizationId\") VALUES (?) ON CONFLICT DO NOTHING",
                    org()) == 1) {
                BANDS.forEach(this::insertBand);
                grid.createDefaults();
            }
            // the lock keeps a second first user from adding them too
            db.rows("SELECT 1 FROM \"PerfSettings\" WHERE \"organizationId\" = ? FOR UPDATE", org());
            addAutomaticKpis();
            if (!reasons.exist()) {
                reasons.createDefaults();
            }
        });
    }

    private void addAutomaticKpis() {
        Set<String> known = new HashSet<>(db.strings("SELECT \"sourceKey\" FROM \"PerfKpi\" WHERE \"organizationId\" = ?"
                + " AND \"sourceKey\" IS NOT NULL", org()));
        Set<String> codes = new HashSet<>(db.strings("SELECT upper(code) FROM \"PerfKpi\" WHERE \"organizationId\" = ?",
                org()));
        for (KpiDescriptor k : sources.all()) {
            if (known.contains(k.key())) {
                continue;
            }
            String base = k.key().substring(k.key().indexOf('.') + 1).toUpperCase(Locale.ROOT).replace('_', '-');
            String code = base;
            for (int n = 2; !codes.add(code); n++) {
                code = base + "-" + n;
            }
            db.insert("PerfKpi", Obj.of("code", code, "name", k.name(), "description", k.description(), "area", k.area(),
                    "sourceKey", k.key(), "method", k.method().value(), "unit", k.unit().value(), "lowerIsBetter",
                    k.lowerIsBetter(), "minPeriod", k.minPeriod()));
        }
    }

    // ---- settings ------------------------------------------------------------------------------------------------

    /** The settings; the defaults while the company has none. */
    Settings settings() {
        Map<String, Object> r = db.row("SELECT * FROM \"PerfSettings\" WHERE \"organizationId\" = ?", org());
        if (r == null) {
            return new Settings(DayOfWeek.MONDAY, BigDecimal.valueOf(120), BigDecimal.valueOf(80), 7, 7, 3,
                    BigDecimal.valueOf(5), null);
        }
        return new Settings(DayOfWeek.of(number(r, "firstWeekday")), dec(r.get("achievementCap")),
                dec(r.get("actionBelow")), number(r, "entryReminderDays"), number(r, "evaluationReminderDays"),
                number(r, "trendPeriods"), dec(r.get("trendPoints")), (String) r.get("generalManagerId"));
    }

    private static int number(Map<String, Object> r, String key) {
        return ((Number) r.get(key)).intValue();
    }

    /** The company's weeks and financial year (PER-2, PER-3). */
    PerfPeriod.Calendar calendar() {
        Object month = companySettings.resolve("accounting.fiscalYearStartMonth", SettingContext.EMPTY);
        int first = month == null ? 1 : new BigDecimal(String.valueOf(month)).intValue();
        return new PerfPeriod.Calendar(settings().firstWeekday(), first < 1 || first > 12 ? 1 : first);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSettings() {
        Settings s = settings();
        Map<String, Object> gm = s.generalManagerId() == null ? null : db.row("SELECT e.id, " + PerfAccess.NAME
                + " AS name, e.\"userId\" IS NOT NULL AS \"hasLogin\" FROM \"HrEmployee\" e WHERE e.id = ? AND"
                + " e.\"organizationId\" = ?", s.generalManagerId(), org());
        PerfPeriod.Calendar c = calendar();
        return PerfDb.json(Obj.of("firstWeekday", s.firstWeekday().getValue(), "achievementCap", s.achievementCap(),
                "actionBelow", s.actionBelow(), "entryReminderDays", s.entryReminderDays(), "evaluationReminderDays",
                s.evaluationReminderDays(), "trendPeriods", s.trendPeriods(), "trendPoints", s.trendPoints(),
                "generalManager", gm, "fiscalStartMonth", c.fiscalStartMonth(), "today", today()));
    }

    static LocalDate today() {
        return BusinessZone.today();
    }

    @Transactional
    public Map<String, Object> saveSettings(SettingsInput in) {
        if (in.generalManagerId() != null && !db.exists("SELECT 1 FROM \"HrEmployee\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", in.generalManagerId(), org())) {
            throw ApiException.badRequest("Employee not found");
        }
        Map<String, Object> before = getSettings();
        db.update("UPDATE \"PerfSettings\" SET \"firstWeekday\" = ?, \"achievementCap\" = ?, \"actionBelow\" = ?,"
                        + " \"entryReminderDays\" = ?, \"evaluationReminderDays\" = ?, \"trendPeriods\" = ?,"
                        + " \"trendPoints\" = ?, \"generalManagerId\" = ?, \"updatedAt\" = " + PerfDb.NOW
                        + ", \"updatedBy\" = ? WHERE \"organizationId\" = ?",
                in.firstWeekday(), in.achievementCap(), in.actionBelow(), in.entryReminderDays(),
                in.evaluationReminderDays(), in.trendPeriods(), in.trendPoints(), in.generalManagerId(), PerfDb.user(),
                org());
        Map<String, Object> after = getSettings();
        audit.recordWithCommand(AuditInput.of("PerfSettings", org(), "update", before, after));
        return after;
    }

    // ---- rating bands --------------------------------------------------------------------------------------------

    /** Highest first. */
    List<Band> bands() {
        return db.rows("SELECT name, \"lowerLimit\", score FROM \"PerfRatingBand\" WHERE \"organizationId\" = ?"
                        + " ORDER BY \"lowerLimit\" DESC", org()).stream()
                .map(r -> new Band((String) r.get("name"), dec(r.get("lowerLimit")), number(r, "score"))).toList();
    }

    /** The band of a rounded overall result (CAL-7), or null without one. */
    static Band rate(List<Band> bands, BigDecimal overall) {
        return overall == null ? null
                : bands.stream().filter(b -> overall.compareTo(b.lowerLimit()) >= 0).findFirst().orElse(null);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listBands() {
        return bands().stream().map(PerfSetup::json).toList();
    }

    private static Map<String, Object> json(Band b) {
        return PerfDb.json(Obj.of("name", b.name(), "lowerLimit", b.lowerLimit(), "score", b.score()));
    }

    @Transactional
    public List<Map<String, Object>> saveBands(List<Band> bands) {
        List<Band> sorted = bands.stream().sorted(Comparator.comparing(Band::lowerLimit)).toList();
        if (sorted.isEmpty() || sorted.getFirst().lowerLimit().signum() != 0) {
            throw ApiException.badRequest("The lowest band must start at 0");
        }
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).lowerLimit().compareTo(sorted.get(i - 1).lowerLimit()) == 0) {
                throw ApiException.badRequest("Two bands start at the same limit");
            }
            if (sorted.get(i).score() <= sorted.get(i - 1).score()) {
                throw ApiException.badRequest("A higher band needs a higher score");
            }
        }
        List<Map<String, Object>> before = listBands();
        db.update("DELETE FROM \"PerfRatingBand\" WHERE \"organizationId\" = ?", org());
        sorted.forEach(this::insertBand);
        List<Map<String, Object>> after = listBands();
        audit.recordWithCommand(AuditInput.of("PerfRatingBand", org(), "update", Obj.of("bands", before),
                Obj.of("bands", after)));
        return after;
    }

    private void insertBand(Band b) {
        db.insert("PerfRatingBand", Obj.of("name", b.name().trim(), "lowerLimit", b.lowerLimit(), "score", b.score()));
    }
}
