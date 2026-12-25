package com.inventoryerp.decision.application;

import com.inventoryerp.shared.web.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Business and pricing scenarios (DC-SCN-7..12, ADR-S107 DC-1): saved assumptions on a frozen baseline, run by the pure
 * engines, every run stored with its hashes so it can be verified. Nothing here writes outside the {@code Dc*}
 * tables (DC-RULE-1).
 */
@Service
public class ScenarioService {

    /** Assumptions of one kind; exactly the field of the scenario's kind is set. */
    public record AssumptionSet(ScenarioModel.Assumptions business, PricingModel.Assumptions pricing) {}

    public record Summary(String id, String name, String description, String kind, String status, String baselineId,
            java.time.LocalDate baselineAsOf, int currentVersion, Instant createdAt, String createdBy,
            Instant updatedAt, Instant finalizedAt, String lastRunId, Instant lastRunAt, String lastRunHash) {}

    public record Version(int version, String assumptionsHash, String note, Instant createdAt, String createdBy) {}

    public record Detail(Summary scenario, AssumptionSet assumptions, List<Version> versions, Run lastRun) {}

    public record Run(String id, String scenarioId, int version, String baselineId, String engine,
            String engineVersion, String assumptionsHash, String inputsHash, String resultHash, int durationMs,
            Instant createdAt, String createdBy, Object result) {}

    public record RunVerification(String runId, boolean resultIntact, boolean baselineIntact, boolean reproduced,
            String storedHash, String recomputedHash) {}

    public record CompareRow(String scenarioId, String name, String kind, String baselineId, String runId,
            int version, Object totals) {}

    public record Comparison(boolean sameBaseline, List<CompareRow> scenarios) {}

    private final DcDb db;
    private final BaselineService baselines;
    private final PricingFacts pricing;
    private final DcAudit audit;

    ScenarioService(DcDb db, BaselineService baselines, PricingFacts pricing, DcAudit audit) {
        this.db = db;
        this.baselines = baselines;
        this.pricing = pricing;
        this.audit = audit;
    }

    /** DC-SCN-4: the three starting points for a business scenario. */
    public Map<String, ScenarioModel.Assumptions> templates() {
        return new java.util.TreeMap<>(ScenarioModel.templates());
    }

    @Transactional(readOnly = true)
    public List<Summary> list(String status, String kind) {
        List<Summary> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows(SUMMARY + " WHERE s.\"organizationId\" = ?"
                + " AND (?::text IS NULL OR s.status = ?) AND (?::text IS NULL OR s.kind = ?)"
                + " ORDER BY s.\"updatedAt\" DESC, s.id LIMIT 200", DcDb.org(), status, status, kind, kind)) {
            Summary s = toSummary(r);
            if (baselines.visible(s.baselineId())) {
                out.add(s);
            }
        }
        return out;
    }

    /** DC-SCN-7: a new draft on the given baseline, or on a baseline frozen now. */
    @Transactional
    public Detail create(String name, String description, String kind, String baselineId, AssumptionSet a,
            String note) {
        String n = name(name);
        checkKind(kind, a);
        String base = baselineId;
        if (base == null || base.isBlank()) {
            base = baselines.create(null, List.of(), "scenario", "For scenario " + n).id();
        }
        BusinessState s = state(base);
        validate(kind, a, s);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", n);
        row.put("description", blank(description));
        row.put("kind", kind);
        row.put("baselineId", base);
        row.put("createdBy", DcDb.user());
        row.put("updatedBy", DcDb.user());
        String id = db.insert("DcScenario", row);
        String hash = saveVersion(id, 1, kind, a, note);
        audit.record("scenario", id, "create", Map.of("kind", kind, "baselineId", base, "assumptionsHash", hash));
        return get(id);
    }

    @Transactional(readOnly = true)
    public Detail get(String id) {
        Summary s = summary(id);
        List<Version> versions = db.rows("SELECT version, \"assumptionsHash\", note, \"createdAt\", \"createdBy\" FROM"
                + " \"DcScenarioVersion\" WHERE \"scenarioId\" = ? AND \"organizationId\" = ? ORDER BY version DESC",
                id, DcDb.org()).stream().map(r -> new Version(((Number) r.get("version")).intValue(),
                (String) r.get("assumptionsHash"), DcDb.str(r.get("note")), (Instant) r.get("createdAt"),
                DcDb.str(r.get("createdBy")))).toList();
        return new Detail(s, assumptions(id, s.kind(), s.currentVersion()), versions,
                s.lastRunId() == null ? null : run(s.lastRunId()));
    }

    /** DC-SCN-8: a new version of a draft (assumptions and, optionally, name and description). */
    @Transactional
    public Detail update(String id, String name, String description, AssumptionSet a, String note) {
        Summary s = lockedDraft(id);
        checkKind(s.kind(), a);
        validate(s.kind(), a, state(s.baselineId()));
        int next = s.currentVersion() + 1;
        String hash = saveVersion(id, next, s.kind(), a, note);
        db.update("UPDATE \"DcScenario\" SET \"currentVersion\" = ?, name = ?, description = ?, \"updatedAt\" ="
                + " CURRENT_TIMESTAMP, \"updatedBy\" = ? WHERE id = ? AND \"organizationId\" = ?", next,
                name == null ? s.name() : name(name), description == null ? s.description() : blank(description),
                DcDb.user(), id, DcDb.org());
        audit.record("scenario", id, "version", Map.of("version", next, "assumptionsHash", hash));
        return get(id);
    }

    /** DC-SCN-9: runs the current version and stores the run. */
    @Transactional
    public Run run(String id, boolean store) {
        Summary s = summary(id);
        if (store && s.status().equals("archived")) {
            throw ApiException.badRequest("An archived scenario cannot be run");
        }
        AssumptionSet a = assumptions(id, s.kind(), s.currentVersion());
        return execute(s, s.currentVersion(), a, store);
    }

    /** DC-SCN-10: runs assumptions on the scenario's baseline without saving anything (the editor's live view). */
    @Transactional(readOnly = true)
    public Object preview(String id, AssumptionSet a) {
        Summary s = summary(id);
        checkKind(s.kind(), a);
        BusinessState state = state(s.baselineId());
        if (s.kind().equals("business")) {
            return ScenarioEngine.run(state, a.business());
        }
        PricingModel.validate(a.pricing());
        PricingModel.Inputs in = pricing.inputs(state, a.pricing().lookback(), productIds(a.pricing()));
        return PricingEngine.run(in, a.pricing());
    }

    /** DC-SCN-11: a run of the current version is required; the scenario becomes read-only and pins its baseline. */
    @Transactional
    public Detail finalizeScenario(String id) {
        Summary s = lockedDraft(id);
        long runs = db.count("SELECT count(*) FROM \"DcScenarioRun\" WHERE \"scenarioId\" = ? AND version = ? AND"
                + " \"organizationId\" = ?", id, s.currentVersion(), DcDb.org());
        if (runs == 0) {
            throw ApiException.badRequest("Run the scenario before finalizing it");
        }
        db.update("UPDATE \"DcScenario\" SET status = 'final', \"finalizedAt\" = CURRENT_TIMESTAMP, \"finalizedBy\" = ?,"
                + " \"updatedAt\" = CURRENT_TIMESTAMP, \"updatedBy\" = ? WHERE id = ? AND \"organizationId\" = ?",
                DcDb.user(), DcDb.user(), id, DcDb.org());
        db.update("UPDATE \"DcBaselineSnapshot\" SET pinned = true WHERE id = ? AND \"organizationId\" = ?",
                s.baselineId(), DcDb.org());
        audit.record("scenario", id, "finalize", Map.of("version", s.currentVersion()));
        return get(id);
    }

    @Transactional
    public Detail archive(String id) {
        Summary s = summary(id);
        if (s.status().equals("archived")) {
            throw ApiException.badRequest("The scenario is already archived");
        }
        db.update("UPDATE \"DcScenario\" SET status = 'archived', \"updatedAt\" = CURRENT_TIMESTAMP, \"updatedBy\" = ?"
                + " WHERE id = ? AND \"organizationId\" = ?", DcDb.user(), id, DcDb.org());
        audit.record("scenario", id, "archive", Map.of("from", s.status()));
        return get(id);
    }

    /** DC-SCN-12: a new draft with the same baseline and the current assumptions. */
    @Transactional
    public Detail copy(String id, String name) {
        Summary s = summary(id);
        AssumptionSet a = assumptions(id, s.kind(), s.currentVersion());
        String n = name == null || name.isBlank() ? truncate("Copy of " + s.name()) : name(name);
        Detail d = create(n, s.description(), s.kind(), s.baselineId(), a, "Copied from version "
                + s.currentVersion() + " of " + s.name());
        audit.record("scenario", d.scenario().id(), "copy", Map.of("from", id));
        return d;
    }

    /** DC-SCN-13: the latest runs of 2–5 scenarios side by side. */
    @Transactional(readOnly = true)
    public Comparison compare(List<String> ids) {
        Set<String> unique = new LinkedHashSet<>(ids == null ? List.of() : ids);
        if (unique.size() < 2 || unique.size() > 5) {
            throw ApiException.badRequest("Compare between 2 and 5 scenarios");
        }
        List<CompareRow> rows = new ArrayList<>();
        Set<String> bases = new LinkedHashSet<>();
        for (String id : unique) {
            Summary s = summary(id);
            if (s.lastRunId() == null) {
                throw ApiException.badRequest("Scenario " + s.name() + " has not been run");
            }
            Run r = run(s.lastRunId());
            bases.add(s.baselineId());
            Object totals = r.result() instanceof ScenarioEngine.Result br ? br.totals()
                    : r.result() instanceof PricingEngine.Result pr ? pr.totals() : null;
            rows.add(new CompareRow(id, s.name(), s.kind(), s.baselineId(), r.id(), r.version(), totals));
        }
        return new Comparison(bases.size() == 1, rows);
    }

    @Transactional(readOnly = true)
    public Run run(String runId) {
        Map<String, Object> r = db.row("SELECT r.*, r.result::text AS \"resultText\", s.kind FROM \"DcScenarioRun\" r"
                + " JOIN \"DcScenario\" s ON s.id = r.\"scenarioId\" WHERE r.id = ? AND r.\"organizationId\" = ?",
                runId, DcDb.org());
        if (r == null || !baselines.visible((String) r.get("baselineId"))) {
            throw ApiException.notFound("Run not found");
        }
        Class<?> type = "business".equals(r.get("kind")) ? ScenarioEngine.Result.class : PricingEngine.Result.class;
        return new Run((String) r.get("id"), (String) r.get("scenarioId"), ((Number) r.get("version")).intValue(),
                (String) r.get("baselineId"), (String) r.get("engine"), (String) r.get("engineVersion"),
                (String) r.get("assumptionsHash"), DcDb.str(r.get("inputsHash")), (String) r.get("resultHash"),
                ((Number) r.get("durationMs")).intValue(), (Instant) r.get("createdAt"), DcDb.str(r.get("createdBy")),
                DcHash.read((String) r.get("resultText"), type));
    }

    /** DC-RULE-3: the stored result is intact, the baseline is intact, and running again gives the same hash. */
    @Transactional(readOnly = true)
    public RunVerification verify(String runId) {
        Map<String, Object> r = db.row("SELECT r.id, r.\"scenarioId\", r.version, r.\"baselineId\", r.\"engineVersion\","
                + " r.result::text AS result, r.\"resultHash\", r.inputs::text AS inputs, r.\"inputsHash\", s.kind"
                + " FROM \"DcScenarioRun\" r JOIN \"DcScenario\" s ON s.id = r.\"scenarioId\""
                + " WHERE r.id = ? AND r.\"organizationId\" = ?", runId, DcDb.org());
        if (r == null || !baselines.visible((String) r.get("baselineId"))) {
            throw ApiException.notFound("Run not found");
        }
        String kind = (String) r.get("kind");
        String stored = (String) r.get("resultHash");
        Class<?> type = kind.equals("business") ? ScenarioEngine.Result.class : PricingEngine.Result.class;
        boolean intact = DcHash.sha256(DcHash.canonical(DcHash.read((String) r.get("result"), type))).equals(stored);
        BaselineService.Verification bv = baselines.verifyStored((String) r.get("baselineId"));
        AssumptionSet a = assumptions((String) r.get("scenarioId"), kind, ((Number) r.get("version")).intValue());
        String engineVersion = (String) r.get("engineVersion");
        String expected = kind.equals("business") ? ScenarioEngine.VERSION : PricingEngine.VERSION;
        if (!engineVersion.equals(expected)) {
            return new RunVerification(runId, intact, bv.intact(), false, stored, null);
        }
        BusinessState s = state((String) r.get("baselineId"));
        Object again;
        if (kind.equals("business")) {
            again = ScenarioEngine.run(s, a.business());
        } else {
            PricingModel.Inputs in = DcHash.read((String) r.get("inputs"), PricingModel.Inputs.class);
            again = PricingEngine.run(in, a.pricing());
        }
        String recomputed = DcHash.sha256(DcHash.canonical(again));
        return new RunVerification(runId, intact, bv.intact(), recomputed.equals(stored), stored, recomputed);
    }

    private Run execute(Summary s, int version, AssumptionSet a, boolean store) {
        BusinessState state = state(s.baselineId());
        long started = System.nanoTime();
        Object result;
        String inputsText = null;
        String engine;
        String engineVersion;
        if (s.kind().equals("business")) {
            result = ScenarioEngine.run(state, a.business());
            engine = ScenarioEngine.NAME;
            engineVersion = ScenarioEngine.VERSION;
        } else {
            PricingModel.validate(a.pricing());
            PricingModel.Inputs in = pricing.inputs(state, a.pricing().lookback(), productIds(a.pricing()));
            inputsText = DcHash.canonical(in);
            result = PricingEngine.run(in, a.pricing());
            engine = PricingEngine.NAME;
            engineVersion = PricingEngine.VERSION;
        }
        int ms = (int) ((System.nanoTime() - started) / 1_000_000);
        String resultText = DcHash.canonical(result);
        String assumptionsHash = DcHash.sha256(DcHash.canonical(s.kind().equals("business") ? a.business()
                : a.pricing()));
        if (!store) {
            return new Run(null, s.id(), version, s.baselineId(), engine, engineVersion, assumptionsHash,
                    inputsText == null ? null : DcHash.sha256(inputsText), DcHash.sha256(resultText), ms, null, null,
                    result);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("scenarioId", s.id());
        row.put("version", version);
        row.put("baselineId", s.baselineId());
        row.put("engine", engine);
        row.put("engineVersion", engineVersion);
        row.put("assumptionsHash", assumptionsHash);
        row.put("inputs", inputsText == null ? null : DcDb.jsonb(inputsText));
        row.put("inputsHash", inputsText == null ? null : DcHash.sha256(inputsText));
        row.put("result", DcDb.jsonb(resultText));
        row.put("resultHash", DcHash.sha256(resultText));
        row.put("durationMs", ms);
        row.put("createdBy", DcDb.user());
        String id = db.insert("DcScenarioRun", row);
        return run(id);
    }

    private String saveVersion(String scenarioId, int version, String kind, AssumptionSet a, String note) {
        String text = DcHash.canonical(kind.equals("business") ? a.business() : a.pricing());
        String hash = DcHash.sha256(text);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("scenarioId", scenarioId);
        row.put("version", version);
        row.put("assumptions", DcDb.jsonb(text));
        row.put("assumptionsHash", hash);
        row.put("note", blank(note));
        row.put("createdBy", DcDb.user());
        db.insert("DcScenarioVersion", row);
        return hash;
    }

    private AssumptionSet assumptions(String scenarioId, String kind, int version) {
        Map<String, Object> r = db.row("SELECT assumptions::text AS a FROM \"DcScenarioVersion\" WHERE \"scenarioId\" = ?"
                + " AND version = ? AND \"organizationId\" = ?", scenarioId, version, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Scenario version not found");
        }
        String text = (String) r.get("a");
        return kind.equals("business") ? new AssumptionSet(DcHash.read(text, ScenarioModel.Assumptions.class), null)
                : new AssumptionSet(null, DcHash.read(text, PricingModel.Assumptions.class));
    }

    private void validate(String kind, AssumptionSet a, BusinessState s) {
        if (kind.equals("business")) {
            ScenarioModel.validate(a.business(), s);
            ScenarioEngine.run(s, a.business());
        } else {
            PricingModel.validate(a.pricing());
            Set<String> ids = productIds(a.pricing());
            long found = db.count("SELECT count(*) FROM \"Product\" WHERE \"organizationId\" = ? AND id = ANY(?)"
                    + " AND \"deletedAt\" IS NULL", DcDb.org(), ids);
            if (found != ids.size()) {
                throw ApiException.badRequest("Every product of a pricing scenario must exist");
            }
        }
    }

    private static Set<String> productIds(PricingModel.Assumptions a) {
        Set<String> ids = new LinkedHashSet<>();
        a.itemsOrEmpty().forEach(i -> ids.add(i.productId()));
        return ids;
    }

    private static void checkKind(String kind, AssumptionSet a) {
        if (!"business".equals(kind) && !"pricing".equals(kind)) {
            throw ApiException.badRequest("kind must be business or pricing");
        }
        if (a == null || (kind.equals("business") ? a.business() == null || a.pricing() != null
                : a.pricing() == null || a.business() != null)) {
            throw ApiException.badRequest("Give the assumptions of the scenario's kind: business or pricing");
        }
    }

    private BusinessState state(String baselineId) {
        return baselines.get(baselineId).state();
    }

    private Summary lockedDraft(String id) {
        Map<String, Object> r = db.row("SELECT status FROM \"DcScenario\" WHERE id = ? AND \"organizationId\" = ?"
                + " FOR UPDATE", id, DcDb.org());
        if (r == null) {
            throw ApiException.notFound("Scenario not found");
        }
        Summary s = summary(id);
        if (!s.status().equals("draft")) {
            throw ApiException.badRequest("Only a draft scenario can be changed");
        }
        return s;
    }

    private static final String SUMMARY = """
            SELECT s.id, s.name, s.description, s.kind, s.status, s."baselineId", b."asOf" AS "baselineAsOf",
                   s."currentVersion", s."createdAt", s."createdBy", s."updatedAt", s."finalizedAt",
                   lr.id AS "lastRunId", lr."createdAt" AS "lastRunAt", lr."resultHash" AS "lastRunHash"
              FROM "DcScenario" s JOIN "DcBaselineSnapshot" b ON b.id = s."baselineId"
              LEFT JOIN LATERAL (SELECT r.id, r."createdAt", r."resultHash" FROM "DcScenarioRun" r
                                  WHERE r."scenarioId" = s.id AND r.version = s."currentVersion"
                                  ORDER BY r."createdAt" DESC, r.id DESC LIMIT 1) lr ON true""";

    private Summary summary(String id) {
        Map<String, Object> r = db.row(SUMMARY + " WHERE s.id = ? AND s.\"organizationId\" = ?", id, DcDb.org());
        if (r == null || !baselines.visible((String) r.get("baselineId"))) {
            throw ApiException.notFound("Scenario not found");
        }
        return toSummary(r);
    }

    private static Summary toSummary(Map<String, Object> r) {
        Object asOf = r.get("baselineAsOf");
        return new Summary((String) r.get("id"), (String) r.get("name"), DcDb.str(r.get("description")),
                (String) r.get("kind"), (String) r.get("status"), (String) r.get("baselineId"),
                asOf instanceof java.sql.Date d ? d.toLocalDate() : (java.time.LocalDate) asOf,
                ((Number) r.get("currentVersion")).intValue(), (Instant) r.get("createdAt"),
                DcDb.str(r.get("createdBy")), (Instant) r.get("updatedAt"), (Instant) r.get("finalizedAt"),
                DcDb.str(r.get("lastRunId")), (Instant) r.get("lastRunAt"), DcDb.str(r.get("lastRunHash")));
    }

    private static String name(String name) {
        if (name == null || name.isBlank() || name.trim().length() > 120) {
            throw ApiException.badRequest("name is required (at most 120 characters)");
        }
        return name.trim();
    }

    private static String truncate(String v) {
        return v.length() > 120 ? v.substring(0, 120) : v;
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
