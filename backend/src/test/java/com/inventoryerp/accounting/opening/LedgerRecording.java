package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Everything one company has in its ledger, as text that is the same on every run: each journal entry with its number,
 * journal, local date and time, texts, keys and lines, then the documents, stock rows, asset rows, deposits, events and
 * audit rows, and what the case added to the chart of accounts, the journals and the account settings.
 *
 * <p>Generated ids become names ({@code <customer A>}) or numbers in order of appearance, years are written relative to
 * the current one ({@code {Y-1}}), and moments of the run itself are {@code <now>}. A recording is compared with the
 * file of the same name under {@code src/test/resources/opening-regression}. With the environment variable
 * {@value #RECORD} set to a directory, the file is written there instead.
 */
final class LedgerRecording {

    static final String RECORD = "OPENING_REGRESSION_RECORD";

    private static final Pattern UUID = Pattern.compile(
            "\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    private static final Pattern HASH = Pattern.compile("\\b[0-9a-f]{64}\\b");
    private static final Pattern INSTANT = Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final JsonMapper JSON = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

    private final JdbcClient jdbc;
    private final String org;
    private final String companyCode;
    private final ZoneId zone;
    private final Instant started;
    private final Map<String, String> names = new LinkedHashMap<>();
    private final StringBuilder answers = new StringBuilder();
    private Set<String> setUpBefore = Set.of();

    LedgerRecording(JdbcClient jdbc, String org, String companyCode, ZoneId zone, Instant started) {
        this.jdbc = jdbc;
        this.org = org;
        this.companyCode = companyCode;
        this.zone = zone;
        this.started = started;
    }

    /** Give an id a name in the recording; returns the id. */
    String name(String id, String label) {
        names.put(id, "<" + label + ">");
        return id;
    }

    /** Record the answer of a request. */
    void answer(String title, int status, JsonNode body) {
        answers.append("\n## ").append(title).append("\nstatus ").append(status).append('\n');
        if (body != null) {
            answers.append(JSON.writeValueAsString(body)).append('\n');
        }
    }

    /** Remember accounts, journals and account settings as they are now; {@link #text()} shows what was added later. */
    void rememberSetUp() {
        setUpBefore = setUp();
    }

    /** Accounts, journals and account settings of the company, one line each. */
    private Set<String> setUp() {
        Set<String> out = new LinkedHashSet<>();
        out.addAll(rows("SELECT 'account ' || a.code || ' ' || a.name || ' [' || coalesce(c.key, '-') || '], manual posting '"
                + " || coalesce(a.\"allowManualPosting\"::text, 'by category') FROM \"Account\" a LEFT JOIN"
                + " \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ? AND a.\"deletedAt\" IS"
                + " NULL ORDER BY a.code"));
        out.addAll(rows("SELECT 'journal ' || code || ' ' || name || ' [' || \"journalType\"::text || ']' FROM \"Journal\""
                + " WHERE \"organizationId\" = ? ORDER BY code"));
        out.addAll(rows("SELECT 'setting ' || m.key || ' = ' || a.code FROM \"AccountMapping\" m JOIN \"Account\" a ON"
                + " a.id = m.\"accountId\" WHERE m.\"organizationId\" = ? AND m.\"deletedAt\" IS NULL ORDER BY m.key"));
        return out;
    }

    private List<String> rows(String sql) {
        return jdbc.sql(sql).param(org).query(String.class).list();
    }

    // ------------------------------------------------------------------ the recording

    /** The whole recording, normalised. */
    String text() {
        StringBuilder out = new StringBuilder("# Journal entries\n");
        List<Map<String, Object>> entries = jdbc.sql("SELECT e.*, j.code AS \"journalCode\" FROM \"JournalEntry\" e JOIN"
                + " \"Journal\" j ON j.id = e.\"journalId\" WHERE e.\"organizationId\" = ? ORDER BY j.code,"
                + " e.\"entryNumber\"").param(org).query().listOfRows();
        for (Map<String, Object> e : entries) {
            out.append('\n').append(e.get("entryNumber")).append("  journal ").append(e.get("journalCode"))
                    .append("  ").append(moment(e.get("postingDate"))).append("  ").append(e.get("status"));
            // A new, filled column would show up here without a change to this class.
            for (Map.Entry<String, Object> c : e.entrySet()) {
                if (c.getValue() != null && !ENTRY_HIDDEN.contains(c.getKey())) {
                    out.append("\n    ").append(c.getKey()).append(": ").append(value(c.getValue()));
                }
            }
            out.append('\n');
            // The month-end close reads the accounts it closes in no fixed order (GROUP BY without ORDER BY), so the
            // numbers of its lines say nothing: they are listed by account.
            boolean anyOrder = "period_close".equals(e.get("sourceType"));
            for (Map<String, Object> l : jdbc.sql("SELECT l.*, a.code AS \"accountCode\", a.name AS \"accountName\" FROM"
                    + " \"JournalLine\" l JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"journalEntryId\" = ? ORDER"
                    + " BY " + (anyOrder ? "a.code" : "l.\"lineNumber\"") + ", l.id").param(e.get("id")).query()
                    .listOfRows()) {
                out.append("  ").append(l.get("accountCode")).append(' ').append(l.get("accountName")).append("  Dr ")
                        .append(plain(l.get("debit"))).append("  Cr ").append(plain(l.get("credit")));
                for (Map.Entry<String, Object> c : l.entrySet()) {
                    if (c.getValue() != null && !LINE_HIDDEN.contains(c.getKey())
                            && !(anyOrder && "lineNumber".equals(c.getKey()))) {
                        out.append("  ").append(c.getKey()).append('=').append(value(c.getValue()));
                    }
                }
                out.append('\n');
            }
        }
        table(out, "Documents", "SELECT \"documentNumber\" AS number, \"documentType\"::text AS type, status::text AS status,"
                + " \"partnerId\", \"issueDate\", \"dueDate\", \"currencyId\", \"exchangeRate\", \"totalAmount\","
                + " \"amountResidual\", \"sourceType\", \"sourceKind\", reference, notes FROM \"Document\" WHERE"
                + " \"organizationId\" = ? ORDER BY \"documentType\", \"documentNumber\"");
        table(out, "Payments", "SELECT \"paymentNumber\" AS number, direction::text AS direction, status::text AS status,"
                + " \"partnerId\", \"paymentDate\", amount, \"unallocatedAmount\" FROM \"Payment\" WHERE"
                + " \"organizationId\" = ? ORDER BY \"paymentNumber\"");
        table(out, "Customer deposits", "SELECT number, source, status, \"partnerId\", \"receivedDate\", amount,"
                + " \"appliedAmount\", \"refundedAmount\" FROM \"CustomerDeposit\" WHERE \"organizationId\" = ? ORDER BY"
                + " number");
        table(out, "Stock ledger", "SELECT p.code AS product, i.code AS location, l.type::text AS type, l.\"createdAt\" AS"
                + " at, l.\"quantityChange\", l.\"unitCost\", l.\"totalValue\", l.\"referenceType\" FROM \"InventoryLedger\" l"
                + " JOIN \"Product\" p ON p.id = l.\"productId\" JOIN \"InventoryLocation\" i ON i.id = l.\"locationId\""
                + " WHERE l.\"organizationId\" = ? ORDER BY p.code, i.code, l.seq");
        table(out, "Asset ledger", "SELECT a.name AS asset, b.kind, b.\"entryDate\", b.period, b.gross, b.depreciation,"
                + " b.surplus, b.\"sourceType\" FROM \"AssetBookEntry\" b JOIN \"Asset\" a ON a.id = b.\"assetId\" WHERE"
                + " b.\"organizationId\" = ? ORDER BY b.seq");
        table(out, "Events", "SELECT \"eventName\" AS event, count(*) AS times FROM \"EventOutbox\" WHERE"
                + " \"organizationId\" = ? GROUP BY 1 ORDER BY 1");
        table(out, "Audit", "SELECT entity, action::text AS action, count(*) AS times FROM \"AuditLog\" WHERE"
                + " \"organizationId\" = ? GROUP BY 1, 2 ORDER BY 1, 2");
        out.append("\n# Added to the set-up\n");
        List<String> added = new ArrayList<>(setUp());
        added.removeAll(setUpBefore);
        added.forEach(s -> out.append(s).append('\n'));
        out.append("\n# Removed from the set-up\n");
        List<String> removed = new ArrayList<>(setUpBefore);
        removed.removeAll(setUp());
        removed.forEach(s -> out.append(s).append('\n'));
        out.append("\n# Answers\n").append(answers);
        return normalise(out.toString());
    }

    /** Columns that differ on every run or are already shown. */
    private static final Set<String> ENTRY_HIDDEN = Set.of("id", "organizationId", "journalId", "journalCode",
            "entryNumber", "postingDate", "status", "postedAt", "createdAt", "updatedAt", "postedTxn");
    private static final Set<String> LINE_HIDDEN = Set.of("id", "organizationId", "journalEntryId", "accountId",
            "accountCode", "accountName", "debit", "credit", "createdAt");

    private void table(StringBuilder out, String title, String sql) {
        out.append("\n# ").append(title).append('\n');
        for (Map<String, Object> r : jdbc.sql(sql).param(org).query().listOfRows()) {
            List<String> cells = new ArrayList<>();
            r.forEach((k, v) -> {
                if (v != null) {
                    cells.add(k + "=" + value(v));
                }
            });
            out.append(String.join("  ", cells)).append('\n');
        }
    }

    private String value(Object v) {
        return switch (v) {
            case Timestamp t -> moment(t);
            case BigDecimal n -> plain(n);
            default -> String.valueOf(v);
        };
    }

    private static String plain(Object n) {
        BigDecimal v = (BigDecimal) n;
        return v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
    }

    /** A stored UTC timestamp as the company's local time, or {@code <now>} when it was taken during the run. */
    private String moment(Object stored) {
        Instant at = ((Timestamp) stored).toLocalDateTime().toInstant(ZoneOffset.UTC);
        return takenDuringRun(at) ? "<now>" : LOCAL.format(at.atZone(zone));
    }

    /** Whether the clock gave this time. A stated date is stored as midnight or noon, whatever the hour of the run. */
    private boolean takenDuringRun(Instant at) {
        LocalTime local = at.atZone(zone).toLocalTime();
        boolean stated = local.equals(LocalTime.NOON) || local.equals(LocalTime.MIDNIGHT)
                || at.atZone(ZoneOffset.UTC).toLocalTime().equals(LocalTime.MIDNIGHT);
        return !stated && !at.isBefore(started);
    }

    // ------------------------------------------------------------------ normalising

    private String normalise(String raw) {
        String text = raw.replace(companyCode, "<company>");
        Map<String, String> ids = new HashMap<>(names);
        text = replace(UUID, text, m -> ids.computeIfAbsent(m.group(), k -> "<id " + (ids.size() - names.size() + 1)
                + ">"));
        Map<String, String> hashes = new HashMap<>();
        text = replace(HASH, text, m -> hashes.computeIfAbsent(m.group(), k -> "<hash " + (hashes.size() + 1) + ">"));
        text = replace(INSTANT, text, m -> takenDuringRun(Instant.parse(m.group())) ? "<now>" : m.group());
        // The day can change while a case runs, and the UTC day is not always the company's.
        for (LocalDate d = LocalDate.ofInstant(started, ZoneOffset.UTC); !d.isAfter(LocalDate.now(zone)); d = d
                .plusDays(1)) {
            text = text.replace(d.toString(), "<today>");
        }
        int year = LocalDate.now(zone).getYear();
        for (int back = 0; back <= 4; back++) {
            text = text.replaceAll("(?<![\\d.,])" + (year - back) + "(?![\\d,]|\\.\\d)", back == 0 ? "{Y}"
                    : "{Y-" + back + "}");
        }
        return text;
    }

    private static String replace(Pattern p, String text, java.util.function.Function<Matcher, String> by) {
        return p.matcher(text).replaceAll(r -> Matcher.quoteReplacement(by.apply(matcher(p, r.group()))));
    }

    private static Matcher matcher(Pattern p, String s) {
        Matcher m = p.matcher(s);
        if (!m.find()) {
            throw new IllegalStateException(s);
        }
        return m;
    }

    // ------------------------------------------------------------------ comparing

    /** Compare with the recorded file, or write it in record mode. */
    static void verify(String name, String actual) {
        String file = name + ".txt";
        String dir = System.getenv(RECORD);
        try {
            if (dir != null && !dir.isBlank()) {
                Files.createDirectories(Path.of(dir));
                Files.writeString(Path.of(dir, file), actual);
                return;
            }
            try (InputStream in = LedgerRecording.class.getResourceAsStream("/opening-regression/" + file)) {
                assertThat(in).as("no recording " + file + "; record it with " + RECORD).isNotNull();
                assertThat(actual).as(name).isEqualTo(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
