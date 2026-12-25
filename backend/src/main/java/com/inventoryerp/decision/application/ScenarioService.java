package com.inventoryerp.decision.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.BudgetService;
import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scenarios (ADR-S107 DC-1, DC-2): business, pricing, cash-flow, working-capital and expansion assumptions on a frozen
 * baseline, run by the pure engines, every run stored with its hashes and frozen inputs so it can be verified.
 * Nothing here writes outside the {@code Dc*} tables (DC-RULE-1), except a draft budget through
 * {@link BudgetService#create} when a final business scenario is adopted (DC-BUD-1).
 */
@Service
public class ScenarioService {

    /** The kinds of scenario (V882). */
    public static final List<String> KINDS = List.of("business", "pricing", "cashflow", "working_capital",
            "expansion");

    /** Assumptions of one kind; exactly the field of the scenario's kind is set. */
    public record AssumptionSet(ScenarioModel.Assumptions business, PricingModel.Assumptions pricing,
            PlanningModel.CashFlowAssumptions cashflow, PlanningModel.WorkingCapitalAssumptions workingCapital,
            PlanningModel.ExpansionAssumptions expansion) {

        public static AssumptionSet of(ScenarioModel.Assumptions business) {
            return new AssumptionSet(business, null, null, null, null);
        }

        /** The assumptions of {@code kind}. */
        Object of(String kind) {
            return switch (kind) {
                case "business" -> business;
                case "pricing" -> pricing;
                case "cashflow" -> cashflow;
                case "working_capital" -> workingCapital;
                default -> expansion;
            };
        }

        int given() {
            int n = 0;
            for (Object o : new Object[] {business, pricing, cashflow, workingCapital, expansion}) {
                n += o == null ? 0 : 1;
            }
            return n;
        }
    }

    /**
     * DC-CF-1, DC-WC-2, DC-EXP-1: the company settings a planning run used, frozen with the run so that a later change
     * of the settings does not change what verify recomputes.
     */
    public record PlanningInputs(BigDecimal minimumCash, BigDecimal discountRate) {}

    /** DC-WC-2: what a working-capital run is compared by. */
    public record WorkingCapitalTotals(BigDecimal released, BigDecimal annualCarryingValue, BigDecimal dso,
            BigDecimal dio, BigDecimal dpo, BigDecimal ccc) {}

    /** DC-BUD-1: the draft budget made from a final business scenario. */
    public record BudgetAdoption(String budgetId, String name, String status, String from, String to, int lines,
            List<Skipped> skipped, List<String> notBudgeted) {}

    public record Skipped(String accountId, String code, String name, String reason) {}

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
    private final DcSettingsService settings;
    private final BudgetService budgets;
    private final AccountResolverService accounts;

    ScenarioService(DcDb db, BaselineService baselines, PricingFacts pricing, DcAudit audit,
            DcSettingsService settings, BudgetService budgets, AccountResolverService accounts) {
        this.db = db;
        this.baselines = baselines;
        this.pricing = pricing;
        this.audit = audit;
        this.settings = settings;
        this.budgets = budgets;
        this.accounts = accounts;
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
        return compute(s.kind(), state(s.baselineId()), a, null).result();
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
            Object totals = switch (r.result()) {
                case ScenarioEngine.Result br -> br.totals();
                case PricingEngine.Result pr -> pr.totals();
                case CashFlowEngine.Result cr -> cr.summary();
                case WorkingCapitalEngine.Result wr -> new WorkingCapitalTotals(wr.released(),
                        wr.annualCarryingValue(), wr.ratios().dso(), wr.ratios().dio(), wr.ratios().dpo(),
                        wr.ratios().ccc());
                case ExpansionEngine.Result er -> er.metrics();
                default -> null;
            };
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
        Class<?> type = resultType((String) r.get("kind"));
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
        Class<?> type = resultType(kind);
        boolean intact = DcHash.sha256(DcHash.canonical(DcHash.read((String) r.get("result"), type))).equals(stored);
        BaselineService.Verification bv = baselines.verifyStored((String) r.get("baselineId"));
        AssumptionSet a = assumptions((String) r.get("scenarioId"), kind, ((Number) r.get("version")).intValue());
        String engineVersion = (String) r.get("engineVersion");
        if (!engineVersion.equals(engineVersion(kind))) {
            return new RunVerification(runId, intact, bv.intact(), false, stored, null);
        }
        BusinessState s = state((String) r.get("baselineId"));
        Object again = compute(kind, s, a, DcDb.str(r.get("inputs"))).result();
        String recomputed = DcHash.sha256(DcHash.canonical(again));
        return new RunVerification(runId, intact, bv.intact(), recomputed.equals(stored), stored, recomputed);
    }

    private Run execute(Summary s, int version, AssumptionSet a, boolean store) {
        BusinessState state = state(s.baselineId());
        long started = System.nanoTime();
        Computed c = compute(s.kind(), state, a, null);
        Object result = c.result();
        String inputsText = c.inputsText();
        String engine = c.engine();
        String engineVersion = c.engineVersion();
        int ms = (int) ((System.nanoTime() - started) / 1_000_000);
        String resultText = DcHash.canonical(result);
        String assumptionsHash = DcHash.sha256(DcHash.canonical(a.of(s.kind())));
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
        String text = DcHash.canonical(a.of(kind));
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
        return switch (kind) {
            case "business" -> new AssumptionSet(DcHash.read(text, ScenarioModel.Assumptions.class), null, null, null,
                    null);
            case "pricing" -> new AssumptionSet(null, DcHash.read(text, PricingModel.Assumptions.class), null, null,
                    null);
            case "cashflow" -> new AssumptionSet(null, null, DcHash.read(text,
                    PlanningModel.CashFlowAssumptions.class), null, null);
            case "working_capital" -> new AssumptionSet(null, null, null, DcHash.read(text,
                    PlanningModel.WorkingCapitalAssumptions.class), null);
            default -> new AssumptionSet(null, null, null, null, DcHash.read(text,
                    PlanningModel.ExpansionAssumptions.class));
        };
    }

    private record Computed(Object result, String inputsText, String engine, String engineVersion) {}

    /** Runs the engine of {@code kind}; {@code frozenInputs} (from a stored run) replaces reading them anew. */
    private Computed compute(String kind, BusinessState state, AssumptionSet a, String frozenInputs) {
        if (kind.equals("business")) {
            return new Computed(ScenarioEngine.run(state, a.business()), null, ScenarioEngine.NAME,
                    ScenarioEngine.VERSION);
        }
        if (kind.equals("pricing")) {
            PricingModel.validate(a.pricing());
            PricingModel.Inputs in = frozenInputs != null ? DcHash.read(frozenInputs, PricingModel.Inputs.class)
                    : pricing.inputs(state, a.pricing().lookback(), productIds(a.pricing()));
            return new Computed(PricingEngine.run(in, a.pricing()), DcHash.canonical(in), PricingEngine.NAME,
                    PricingEngine.VERSION);
        }
        PlanningInputs in = frozenInputs != null ? DcHash.read(frozenInputs, PlanningInputs.class) : planningInputs();
        String text = DcHash.canonical(in);
        return switch (kind) {
            case "cashflow" -> new Computed(CashFlowEngine.run(state, a.cashflow(), in.minimumCash()), text,
                    CashFlowEngine.NAME, CashFlowEngine.VERSION);
            case "working_capital" -> new Computed(WorkingCapitalEngine.run(state, a.workingCapital(),
                    in.discountRate()), text, WorkingCapitalEngine.NAME, WorkingCapitalEngine.VERSION);
            default -> new Computed(ExpansionEngine.run(state, a.expansion(), in.discountRate()), text,
                    ExpansionEngine.NAME, ExpansionEngine.VERSION);
        };
    }

    private PlanningInputs planningInputs() {
        DcSettingsService.Settings set = settings.get();
        return new PlanningInputs(set.minimumCash(), set.discountRate());
    }

    private static Class<?> resultType(String kind) {
        return switch (kind) {
            case "business" -> ScenarioEngine.Result.class;
            case "pricing" -> PricingEngine.Result.class;
            case "cashflow" -> CashFlowEngine.Result.class;
            case "working_capital" -> WorkingCapitalEngine.Result.class;
            default -> ExpansionEngine.Result.class;
        };
    }

    private static String engineVersion(String kind) {
        return switch (kind) {
            case "business" -> ScenarioEngine.VERSION;
            case "pricing" -> PricingEngine.VERSION;
            case "cashflow" -> CashFlowEngine.VERSION;
            case "working_capital" -> WorkingCapitalEngine.VERSION;
            default -> ExpansionEngine.VERSION;
        };
    }

    private void validate(String kind, AssumptionSet a, BusinessState s) {
        if (kind.equals("business")) {
            ScenarioModel.validate(a.business(), s);
            ScenarioEngine.run(s, a.business());
        } else if (kind.equals("cashflow")) {
            CashFlowEngine.run(s, a.cashflow(), BigDecimal.ZERO);
        } else if (kind.equals("working_capital")) {
            PlanningModel.validate(a.workingCapital());
        } else if (kind.equals("expansion")) {
            PlanningModel.validate(a.expansion());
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
        if (kind == null || !KINDS.contains(kind)) {
            throw ApiException.badRequest("kind must be one of business, pricing, cashflow, working_capital,"
                    + " expansion");
        }
        if (a == null || a.given() != 1 || a.of(kind) == null) {
            throw ApiException.badRequest("Give the assumptions of the scenario's kind only");
        }
    }

    // ------------------------------------------------------------------------------------------- DC-BUD adopt

    /**
     * DC-BUD-1: a final business scenario becomes a DRAFT budget through {@link BudgetService#create}: one line per
     * account and projected month, on the account's normal side (contra revenue as a positive amount); accounts that
     * cannot be budgeted and negative months are listed, not written; driver lines without an account (new costs,
     * new income, extra deductions) are listed as not budgeted. The budget stays draft until accounting approves it.
     */
    @Transactional
    public BudgetAdoption adoptAsBudget(String id, String budgetName) {
        Summary s = summary(id);
        if (!s.kind().equals("business")) {
            throw ApiException.badRequest("Only a business scenario can become a budget");
        }
        if (!s.status().equals("final")) {
            throw ApiException.badRequest("Finalize the scenario before adopting it as a budget");
        }
        String n = budgetName == null || budgetName.isBlank() ? truncate(s.name()) : name(budgetName);
        AssumptionSet a = assumptions(id, s.kind(), s.currentVersion());
        BusinessState state = state(s.baselineId());
        ScenarioEngine.Projection p = ScenarioEngine.project(state, a.business());
        Map<String, AccountMeta> meta = accounts.meta(p.accounts().keySet());
        List<BudgetService.LineInput> lines = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (AccountLine l : state.accounts()) {
            AccountMeta m = meta.get(l.id());
            String reason = m == null ? "Account not found" : !m.isPostable() ? "Summary account"
                    : !m.isActive() ? "Inactive account" : !m.allowBudgeting() ? "Budgeting not allowed" : null;
            if (reason != null) {
                skipped.add(new Skipped(l.id(), l.code(), l.name(), reason));
                continue;
            }
            BigDecimal[] v = p.accounts().get(l.id());
            boolean negative = false;
            for (int i = 0; i < v.length; i++) {
                BigDecimal amount = (l.section().equals("contra_revenue") ? v[i].negate() : v[i])
                        .setScale(2, RoundingMode.HALF_UP);
                if (amount.signum() < 0) {
                    negative = true;
                } else if (amount.signum() > 0) {
                    lines.add(new BudgetService.LineInput(l.id(), p.months().get(i), amount, null));
                }
            }
            if (negative) {
                skipped.add(new Skipped(l.id(), l.code(), l.name(), "Negative months left out"));
            }
        }
        List<String> notBudgeted = new ArrayList<>();
        for (ScenarioModel.Driver d : a.business().driversOrEmpty()) {
            if (d.type().equals("new_fixed_cost") || d.type().equals("new_income")) {
                notBudgeted.add(d.label());
            } else if (d.type().equals("deductions_pts")) {
                notBudgeted.add("Additional deductions from revenue");
            }
        }
        YearMonth first = YearMonth.parse(p.months().getFirst());
        YearMonth last = YearMonth.parse(p.months().getLast());
        String branch = state.branchScope().size() == 1 ? state.branchScope().getFirst() : null;
        Map<String, Object> b = budgets.create(new BudgetService.BudgetInput(n, first.getYear(),
                first.atDay(1).toString(), last.atEndOfMonth().toString(), branch, null,
                "Adopted from Decision Center scenario \"" + s.name() + "\", version " + s.currentVersion()
                        + (s.lastRunId() == null ? "" : ", run " + s.lastRunId()), lines));
        String budgetId = String.valueOf(b.get("id"));
        audit.record("scenario", id, "adopt_budget", Map.of("budgetId", budgetId, "lines", lines.size(),
                "version", s.currentVersion()));
        return new BudgetAdoption(budgetId, n, String.valueOf(b.get("status")), first.toString(), last.toString(),
                lines.size(), skipped, notBudgeted);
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
