package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.dec;
import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.PermissionService;
import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiFilter;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The KPI library (spec section 5): automatic KPIs of the modules, and the ones a company types in. */
@Service
public class PerfKpiService {

    /**
     * What the KPI form sends. Method, unit, direction, shortest period and area of an automatic KPI belong to its source
     * (KPI-4) and are ignored only when they are unchanged.
     */
    public record KpiInput(String code, String name, String description, String area, String method, String unit,
            String unitLabel, boolean lowerIsBetter, String minPeriod, BigDecimal defaultTarget,
            BigDecimal defaultWeight, String ownerId, BigDecimal aheadLimit, BigDecimal onTrackLimit,
            BigDecimal atRiskLimit, boolean isActive) {}

    /** Filters somebody may put on a typed-in KPI: they only say what is meant by the figure. */
    static final Set<KpiFilter> TYPED_FILTERS = EnumSet.of(KpiFilter.BRANCH, KpiFilter.CATEGORY, KpiFilter.COST_CENTRE,
            KpiFilter.PROJECT);

    private static final String SELECT = "SELECT k.*, " + PerfAccess.NAME + " AS \"ownerName\", EXISTS (SELECT 1 FROM"
            + " \"PerfGoal\" g JOIN \"PerfGoalTarget\" t ON t.\"goalId\" = g.id WHERE g.\"kpiId\" = k.id) AS used"
            + " FROM \"PerfKpi\" k LEFT JOIN \"HrEmployee\" e ON e.id = k.\"ownerId\" WHERE k.\"organizationId\" = ?";

    private final PerfDb db;
    private final PerfKpiSources sources;
    private final PermissionService permissions;
    private final AuditService audit;

    PerfKpiService(PerfDb db, PerfKpiSources sources, PermissionService permissions, AuditService audit) {
        this.db = db;
        this.sources = sources;
        this.permissions = permissions;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(String search, String area, Boolean isActive, int page, int pageSize) {
        StringBuilder where = new StringBuilder();
        List<Object> params = new ArrayList<>(List.of(org()));
        if (search != null && !search.isBlank()) {
            where.append(" AND (k.name ILIKE ? OR k.code ILIKE ?)");
            String like = "%" + search.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            params.add(like);
            params.add(like);
        }
        if (area != null && !area.isBlank()) {
            where.append(" AND k.area = ?");
            params.add(area);
        }
        if (isActive != null) {
            where.append(" AND k.\"isActive\" = ?");
            params.add(isActive);
        }
        long total = db.count("SELECT count(*) FROM \"PerfKpi\" k WHERE k.\"organizationId\" = ?" + where,
                params.toArray());
        params.add(pageSize);
        params.add((long) (page - 1) * pageSize);
        List<Map<String, Object>> rows = db.rows(SELECT + where + " ORDER BY array_position(ARRAY['sales', 'finance',"
                + " 'stock', 'purchasing', 'staff', 'projects'], k.area) NULLS LAST, k.area, k.name, k.id LIMIT ? OFFSET ?",
                params.toArray());
        return PageResult.of(rows.stream().map(this::json).toList(), page, pageSize, total);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        return json(require(id));
    }

    /** The stored KPI with {@code used}, 404 otherwise. */
    Map<String, Object> require(String id) {
        Map<String, Object> row = db.row(SELECT + " AND k.id = ?", org(), id);
        if (row == null) {
            throw ApiException.notFound("KPI not found");
        }
        return row;
    }

    /** The definition plus what its source allows, and whether the reader may put it on a scorecard (SEC-5). */
    private Map<String, Object> json(Map<String, Object> row) {
        Map<String, Object> out = PerfDb.json(row);
        out.remove("organizationId");
        out.remove("ownerId");
        out.remove("ownerName");
        out.put("owner", row.get("ownerId") == null ? null : Obj.of("id", row.get("ownerId"), "name",
                row.get("ownerName")));
        String key = (String) row.get("sourceKey");
        KpiDescriptor d = sources.find(key);
        out.put("automatic", key != null);
        out.put("scopes", scopes(key, d));
        out.put("filters", (key == null ? TYPED_FILTERS : d == null ? Set.<KpiFilter>of() : d.filters()).stream().sorted()
                .map(KpiFilter::key).toList());
        out.put("requiredFilters", d == null ? List.of() : d.requiredFilters().stream().sorted().map(KpiFilter::key)
                .toList());
        out.put("report", d == null ? null : d.report());
        out.put("reportRoute", d == null ? null : d.reportRoute());
        out.put("allowed", key == null || d != null && allowed(d));
        out.put("closed", key == null ? null : d == null ? "This figure is not part of this installation"
                : sources.closed(key));
        return out;
    }

    private static List<String> scopes(String key, KpiDescriptor d) {
        if (key == null) {
            return List.of("people", "company");
        }
        List<String> out = new ArrayList<>();
        if (d != null && d.people()) {
            out.add("people");
        }
        if (d != null && d.company()) {
            out.add("company");
        }
        return out;
    }

    /** SEC-5: holds the permission of the report the figure must equal, and the cost permission where it shows cost. */
    boolean allowed(KpiDescriptor d) {
        return permissions.current().containsAll(d.permissions());
    }

    @Transactional
    public Map<String, Object> create(KpiInput in) {
        Map<String, Object> data = common(in);
        data.put("code", code(in));
        data.put("area", in.area().trim());
        data.put("method", in.method());
        data.put("unit", in.unit());
        data.put("unitLabel", unitLabel(in));
        data.put("lowerIsBetter", in.lowerIsBetter());
        data.put("minPeriod", in.minPeriod());
        data.put("createdBy", PerfDb.user());
        String id = write(() -> db.insert("PerfKpi", data));
        audit.recordWithCommand(AuditInput.of("PerfKpi", id, "create", null, PerfDb.json(data)));
        return get(id);
    }

    @Transactional
    public Map<String, Object> update(String id, KpiInput in) {
        db.rows("SELECT 1 FROM \"PerfKpi\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> before = require(id);
        boolean automatic = before.get("sourceKey") != null;
        boolean redefined = !Objects.equals(before.get("method"), in.method())
                || !Objects.equals(before.get("unit"), in.unit())
                || !Objects.equals(before.get("lowerIsBetter"), in.lowerIsBetter());
        if (automatic && (redefined || !Objects.equals(before.get("minPeriod"), in.minPeriod())
                || !Objects.equals(before.get("area"), in.area()))) {
            throw ApiException.badRequest("Method, unit, direction, shortest period and area of an automatic KPI come from"
                    + " its source");
        }
        if (redefined && Boolean.TRUE.equals(before.get("used"))) {
            throw ApiException.badRequest("This KPI is already used on a submitted scorecard, so its method, unit and"
                    + " direction cannot change. Create a new KPI instead");
        }
        Map<String, Object> data = common(in);
        data.put("code", code(in));
        data.put("area", in.area().trim());
        data.put("method", in.method());
        data.put("unit", in.unit());
        data.put("unitLabel", automatic ? before.get("unitLabel") : unitLabel(in));
        data.put("lowerIsBetter", in.lowerIsBetter());
        data.put("minPeriod", in.minPeriod());
        write(() -> db.patch("PerfKpi", id, data));
        Map<String, Object> was = new LinkedHashMap<>();
        data.keySet().forEach(k -> was.put(k, before.get(k)));
        audit.recordWithCommand(AuditInput.of("PerfKpi", id, "update", PerfDb.json(was), PerfDb.json(data)));
        return get(id);
    }

    private Map<String, Object> common(KpiInput in) {
        if (in.ownerId() != null && !db.exists("SELECT 1 FROM \"HrEmployee\" WHERE id = ? AND \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL", in.ownerId(), org())) {
            throw ApiException.badRequest("Employee not found");
        }
        if (in.aheadLimit().compareTo(in.onTrackLimit()) <= 0 || in.onTrackLimit().compareTo(in.atRiskLimit()) <= 0) {
            throw ApiException.badRequest("The limits must go down: ahead, on track, at risk");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", in.name().trim());
        data.put("description", blankToNull(in.description()));
        data.put("defaultTarget", in.defaultTarget());
        data.put("defaultWeight", in.defaultWeight());
        data.put("ownerId", in.ownerId());
        data.put("aheadLimit", in.aheadLimit());
        data.put("onTrackLimit", in.onTrackLimit());
        data.put("atRiskLimit", in.atRiskLimit());
        data.put("isActive", in.isActive());
        data.put("updatedBy", PerfDb.user());
        return data;
    }

    /** The code typed in, else one made of the name. */
    private static String code(KpiInput in) {
        String code = in.code() == null || in.code().isBlank()
                ? in.name().trim().toUpperCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "-") : in.code().trim();
        return code.length() > 40 ? code.substring(0, 40) : code;
    }

    private static String unitLabel(KpiInput in) {
        String label = blankToNull(in.unitLabel());
        if ("other".equals(in.unit()) && label == null) {
            throw ApiException.badRequest("Type the unit, for example visits");
        }
        return "other".equals(in.unit()) ? label : null;
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static <T> T write(java.util.function.Supplier<T> body) {
        try {
            return body.get();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("Another KPI already has this code");
        }
    }
}
