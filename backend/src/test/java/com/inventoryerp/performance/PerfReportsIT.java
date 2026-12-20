package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.performance.spi.KpiDescriptor;
import com.inventoryerp.performance.spi.KpiSource;
import com.inventoryerp.reporting.application.ReportScheduleService;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.openpdf.text.pdf.PdfReader;
import org.openpdf.text.pdf.parser.PdfTextExtractor;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** REP-1 to REP-6: the five reports of the report centre and the printed scorecard, with what each reader may see. */
class PerfReportsIT extends PerfTestSupport {

    private static final String TARGET_REPORT = "perf.target-vs-actual";
    private static final String SUMMARY = "perf.scorecard-summary";
    private static final String MISSED = "perf.missed-targets";
    private static final String ACTIONS = "perf.corrective-actions";
    private static final String TREND = "perf.trend";

    @Autowired
    ReportScheduleService schedules;

    @Autowired
    List<KpiSource> sources;

    /** A line manager and an employee who may also open the report centre. */
    P manager;
    P staff;
    P stranger;
    String visits;
    String calls;
    LocalDate month;

    @BeforeAll
    void scorecards() {
        String managers = role("Manager with reports", "performance:self", "performance:manage", "report_library:read",
                "report_library:schedule");
        String employees = role("Staff with reports", "performance:self", "report_library:read");
        manager = person("Mary", sales, samuel, managers);
        staff = person("Peter", sales, manager, employees);
        stranger = person("Nora", finance, grace, employees);
        visits = kpi("Visits", "sum", "number");
        calls = kpi("Complaints", "count", "other", "unitLabel", "calls", "lowerIsBetter", true);
        month = today.withDayOfMonth(1).minusMonths(1);
        // three closed months of 78, 82 and 80 percent, then one of 86: improving, and always under its target (TRD-5, TRD-6)
        int[] achieved = {780, 820, 800, 860};
        for (int i = 0; i < achieved.length; i++) {
            finished(month.minusMonths(achieved.length - 1 - i), achieved[i]);
        }
    }

    /** One month of Peter: 1,000 visits and at most 10 complaints, with a late action and an explanation like a formula. */
    private void finished(LocalDate day, int actual) {
        String id = draft(manager, "employee", staff.employeeId(), "month", day, List.of(goal(visits, 1000, "weight", 80),
                goal(calls, 10, "weight", 20))).get("id").asString();
        act(manager, id, "submit");
        JsonNode card = approve(samuel, id);
        enter(staff, goalId(card, 0), day.plusDays(3), actual);
        enter(staff, goalId(card, 1), day.plusDays(4), 10);
        night();
        String reason = find(req(manager, 200, "GET", "/performance/reasons", null), "name", "Staffing").get("id").asString();
        req(manager, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(manager, id).get("version").asInt(),
                "summary", "A hard month", "goals", List.of(body("goalId", goalId(card, 0), "reasonId", reason, "explanation",
                        "=2+3 people were ill", "noActionNote", "They are back"))));
        req(manager, 201, "POST", "/performance/actions", body("goalId", goalId(card, 0), "title", "Plan visits weekly",
                "ownerId", staff.employeeId(), "dueDate", day.plusMonths(1).plusDays(4).toString()));
        act(manager, id, "evaluation/submit");
        assertThat(approve(samuel, id).get("status").asString()).isEqualTo("closed");
    }

    private Map<String, Object> dates(LocalDate from, LocalDate to, Object... options) {
        return body("from", from.toString(), "to", to.toString(), "options", body(options));
    }

    private JsonNode run(P who, String report, Map<String, Object> request) {
        return req(who, 200, "POST", "/reports/run/" + report, request);
    }

    private static JsonNode values(JsonNode result, int row) {
        return result.get("rows").get(row).get("values");
    }

    private static void equals(JsonNode value, String expected) {
        assertThat(new java.math.BigDecimal(value.asString())).isEqualByComparingTo(expected);
    }

    private HttpResponse<byte[]> file(P who, String method, String path, Map<String, Object> body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path)).header(
                "Authorization", "Bearer " + who.token()).header("Content-Type", "application/json");
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(mapper
                .writeValueAsString(body)));
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pdfText(byte[] content) throws Exception {
        try (PdfReader reader = new PdfReader(content)) {
            StringBuilder all = new StringBuilder();
            PdfTextExtractor text = new PdfTextExtractor(reader);
            for (int i = 1; i <= reader.getNumberOfPages(); i++) {
                all.append(text.getTextFromPage(i)).append('\n');
            }
            return all.toString().replaceAll("\\s+", " ");
        }
    }

    // ---- what the rows say -----------------------------------------------------------------------------------------

    /** REP-1, REP-3: every goal with the figures of its scorecard, and no total over different KPIs (REP-4). */
    @Test
    void targetAgainstActual() {
        JsonNode r = run(manager, TARGET_REPORT, dates(month, month.plusDays(20)));
        assertThat(r.get("rows")).hasSize(2);
        JsonNode goal = values(r, 0);
        assertThat(goal.get("owner").asString()).isEqualTo("Peter T");
        assertThat(goal.get("level").asString()).isEqualTo("Employee");
        assertThat(goal.get("kpi").asString()).startsWith("Visits");
        assertThat(goal.get("state").asString()).isEqualTo("Closed");
        assertThat(goal.get("unit").asString()).isEmpty();
        equals(goal.get("target"), "1000");
        equals(goal.get("actual"), "860");
        equals(goal.get("variance"), "-140");
        equals(goal.get("achievement"), "86");
        equals(goal.get("weight"), "80");
        JsonNode second = values(r, 1);
        assertThat(second.get("unit").asString()).isEqualTo("calls");
        equals(second.get("achievement"), "100");
        assertThat(goal.get("status").asString()).isEqualTo("Missed");
        assertThat(second.get("status").asString()).isEqualTo("Met");
        assertThat(r.get("totals").propertyNames()).containsExactly("count");
        String id = r.get("rows").get(0).get("drill").get("_row").get("route").asString().replace("/performance/scorecards/",
                "");
        JsonNode card = card(manager, id);
        num(card.get("goals").get(0).get("actual"), "860");
        assertThat(goal.get("figuresTo").asString()).isEqualTo(card.get("goals").get(0).get("figuresTo").asString());
        // the header of these figures names no accounting basis, no branches and no posting status
        JsonNode header = r.get("header");
        assertThat(header.get("basis").isNull()).isTrue();
        assertThat(header.get("branches").isNull()).isTrue();
        assertThat(header.get("postingStatus").isNull()).isTrue();
    }

    /** A scorecard belongs to the dates in which its period begins; the filters narrow it down (REP-2). */
    @Test
    void filters() {
        assertThat(run(manager, TARGET_REPORT, dates(month.plusDays(1), month.plusDays(25))).get("rows")).isEmpty();
        assertThat(run(manager, TARGET_REPORT, dates(month.minusMonths(3), month)).get("rows")).hasSize(8);
        assertThat(run(manager, TARGET_REPORT, dates(month.minusMonths(3), month, "kpiId", calls)).get("rows")).hasSize(4);
        assertThat(run(manager, SUMMARY, dates(month.minusMonths(3), month, "kpiId", calls)).get("rows")).hasSize(4);
        assertThat(run(manager, TARGET_REPORT, dates(month, month, "periodType", "week")).get("rows")).isEmpty();
        assertThat(run(manager, TARGET_REPORT, dates(month, month, "state", "active")).get("rows")).isEmpty();
        assertThat(run(manager, TARGET_REPORT, dates(month, month, "state", "closed", "departmentId", sales, "employeeId", staff
                .employeeId(), "level", "employee", "periodType", "month")).get("rows")).hasSize(2);
        assertThat(run(manager, TARGET_REPORT, dates(month, month, "departmentId", finance)).get("rows")).isEmpty();
        assertThat(run(manager, TARGET_REPORT, dates(month, month, "teamId", field)).get("rows")).isEmpty();
        JsonNode choices = req(manager, 200, "GET", "/reports/library/" + TARGET_REPORT, null).get("choices");
        assertThat(texts(choices.get("employeeId"), "name")).containsExactly("Peter T");
        assertThat(texts(choices.get("departmentId"), "name")).containsExactly("Sales");
        assertThat(texts(choices.get("kpiId"), "id")).containsExactlyInAnyOrder(visits, calls);
        assertThat(choices.get("teamId")).isEmpty();
        refused(manager, 400, "options.branch is not an option of report " + TARGET_REPORT, "POST", "/reports/run/"
                + TARGET_REPORT, dates(month, month, "branch", "x"));
    }

    @Test
    void summaryOfScorecards() {
        JsonNode row = values(run(manager, SUMMARY, dates(month, month)), 0);
        assertThat(row.get("owner").asString()).isEqualTo("Peter T");
        assertThat(row.get("department").asString()).isEqualTo("Sales");
        assertThat(row.get("state").asString()).isEqualTo("Closed");
        // 0.8 × 86 + 0.2 × 100
        equals(row.get("overall"), "88.8");
        assertThat(row.get("rating").asString()).isEqualTo("Below target");
        assertThat(row.get("goals").asInt()).isEqualTo(2);
        assertThat(row.get("met").asInt()).isEqualTo(1);
        assertThat(row.get("missed").asInt()).isEqualTo(1);
    }

    /** SEC-2: while the approver decides, the rating is shown to the people above and not to the employee. */
    @Test
    void ratingBeforeItIsFinal() {
        LocalDate day = month.minusMonths(8);
        String id = draft(manager, "employee", staff.employeeId(), "month", day, List.of(goal(visits, 1000))).get("id")
                .asString();
        act(manager, id, "submit");
        JsonNode card = approve(samuel, id);
        enter(staff, goalId(card, 0), day.plusDays(3), 1000);
        night();
        act(manager, id, "evaluation/submit");
        JsonNode above = values(run(manager, SUMMARY, dates(day, day)), 0);
        assertThat(above.get("state").asString()).isEqualTo("Evaluation waits for approval");
        assertThat(above.get("rating").asString()).isEqualTo("On target");
        JsonNode own = values(run(staff, SUMMARY, dates(day, day)), 0);
        equals(own.get("overall"), "100");
        assertThat(own.get("rating").isNull()).isTrue();
        assertThat(run(manager, SUMMARY, dates(day, day, "state", "evaluation_waits_for_approval")).get("rows")).hasSize(1);
        assertThat(run(manager, MISSED, dates(day, day)).get("rows")).isEmpty();
    }

    @Test
    void missedTargetsWithReasons() {
        JsonNode r = run(manager, MISSED, dates(month.minusMonths(1), month));
        assertThat(r.get("rows")).hasSize(2);
        JsonNode row = values(r, 0);
        assertThat(row.get("kpi").asString()).startsWith("Visits");
        equals(row.get("variance"), "-140");
        assertThat(row.get("reason").asString()).isEqualTo("Staffing");
        assertThat(row.get("explanation").asString()).isEqualTo("=2+3 people were ill");
        assertThat(row.get("action").asString()).isEqualTo("Plan visits weekly");
        assertThat(req(manager, 200, "GET", "/reports/library/" + MISSED, null).get("defaultPeriod").asString()).isEqualTo(
                "LAST_MONTH");
        assertThat(req(manager, 200, "GET", "/reports/library/" + ACTIONS, null).get("defaultPeriod").asString()).isEqualTo(
                "THIS_MONTH");
    }

    @Test
    void correctiveActions() {
        LocalDate due = month.plusDays(4); // of the month before the last one
        JsonNode r = run(manager, ACTIONS, dates(due, due));
        assertThat(r.get("rows")).hasSize(1);
        JsonNode row = values(r, 0);
        assertThat(row.get("title").asString()).isEqualTo("Plan visits weekly");
        assertThat(row.get("person").asString()).isEqualTo("Peter T");
        assertThat(row.get("state").asString()).isEqualTo("Overdue");
        assertThat(row.get("daysLate").asLong()).isEqualTo(java.time.temporal.ChronoUnit.DAYS.between(due, today));
        assertThat(row.get("owner").asString()).isEqualTo("Peter T");
        assertThat(run(manager, ACTIONS, dates(due, due, "state", "overdue")).get("rows")).hasSize(1);
        assertThat(run(manager, ACTIONS, dates(due, due, "state", "done")).get("rows")).isEmpty();
        assertThat(run(manager, ACTIONS, dates(due, due, "kpiId", calls)).get("rows")).isEmpty();
        assertThat(run(staff, ACTIONS, dates(due, due)).get("rows")).hasSize(1);
        assertThat(run(stranger, ACTIONS, dates(due, due)).get("rows")).isEmpty();
    }

    /** REP-1: the same figures as the trends page, which reads closed scorecards. */
    @Test
    void trend() {
        JsonNode r = run(manager, TREND, body("asOf", today.toString(), "options", body("periods", "4", "employeeId", staff
                .employeeId())));
        assertThat(texts(r.get("columns"), "key")).containsExactly("owner", "level", "kpi", "p0", "p1", "p2", "p3", "change",
                "trend");
        assertThat(r.get("rows")).hasSize(3);
        JsonNode overall = values(r, 0);
        assertThat(overall.get("kpi").asString()).isEqualTo("Overall result");
        equals(overall.get("p0"), "82.4");
        equals(overall.get("p3"), "88.8");
        JsonNode goal = values(r, 1);
        assertThat(goal.get("kpi").asString()).startsWith("Visits");
        List<String> page = new ArrayList<>();
        JsonNode kpi = find(req(manager, 200, "GET", "/performance/trends/owner?level=employee&ownerId=" + staff.employeeId()
                + "&periodType=month&periods=4&date=" + month, null).get("kpis"), "kpiId", visits);
        for (int i = 0; i < 4; i++) {
            page.add(kpi.get("points").get(i).get("achievement").asString());
            equals(goal.get("p" + i), page.get(i));
        }
        assertThat(page).containsExactly("78", "82", "80", "86");
        equals(goal.get("change"), "6");
        assertThat(goal.get("trend").asString()).isEqualTo("Improving, Consistently under target");
        assertThat(kpi.get("trend").get("direction").asString()).isEqualTo("improving");
        // twelve months by themselves; those before the first closed scorecard are left out (B43), and the heads are short
        assertThat(texts(run(manager, TREND, body("options", body("employeeId", staff.employeeId()))).get("columns"), "label"))
                .containsExactly("Owner", "Level", "KPI", shortName(month.minusMonths(3)), shortName(month.minusMonths(2)),
                        shortName(month.minusMonths(1)), shortName(month), "Change in points", "Trend");
        refused(manager, 400, "options.periods must be between 2 and 26", "POST", "/reports/run/" + TREND, body("options",
                body("periods", "27")));
    }

    private static String shortName(LocalDate month) {
        return month.format(DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH));
    }

    // ---- who may read what -----------------------------------------------------------------------------------------

    /** REP-5, SEC-3: a report holds what the reader could also open, and nothing of other people or companies. */
    @Test
    void onlyWhatTheReaderMayOpen() {
        Map<String, Object> all = dates(month.minusMonths(6), month);
        assertThat(run(staff, TARGET_REPORT, all).get("rows")).hasSize(8);
        for (String report : List.of(TARGET_REPORT, SUMMARY, MISSED, ACTIONS)) {
            assertThat(run(stranger, report, all).get("rows")).as(report).isEmpty();
        }
        assertThat(run(stranger, TREND, body("options", body())).get("rows")).isEmpty();
        assertThat(req(stranger, 200, "GET", "/reports/library/" + SUMMARY, null).get("choices").get("employeeId")).isEmpty();
        Res other = call("POST", "/reports/run/" + SUMMARY, all, adminToken);
        assertThat(other.status()).isEqualTo(200);
        assertThat(other.raw().body()).doesNotContain("Peter");
    }

    /** SEC-1: the reports are not even named to somebody without a permission of the module, or when it is switched off. */
    @Test
    void hiddenWithoutTheModule() {
        P clerk = person("Clara", finance, grace, role("Reports only", "report_library:read"));
        assertThat(categories(clerk)).doesNotContain("16");
        refused(clerk, 404, "Report " + SUMMARY + " not found", "POST", "/reports/run/" + SUMMARY, Map.of());
        refused(clerk, 404, "Report " + SUMMARY + " not found", "GET", "/reports/library/" + SUMMARY, null);
        P reader = person("Rita", finance, grace, role("Reads everything", "report_library:read", "performance:read"));
        assertThat(categories(reader)).contains("16");
        assertThat(run(reader, SUMMARY, dates(month, month, "employeeId", staff.employeeId())).get("rows")).hasSize(1);
        req(boss, 200, "PATCH", "/feature-flags/modules/performance/disable", null);
        try {
            assertThat(categories(reader)).doesNotContain("16");
            refused(reader, 404, "Report " + SUMMARY + " not found", "POST", "/reports/run/" + SUMMARY, Map.of());
        } finally {
            req(boss, 201, "POST", "/feature-flags/modules/performance/enable", null);
        }
        assertThat(categories(reader)).contains("16");
    }

    private List<String> categories(P who) {
        return texts(req(who, 200, "GET", "/reports/library", null), "code");
    }

    /** REP-5: a scheduled report follows the present rights of whoever scheduled it. */
    @Test
    void scheduledReportFollowsPresentRights() {
        String rights = role("May schedule", "performance:read", "report_library:read", "report_library:schedule");
        P planner = person("Tom", finance, grace, rights);
        String id = req(planner, 201, "POST", "/reports/schedules", body("reportId", SUMMARY, "name", "Every day", "format",
                "xlsx", "frequency", "DAILY", "hourOfDay", 6, "params", dates(month, month, "employeeId", staff.employeeId()),
                "recipients", List.of())).get("id").asString();
        assertThat(delivered(id, planner)).isEqualTo(1);
        req(boss, 200, "PATCH", "/roles/" + rights, body("permissions", List.of("performance:self", "report_library:read",
                "report_library:schedule")));
        assertThat(delivered(id, planner)).isZero();
    }

    /** Runs the schedule as the job does and returns how many rows its report had. */
    private int delivered(String schedule, P owner) {
        jdbc.sql("UPDATE \"ReportSchedule\" SET \"nextRunAt\" = now() - interval '1 minute' WHERE id = ?").param(schedule)
                .update();
        assertThat(schedules.runDue(Instant.now())).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT \"lastStatus\" FROM \"ReportSchedule\" WHERE id = ?").param(schedule).query(String.class)
                .single()).isEqualTo("OK");
        return jdbc.sql("SELECT \"rowCount\" FROM \"ReportRun\" WHERE trigger = 'SCHEDULE' AND \"createdBy\" = ? ORDER BY"
                + " \"createdAt\" DESC LIMIT 1").param(owner.userId()).query(Integer.class).single();
    }

    /** Every text the server sends in English is in the lists the web client translates (ADR-S104: no text without a phrase). */
    @Test
    void everyTextCanBeTranslated() {
        Set<String> known = WebTexts.known();
        for (KpiSource source : sources) {
            for (KpiDescriptor k : source.kpis()) {
                assertThat(known).as(k.key()).contains(k.name(), k.description(), k.report());
            }
        }
        assertThat(known).containsAll(texts(req(boss, 200, "GET", "/performance/rating-bands", null), "name"));
        assertThat(known).containsAll(texts(req(boss, 200, "GET", "/performance/reasons", null), "name"));
        for (String report : List.of(TARGET_REPORT, SUMMARY, MISSED, ACTIONS, TREND)) {
            JsonNode definition = req(manager, 200, "GET", "/reports/library/" + report, null).get("definition");
            assertThat(known).contains(definition.get("title").asString(), definition.get("description").asString());
            for (JsonNode option : definition.get("options")) {
                assertThat(known).contains(option.get("label").asString());
                // the empty choice is the screen's own "All"
                assertThat(option.get("choices").valueStream().map(c -> c.asString().replace('_', ' ')).filter(c -> !c
                        .isEmpty() && !known.contains(c)).toList()).as(option.get("key").asString()).isEmpty();
            }
            JsonNode result = run(manager, report, report.equals(TREND) ? body("options", body("periods", "2")) : dates(month,
                    month));
            assertThat(known).as(report).containsAll(texts(result.get("columns"), "label").stream().filter(l -> !l.matches(
                    "[A-Z][a-z]+ \\d{4}")).toList());
        }
    }

    // ---- files -----------------------------------------------------------------------------------------------------

    /** REP-1: the same rows as CSV, Excel and PDF; what somebody typed never becomes a formula. */
    @Test
    void exports() throws Exception {
        Map<String, Object> request = dates(month, month);
        HttpResponse<byte[]> csv = file(manager, "POST", "/reports/run/" + MISSED + "/export?format=csv", request);
        assertThat(csv.statusCode()).isEqualTo(200);
        String text = new String(csv.body(), StandardCharsets.UTF_8);
        assertThat(text).contains("Missed Targets and Reasons", ",1000,860,-140,86.00,", "'=2+3 people were ill");
        assertThat(text).doesNotContain("Branches:", "basis", "null");

        HttpResponse<byte[]> xlsx = file(manager, "POST", "/reports/run/" + TARGET_REPORT + "/export?format=xlsx", request);
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(xlsx.body()))) {
            Row goal = null;
            for (Row row : book.getSheetAt(0)) {
                Cell first = row.getCell(0);
                if (first != null && "Peter T".equals(first.toString()) && goal == null) {
                    goal = row;
                }
            }
            assertThat(goal).isNotNull();
            assertThat(goal.getCell(5).getNumericCellValue()).isEqualTo(1000);
            assertThat(goal.getCell(6).getNumericCellValue()).isEqualTo(860);
            assertThat(goal.getCell(8).getNumericCellValue()).isEqualTo(86);
        }

        HttpResponse<byte[]> pdf = file(manager, "POST", "/reports/run/" + SUMMARY + "/export?format=pdf", request);
        assertThat(pdfText(pdf.body())).contains("Scorecard Summary", "Peter T", "88.80%", "Below target");
    }

    /** REP-6: one scorecard on paper, with its goals, results, reasons, actions and approvals. */
    @Test
    void scorecardAsPdf() throws Exception {
        String id = run(manager, SUMMARY, dates(month, month)).get("rows").get(0).get("drill").get("_row").get("route")
                .asString().replace("/performance/scorecards/", "");
        HttpResponse<byte[]> pdf = file(manager, "GET", CARDS + "/" + id + "/pdf", null);
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Disposition").orElse("")).isEqualTo(
                "attachment; filename=\"scorecard-Peter-T-month-" + month + ".pdf\"");
        // the reader of the test puts neighbouring cells together without a space
        assertThat(pdfText(pdf.body())).contains("Scorecard: Peter T", "Overall result88.8%", "RatingBelow target",
                "1,000860-14086%Missed", "10 calls10 calls0 calls100%Met", "Staffing=2+3 people were illThey are back",
                "Summary: A hard month", "Plan visits weeklyVisits", "Overdue", "Still open from earlier periods",
                "Targets Submitted", "Evaluation Submitted", "Approved");
        assertThat(file(staff, "GET", CARDS + "/" + id + "/pdf", null).statusCode()).isEqualTo(200);
        assertThat(file(stranger, "GET", CARDS + "/" + id + "/pdf", null).statusCode()).isEqualTo(404);
        Res other = call("GET", CARDS + "/" + id + "/pdf", null, adminToken);
        assertThat(other.status()).isEqualTo(404);
    }

    /** SEC-2 on paper: an evaluation that is not approved yet is missing from the employee's copy. */
    @Test
    void unfinishedEvaluationIsNotPrintedForTheEmployee() throws Exception {
        LocalDate day = month.minusMonths(10);
        String id = draft(manager, "employee", staff.employeeId(), "month", day, List.of(goal(visits, 1000))).get("id")
                .asString();
        act(manager, id, "submit");
        JsonNode card = approve(samuel, id);
        enter(staff, goalId(card, 0), day.plusDays(3), 500);
        night();
        req(manager, 200, "PUT", CARDS + "/" + id + "/evaluation", body("version", card(manager, id).get("version").asInt(),
                "summary", "Only for his manager", "goals", List.of()));
        assertThat(pdfText(file(manager, "GET", CARDS + "/" + id + "/pdf", null).body())).contains("Only for his manager");
        assertThat(pdfText(file(staff, "GET", CARDS + "/" + id + "/pdf", null).body())).doesNotContain("Only for his manager")
                .contains("500");
    }
}
