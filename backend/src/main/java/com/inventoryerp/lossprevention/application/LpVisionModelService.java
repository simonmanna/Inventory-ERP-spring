package com.inventoryerp.lossprevention.application;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI-3 (ADR-S102): the organization's model registry over the installation catalog ({@link LpModelCatalog}). A model
 * in the catalog but not in the registry is "unregistered" and keeps working as before (compatibility); once it is
 * registered it runs only when approved. Approval needs a recorded evaluation (from {@code lp-edge-eval} on the
 * organization's own footage) with precision of at least {@value #MIN_PRECISION_TEXT}, and a second person.
 */
@Service
public class LpVisionModelService {

    static final BigDecimal MIN_PRECISION = new BigDecimal("0.90");
    static final String MIN_PRECISION_TEXT = "0.90";

    /** What an evaluation must carry. */
    public record EvaluationInput(Map<String, Object> report, String notes) {}

    private final JdbcClient jdbc;
    private final LpModelCatalog catalog;
    private final LpScope scope;
    private final AuditService audit;

    public LpVisionModelService(JdbcClient jdbc, LpModelCatalog catalog, LpScope scope, AuditService audit) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.scope = scope;
        this.audit = audit;
    }

    private Map<String, Object> row(String version) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"LpVisionModel\" WHERE \"organizationId\" = ? AND version = ?")
                .params(LpScope.org(), version));
    }

    /** The catalog's models, each with this organization's registry state ({@code unregistered} when none). */
    @Transactional(readOnly = true)
    public Map<String, Object> list() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(jdbc.sql("SELECT * FROM \"LpVisionModel\" WHERE \"organizationId\" ="
                + " ? ORDER BY \"createdAt\"").param(LpScope.org()))) {
            rows.put((String) r.get("version"), r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> models = (List<Map<String, Object>>) catalog.view().get("models");
        for (Map<String, Object> m : models) {
            Map<String, Object> r = rows.remove((String) m.get("version"));
            Map<String, Object> v = new LinkedHashMap<>(m);
            v.put("inCatalog", true);
            v.put("state", r == null ? "unregistered" : r.get("state"));
            v.put("registry", r);
            out.add(v);
        }
        // Registered but no longer offered by the installation: shown, never assignable.
        rows.forEach((version, r) -> out.add(Obj.of("version", version, "detector", r.get("detector"), "inCatalog",
                false, "state", r.get("state"), "registry", r)));
        return Obj.of("models", out, "minPrecision", MIN_PRECISION);
    }

    /** Records (or replaces) the evaluation of a draft model; registers it as a draft first. */
    @Transactional
    public Map<String, Object> evaluate(String version, EvaluationInput dto) {
        LpModelCatalog.Model m = catalog.model(version);
        if (m == null) {
            throw ApiException.badRequest("Unknown model version '" + version + "'");
        }
        Map<String, Object> report = dto.report() == null ? Map.of() : dto.report();
        BigDecimal precision = LpNumbers.decimal(report.get("precision"));
        BigDecimal recall = LpNumbers.decimal(report.get("recall"));
        if (precision == null || recall == null || precision.signum() < 0 || precision.compareTo(BigDecimal.ONE) > 0
                || recall.signum() < 0 || recall.compareTo(BigDecimal.ONE) > 0) {
            throw ApiException.badRequest("report.precision and report.recall must be numbers from 0 to 1");
        }
        BigDecimal samples = LpNumbers.decimal(report.get("samples"));
        if (samples == null || samples.signum() <= 0) {
            throw ApiException.badRequest("report.samples must be the number of labelled samples evaluated");
        }
        Map<String, Object> existing = row(version);
        if (existing != null && !"draft".equals(existing.get("state"))) {
            throw ApiException.badRequest("Only a draft model takes an evaluation");
        }
        String user = TenantContext.userId();
        if (existing == null) {
            jdbc.sql("INSERT INTO \"LpVisionModel\" (id, \"organizationId\", version, detector, sha256, classes,"
                    + " evaluation, \"evaluatedBy\", \"evaluatedAt\", notes) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?,"
                    + " CURRENT_TIMESTAMP, ?)").params(java.util.Arrays.asList(UUID.randomUUID().toString(),
                            LpScope.org(), version, m.detector(), m.sha256(), scope.json(m.classes()),
                            scope.json(report), user, dto.notes())).update();
        } else {
            jdbc.sql("UPDATE \"LpVisionModel\" SET evaluation = ?::jsonb, \"evaluatedBy\" = ?, \"evaluatedAt\" ="
                    + " CURRENT_TIMESTAMP, notes = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                    .params(java.util.Arrays.asList(scope.json(report), user, dto.notes(), existing.get("id")))
                    .update();
        }
        audit.recordInTx(AuditInput.of("LpVisionModel", version, "update", existing == null ? null
                : Obj.of("evaluation", existing.get("evaluation")), Obj.of("evaluation", report)));
        return row(version);
    }

    @Transactional
    public Map<String, Object> approve(String version) {
        Map<String, Object> r = row(version);
        if (r == null || r.get("evaluation") == null) {
            throw ApiException.badRequest("Record an evaluation of the model before approving it");
        }
        if (!"draft".equals(r.get("state"))) {
            throw ApiException.badRequest("Only a draft model can be approved");
        }
        if (catalog.model(version) == null) {
            throw ApiException.badRequest("Unknown model version '" + version + "'");
        }
        BigDecimal precision = LpNumbers.decimal(LpJson.map(r.get("evaluation")).get("precision"));
        if (precision == null || precision.compareTo(MIN_PRECISION) < 0) {
            throw ApiException.badRequest("A model is approved only with an evaluated precision of "
                    + MIN_PRECISION_TEXT + " or more");
        }
        String user = TenantContext.userId();
        if (user != null && user.equals(r.get("evaluatedBy"))) {
            throw ApiException.badRequest("The person who recorded the evaluation cannot approve it");
        }
        jdbc.sql("UPDATE \"LpVisionModel\" SET state = 'approved', \"approvedBy\" = ?, \"approvedAt\" ="
                + " CURRENT_TIMESTAMP, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                .params(java.util.Arrays.asList(user == null ? "api-client" : user, r.get("id"))).update();
        audit.recordInTx(AuditInput.of("LpVisionModel", version, "update", Obj.of("state", "draft"), Obj.of("state",
                "approved")));
        return row(version);
    }

    /** Retires a model: agents set to it get no model at their next configuration fetch. */
    @Transactional
    public Map<String, Object> retire(String version, String reason) {
        Map<String, Object> r = row(version);
        if (r == null) {
            LpModelCatalog.Model m = catalog.model(version);
            if (m == null) {
                throw ApiException.badRequest("Unknown model version '" + version + "'");
            }
            jdbc.sql("INSERT INTO \"LpVisionModel\" (id, \"organizationId\", version, detector, sha256, classes, state,"
                    + " \"retiredBy\", \"retiredAt\", notes) VALUES (?, ?, ?, ?, ?, ?::jsonb, 'retired', ?,"
                    + " CURRENT_TIMESTAMP, ?)").params(java.util.Arrays.asList(UUID.randomUUID().toString(),
                            LpScope.org(), version, m.detector(), m.sha256(), scope.json(m.classes()),
                            TenantContext.userId(), reason)).update();
        } else if ("retired".equals(r.get("state"))) {
            throw ApiException.badRequest("The model is already retired");
        } else {
            jdbc.sql("UPDATE \"LpVisionModel\" SET state = 'retired', \"retiredBy\" = ?, \"retiredAt\" = CURRENT_TIMESTAMP,"
                    + " notes = coalesce(?, notes), \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                    .params(java.util.Arrays.asList(TenantContext.userId(), reason, r.get("id"))).update();
        }
        audit.recordInTx(AuditInput.of("LpVisionModel", version, "update", Obj.of("state", r == null ? "unregistered"
                : r.get("state")), Obj.of("state", "retired", "reason", reason)));
        return row(version);
    }

    /** Null when an agent may run {@code version} here; otherwise why not. Unregistered catalog models may run. */
    public String refusal(String version) {
        if (version == null) {
            return null;
        }
        Map<String, Object> r = row(version);
        if (r == null) {
            return null;
        }
        return switch ((String) r.get("state")) {
            case "approved" -> null;
            case "retired" -> "Model '" + version + "' is retired";
            default -> "Model '" + version + "' is not approved yet";
        };
    }
}
