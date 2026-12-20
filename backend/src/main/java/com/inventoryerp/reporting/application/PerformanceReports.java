package com.inventoryerp.reporting.application;

import static com.inventoryerp.reporting.application.Tables.date;
import static com.inventoryerp.reporting.application.Tables.note;
import static com.inventoryerp.reporting.application.Tables.number;
import static com.inventoryerp.reporting.application.Tables.pct;
import static com.inventoryerp.reporting.application.Tables.text;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.performance.spi.PerformanceFacts;
import com.inventoryerp.performance.spi.PerformanceFacts.Filter;
import com.inventoryerp.performance.spi.PerformanceFacts.Trends;
import com.inventoryerp.reporting.spi.FilterKey;
import com.inventoryerp.reporting.spi.OptionSpec;
import com.inventoryerp.reporting.spi.ReportBody;
import com.inventoryerp.reporting.spi.ReportBody.Column;
import com.inventoryerp.reporting.spi.ReportBody.Drill;
import com.inventoryerp.reporting.spi.ReportCategory;
import com.inventoryerp.reporting.spi.ReportContext;
import com.inventoryerp.reporting.spi.ReportDefinition;
import com.inventoryerp.reporting.spi.ReportProvider;
import com.inventoryerp.reporting.spi.ReportRequest;
import com.inventoryerp.shared.web.ApiException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Performance and goals (ADR-S104, REP-1 to REP-5): target against actual, scorecards, missed targets with their reasons,
 * corrective actions and results over time. A report holds what its reader may open in the module, so everybody who may
 * open the report centre may run it. Figures of different KPIs are never added: there is no total.
 */
@Component
@ConditionalOnProperty(name = {"app.modules.performance", "app.modules.hr"}, havingValue = "true")
public class PerformanceReports implements ReportProvider {

    static final String TARGETS = "perf.target-vs-actual";
    static final String SCORECARDS = "perf.scorecard-summary";
    static final String MISSED = "perf.missed-targets";
    static final String ACTIONS = "perf.corrective-actions";
    static final String TREND = "perf.trend";

    private static final int MIN_PERIODS = 2;
    private static final int MAX_PERIODS = 26;

    private final PerformanceFacts facts;

    public PerformanceReports(PerformanceFacts facts) {
        this.facts = facts;
    }

    @Override
    public List<ReportDefinition> definitions() {
        OptionSpec length = OptionSpec.select("periodType", "Length of the period", "", "", "week", "month", "quarter", "year");
        OptionSpec state = OptionSpec.select("state", "State", "approved", "approved", "active", "to_be_evaluated",
                "evaluation_waits_for_approval", "closed", "waiting_for_approval", "draft");
        return List.of(
                report(TARGETS, "Target vs Actual", "Every goal with its target, its figure and the difference. Scorecards"
                        + " whose period begins in the chosen dates.", FilterKey.PERIOD, length, state),
                report(SCORECARDS, "Scorecard Summary", "The result of every scorecard with its rating and the goals met and"
                        + " missed. Scorecards whose period begins in the chosen dates.", FilterKey.PERIOD, length, state),
                report(MISSED, "Missed Targets and Reasons", "The goals that closed scorecards missed, why, and what is done"
                        + " about it. Scorecards whose period begins in the chosen dates.", FilterKey.PERIOD, length),
                report(ACTIONS, "Corrective Actions", "What was agreed about missed targets, by whom and until when. Actions"
                        + " due in the chosen dates.", FilterKey.PERIOD, OptionSpec.select("state", "State", "", "", "open",
                                "overdue", "done", "cancelled")),
                report(TREND, "Performance Trend", "The achievement of every closed period side by side, and whether it is"
                        + " improving or declining. Periods that were over on the chosen date.", FilterKey.AS_OF, OptionSpec
                                .select("periodType", "Length of the period", "month", "week", "month", "quarter", "year"),
                        OptionSpec.number("periods", "Number of periods", "12")));
    }

    private static ReportDefinition report(String id, String title, String description, FilterKey dates,
            OptionSpec... own) {
        OptionSpec[] options = Stream.concat(Stream.of(own), Stream.of(OptionSpec.select("level", "Level", "", "", "company",
                "department", "team", "employee"), OptionSpec.choice("departmentId", "Department"), OptionSpec.choice("teamId",
                        "Team"), OptionSpec.choice("employeeId", "Employee"), OptionSpec.choice("kpiId", "KPI")))
                .toArray(OptionSpec[]::new);
        return ReportDefinition.of(id, ReportCategory.PERFORMANCE, title, description, "OPERATIONAL",
                Permissions.REPORT_LIBRARY__READ, List.of(dates), options);
    }

    @Override
    public boolean available() {
        return facts.available();
    }

    @Override
    public Map<String, List<Choice>> choices(ReportDefinition definition) {
        Map<String, List<Choice>> out = new java.util.HashMap<>();
        facts.choices().forEach((key, list) -> out.put(key, list.stream().map(c -> new Choice(c.id(), c.name())).toList()));
        return out;
    }

    /** Goals are evaluated once their period is over, so a month that has just begun has no missed target yet. */
    @Override
    public String defaultPeriod(ReportDefinition definition) {
        return MISSED.equals(definition.id()) ? "LAST_MONTH" : "THIS_MONTH";
    }

    @Override
    public ReportBody run(ReportContext ctx) {
        return switch (ctx.definition().id()) {
            case TARGETS -> table(ctx, facts.goals(filter(ctx)), PerformanceReports::scorecard, text("owner", "Owner"), text(
                    "level", "Level"), text("period", "Period"), text("kpi", "KPI"), text("unit", "Unit"), number("target",
                            "Target"), number("actual", "Actual"), number("variance", "Variance"), pct("achievement",
                                    "Achievement"), pct("weight", "Weight"), text("status", "Status"), text("state", "State"),
                    date("figuresTo", "Figures until"));
            case SCORECARDS -> table(ctx, facts.scorecards(filter(ctx)), PerformanceReports::scorecard, text("owner", "Owner"),
                    text("level", "Level"), text("department", "Department"), text("period", "Period"), text("state", "State"),
                    pct("overall", "Overall result"), text("rating", "Rating"), number("goals", "Goals"), number("met",
                            "Goals met"), number("missed", "Goals missed"), date("figuresTo", "Figures until"));
            case MISSED -> table(ctx, facts.missed(filter(ctx)), PerformanceReports::scorecard, text("owner", "Owner"), text(
                    "level", "Level"), text("period", "Period"), text("kpi", "KPI"), text("unit", "Unit"), number("target",
                            "Target"), number("actual", "Actual"), number("variance", "Variance"), pct("achievement",
                                    "Achievement"), text("reason", "Reason"), note("explanation", "Explanation"), note("action",
                                            "Corrective action"));
            case ACTIONS -> table(ctx, facts.actions(filter(ctx)), r -> Drill.route(r.get("scorecardId") == null
                    ? "/performance/actions" : "/performance/scorecards/" + r.get("scorecardId") + "?tab=actions"), text("title",
                            "Action"), text("person", "Responsible"), date("dueDate", "Due date"), text("state", "State"), number(
                                    "daysLate", "Days late"), note("result", "Result"), text("kpi", "KPI"), text("owner",
                                            "Scorecard of"), text("period", "Period"));
            case TREND -> trend(ctx);
            default -> throw ApiException.notFound("Report " + ctx.definition().id() + " not found");
        };
    }

    /** The names of the states as the screens write them, by the word the filter uses. */
    private static final Map<String, String> STATES = Map.of("to_be_evaluated", "review", "evaluation_waits_for_approval",
            "evaluated", "waiting_for_approval", "submitted");

    private static Filter filter(ReportContext ctx) {
        ReportRequest r = ctx.request();
        String state = r.option("state");
        return new Filter(ctx.current().from(), ctx.current().to(), r.option("periodType"), r.option("level"), r.option(
                "departmentId"), r.option("teamId"), r.option("employeeId"), r.option("kpiId"), state == null ? null : STATES
                        .getOrDefault(state, state));
    }

    private static Drill scorecard(Map<String, Object> row) {
        return Drill.route("/performance/scorecards/" + row.get("scorecardId"));
    }

    /** One line for each row, without a total (REP-4). */
    private static ReportBody table(ReportContext ctx, List<Map<String, Object>> rows, Function<Map<String, Object>, Drill> to,
            Column... columns) {
        Tables.Builder t = new Tables.Builder(ctx.zone(), columns);
        rows.stream().limit(PerformanceFacts.MAX_ROWS).forEach(r -> t.add("line", 0, false, r, Map.of("_row", to.apply(r)),
                false));
        if (rows.size() > PerformanceFacts.MAX_ROWS) {
            t.check("COMPLETE", "All rows are shown", false, "Only the first " + PerformanceFacts.MAX_ROWS
                    + " rows are shown. Choose fewer dates or one department.");
        }
        return t.build(false);
    }

    private ReportBody trend(ReportContext ctx) {
        ReportRequest r = ctx.request();
        int periods = r.intOption("periods");
        if (periods < MIN_PERIODS || periods > MAX_PERIODS) {
            throw ApiException.badRequest("options.periods must be between " + MIN_PERIODS + " and " + MAX_PERIODS);
        }
        LocalDate yesterday = ctx.today().minusDays(1); // a period is over once its last day is
        Trends trends = facts.trends(r.option("periodType"), ctx.asOf().isAfter(yesterday) ? yesterday : ctx.asOf(), periods,
                filter(ctx));
        List<Column> columns = new ArrayList<>(List.of(text("owner", "Owner"), text("level", "Level"), text("kpi", "KPI")));
        for (int i = 0; i < trends.periods().size(); i++) {
            columns.add(pct("p" + i, trends.periods().get(i)));
        }
        columns.add(number("change", "Change in points"));
        columns.add(text("trend", "Trend"));
        return table(ctx, trends.rows(), row -> Drill.route((String) row.get("route")), columns.toArray(Column[]::new));
    }
}
