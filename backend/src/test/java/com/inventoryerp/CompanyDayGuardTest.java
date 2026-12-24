package com.inventoryerp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR-S105: the company's time zone cuts every business day. This test keeps it that way: new code that takes "today"
 * or the day of a moment from the UTC clock fails here, with the function to use instead. Such a day is wrong for the
 * first two or three hours after midnight in East Africa, so no ordinary test notices it.
 */
class CompanyDayGuardTest {

    private static final Path MAIN = Path.of("src/main/java/com/inventoryerp");
    private static final Path MIGRATIONS = Path.of("src/main/resources/db/migration");

    /** "Now" without a zone, or in UTC: use {@code BusinessZone.today()}. */
    private static final Pattern UTC_NOW = Pattern.compile("\\b(LocalDate|LocalDateTime|LocalTime|YearMonth|MonthDay|Year"
            + "|ZonedDateTime|OffsetDateTime)\\s*\\.now\\(\\s*((java\\.time\\.)?(ZoneOffset\\.UTC|Clock\\.systemUTC\\(\\)"
            + "|ZoneId\\.of\\(\"UTC\"\\)))?\\s*\\)");

    /** A moment put on the UTC calendar: use {@code BusinessZone.day(at)}. */
    private static final Pattern UTC_CUT = Pattern.compile("\\.at(Offset|Zone)\\(\\s*(java\\.time\\.)?(ZoneOffset\\.UTC"
            + "|ZoneId\\.of\\(\"UTC\"\\))\\s*\\)|\\b(LocalDate|LocalDateTime|ZonedDateTime)\\.ofInstant\\([^;]{0,120}?,"
            + "\\s*(java\\.time\\.)?ZoneOffset\\.UTC\\s*\\)");

    /** A day cut in SQL by the session's clock: use {@code company_today()}. */
    private static final Pattern SQL_TODAY = Pattern.compile("\\bCURRENT_DATE\\b|\\bLOCALTIMESTAMP\\b"
            + "|\\b(now\\(\\)|CURRENT_TIMESTAMP|clock_timestamp\\(\\))\\s*::\\s*date\\b"
            + "|\\bdate_trunc\\('(day|week|month|quarter|year)',\\s*(now\\(\\)|CURRENT_TIMESTAMP)");

    /** {@code column::date}: use {@code company_day(column)}. A parameter, a literal or NULL may be cast. */
    private static final Pattern SQL_CAST = Pattern.compile("((?:\\b\\w+\\.)?(?:\\\\?\"\\w+\\\\?\"|\\b[a-z]\\w*))\\s*::\\s*date\\b");

    /** The company's zone has one reader; a second one would skip its rules for old and unknown zone names. */
    private static final Pattern ZONE_LOOKUP = Pattern.compile("SELECT timezone FROM");

    /**
     * Files that work on the UTC clock on purpose, with the number of places. Stored wall times (fiscal periods, typed
     * dates, trading dates) have their date in UTC; file names, backups and demo data have no company.
     */
    private static final Map<String, Integer> CUTS_ALLOWED = Map.ofEntries(
            Map.entry("accounting/application/AccountingDay.java", 2),          // ledger wall clock (ADR-S070)
            Map.entry("accounting/application/BankReconciliationService.java", 1), // key that finds repeated imports
            Map.entry("accounting/application/CashSessionService.java", 1),     // trading date, already cut
            Map.entry("accounting/application/FiscalPeriodControl.java", 3),    // period bounds are wall times
            Map.entry("accounting/application/PeriodCloseChecklistService.java", 1), // period end
            Map.entry("accounting/application/TaxSettlementService.java", 2),   // settlement bounds are wall times
            Map.entry("backup/application/BackupService.java", 2),              // file names
            Map.entry("core/application/FiscalPeriodService.java", 2),          // period bounds
            Map.entry("core/application/PaymentTermService.java", 1),           // a typed base date
            Map.entry("fixedasset/application/AssetBookService.java", 1),       // a typed date, checked first
            Map.entry("hr/application/HrPayrollInputService.java", 1),          // payroll period end
            Map.entry("hr/application/HrPayrollService.java", 1),               // payroll period start
            Map.entry("intercompany/application/IntercompanyConsolidationService.java", 1), // a timestamp, not a day
            Map.entry("inventory/application/StockService.java", 1),            // a typed date, checked first
            Map.entry("kernel/common/BusinessZone.java", 2),                    // the rule itself
            Map.entry("kernel/files/FileStorageConfig.java", 1),                // signature of the file store
            Map.entry("kernel/crud/SqlRows.java", 1),                    // a timestamp, not a day
            Map.entry("kernel/seed/SeedRunner.java", 2),                        // demo data
            Map.entry("lossprevention/application/LpOperationsService.java", 2), // timestamps, not days
            Map.entry("pos/application/PosInvoiceService.java", 1),             // trading date, already cut
            Map.entry("repair/application/RepairContractService.java", 1),      // adds whole days
            Map.entry("repair/application/RepairDb.java", 1));                  // a timestamp, not a day

    /** Columns that hold a date and not a moment, and names of dates in a query. */
    private static final Set<String> DATES = Set.of("null", "startDate", "endDate", "periodTo", "requestedDate", "due",
            "local_ts", "d", "Demand");

    private static final Set<String> ZONE_READERS = Set.of("accounting/application/OrgDates.java",
            "core/application/FiscalPeriodService.java", "hr/application/HrDb.java", "kernel/common/BusinessZone.java",
            "kernel/tenancy/TenantBindingDataSource.java");

    private interface Check {
        void file(String path, String source, List<String> found);
    }

    private static List<String> scan(Path root, String suffix, Check check) throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> p.toString().endsWith(suffix)).sorted().forEach(p -> {
                try {
                    check.file(root.relativize(p).toString().replace('\\', '/'), withoutComments(Files.readString(p,
                            StandardCharsets.UTF_8)), found);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
        return found;
    }

    /** Comments blanked out (line numbers stay). */
    private static String withoutComments(String source) {
        Matcher m = Pattern.compile("(?s)/\\*\\*.*?\\*/|(?m)^\\s*(//|--|\\*).*$").matcher(source);
        return m.replaceAll(c -> Matcher.quoteReplacement(c.group().replaceAll("[^\\n]", " ")));
    }

    private static String at(String path, String source, Matcher m) {
        return path + ":" + (source.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1) + "  "
                + m.group().replaceAll("\\s+", " ");
    }

    private static Check pattern(Pattern p) {
        return (path, source, found) -> {
            Matcher m = p.matcher(source);
            while (m.find()) {
                found.add(at(path, source, m));
            }
        };
    }

    @Test
    @DisplayName("[ADR-S105] Java takes the day of a moment from the company's zone, not from UTC")
    void javaUsesTheCompanyDay() throws IOException {
        Map<String, List<String>> perFile = new TreeMap<>();
        for (Pattern p : List.of(UTC_NOW, UTC_CUT)) {
            for (String hit : scan(MAIN, ".java", pattern(p))) {
                perFile.computeIfAbsent(hit.substring(0, hit.indexOf(':')), k -> new ArrayList<>()).add(hit);
            }
        }
        perFile.entrySet().removeIf(e -> e.getValue().size() <= CUTS_ALLOWED.getOrDefault(e.getKey(), 0));
        assertThat(perFile.values()).as("use BusinessZone.today(), day(at), start(day), end(day); if the value really is a"
                + " wall time stored in UTC, add the file to CUTS_ALLOWED with the reason").isEmpty();
    }

    @Test
    @DisplayName("[ADR-S105] SQL in Java takes days from company_day and company_today, not from ::date and CURRENT_DATE")
    void sqlUsesTheCompanyDay() throws IOException {
        List<String> found = scan(MAIN, ".java", pattern(SQL_TODAY));
        found.addAll(scan(MAIN, ".java", (path, source, hits) -> {
            Matcher m = SQL_CAST.matcher(source);
            while (m.find()) {
                String column = m.group(1).replaceAll("^\\w+\\.|\\\\?\"", "");
                if (!DATES.contains(column)) {
                    hits.add(at(path, source, m));
                }
            }
        }));
        assertThat(found).as("use company_day(column), company_today() or company_between(column, from, until) (V864)")
                .isEmpty();
    }

    @Test
    @DisplayName("[ADR-S105] new migrations use the company day too")
    void migrationsUseTheCompanyDay() throws IOException {
        List<String> found = scan(MIGRATIONS, ".sql", (path, source, hits) -> {
            Matcher version = Pattern.compile("^V(\\d+)(?:_\\d+)*__").matcher(path); // V879_0_1 comes after V879
            if (!version.find() || Integer.parseInt(version.group(1)) < 864) {
                return;
            }
            pattern(SQL_TODAY).file(path, source, hits);
        });
        // the definition of company_today itself, and the view of every company's today
        found.removeIf(hit -> hit.startsWith("V864__"));
        assertThat(found).as("use company_day(column, zone) with bi.company_zones in views, company_today() elsewhere")
                .isEmpty();
    }

    @Test
    @DisplayName("[ADR-S105] the company's zone is read in one place")
    void oneReaderOfTheZone() throws IOException {
        assertThat(scan(MAIN, ".java", pattern(ZONE_LOOKUP)).stream().map(h -> h.substring(0, h.indexOf(':'))).distinct()
                .toList()).as("use BusinessZone.get()").isSubsetOf(ZONE_READERS);
    }
}
