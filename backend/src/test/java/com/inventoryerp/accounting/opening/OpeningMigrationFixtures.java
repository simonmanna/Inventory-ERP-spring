package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import com.inventoryerp.accounting.application.OpeningMigrationSwitches;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import tools.jackson.databind.JsonNode;

/** ADR-S108: new companies that move their old books. The installation's switch is on while these tests run. */
abstract class OpeningMigrationFixtures extends AccountingFixtures {

    static final String KAMPALA = "Africa/Kampala";

    static final String ENTRIES = "/opening-balances/entries";

    @Autowired
    OpeningMigrationSwitches switches;

    @Autowired
    Flyway flyway;

    @BeforeAll
    void switchOn() {
        switches.set(true, false, false);
    }

    @AfterAll
    void switchOff() {
        switches.set(false, false, false);
    }

    // ------------------------------------------------------------------ companies and people

    /** A new company in shillings that keeps the days of {@code zone}; its owner holds every permission. */
    Books company(String zone) {
        String code = "mig-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "owner@" + code + ".test";
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Migration " + code, "adminEmail", email, "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", zone, "currencyCode", "UGX"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        Books b = new Books(boot.body().get("organization").get("id").asString(), code, login(code, email,
                "Owner@12345"), boot.body().get("adminUser").get("id").asString());
        // these tests book just before the cut-off date, in January that is last year
        booksFrom(b, cutOffDay().minusDays(1));
        return b;
    }

    /** A company in Kampala whose cut-off date is the first day of this month. */
    Books migrating() {
        Books b = company(KAMPALA);
        cutOff(b, cutOffDay());
        return b;
    }

    static LocalDate cutOffDay() {
        return LocalDate.now(ZoneId.of(KAMPALA)).withDayOfMonth(1);
    }

    static Instant start(LocalDate day, String zone) {
        return day.atStartOfDay(ZoneId.of(zone)).toInstant();
    }

    JsonNode cutOff(Books b, LocalDate day) {
        return good(moneyAs(b, "PUT", "/opening-balances/migration", Map.of("cutOffDate", day.toString())));
    }

    /** Lock the books through {@code day}, or open them with null, as the page with the fiscal periods does. */
    Res tryLockBooks(Books b, LocalDate day) {
        JsonNode now = okAs(b, 200, "GET", "/fiscal-periods/controls", null);
        Map<String, Object> controls = new LinkedHashMap<>();
        controls.put("booksLockDate", day == null ? null : day.toString());
        controls.put("requireFiscalPeriod", now.get("requireFiscalPeriod").asBoolean());
        controls.put("autoCreatePeriods", now.get("autoCreatePeriods").asBoolean());
        controls.put("futurePostingLimitDays", now.get("futurePostingLimitDays").asInt());
        return as(b, "PUT", "/fiscal-periods/controls", controls);
    }

    String booksLockedThrough(Books b) {
        return okAs(b, 200, "GET", "/opening-balances/migration", null).get("booksLockedThrough").asString();
    }

    /** Somebody else in the company, with exactly these permissions. */
    Books person(Books b, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES"
                + " (?, ?, ?, false, ?, now())").params(role, b.org(), "Role " + role, permissions).update();
        return member(b, role);
    }

    /** Somebody else in the company, with a role it was set up with. */
    Books withRole(Books b, String name) {
        return member(b, jdbc.sql("SELECT id FROM \"Role\" WHERE \"organizationId\" = ? AND name = ? AND \"deletedAt\""
                + " IS NULL").params(b.org(), name).query(String.class).single());
    }

    private Books member(Books b, String role) {
        String email = "p-" + UUID.randomUUID().toString().substring(0, 8) + "@" + b.code() + ".test";
        String id = createUser(b.org(), email, "Person@12345", role);
        return new Books(b.org(), b.code(), login(b.code(), email, "Person@12345"), id);
    }

    String customer(Books b, String name) {
        return okAs(b, 201, "POST", "/partners", Map.of("code", "C-" + UUID.randomUUID().toString().substring(0, 6),
                "name", name, "isCustomer", true)).get("id").asString();
    }

    String supplier(Books b, String name) {
        return okAs(b, 201, "POST", "/partners", Map.of("code", "S-" + UUID.randomUUID().toString().substring(0, 6),
                "name", name, "isSupplier", true)).get("id").asString();
    }

    /** A sales invoice of today, posted; returns its id. */
    String invoice(Books b, String customer, Object amount) {
        String id = good(moneyAs(b, "POST", "/invoices", Map.of("partnerId", customer, "issueDate", today(b), "lines",
                List.of(Map.of("description", "New sale", "quantity", 1, "unitPrice", amount))))).get("id").asString();
        good(moneyAs(b, "POST", "/invoices/" + id + "/post", Map.of()));
        return id;
    }

    /** A tax of 18 %. */
    String vat(Books b) {
        String tax = UUID.randomUUID().toString();
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("INSERT INTO \"Tax\" (id, \"organizationId\", name, code, type, rate, \"updatedAt\") VALUES (?, ?,"
                    + " 'VAT 18%', 'VAT18', 'vat', 18, now())").params(tax, b.org()).update();
        });
        return tax;
    }

    /** Today in the company. */
    String today(Books b) {
        return LocalDate.now(ZoneId.of(jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(b.org())
                .query(String.class).single())).toString();
    }

    // ------------------------------------------------------------------ entries

    static Map<String, Object> debt(String customer, Object amount) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("area", "customer_debt");
        l.put("partnerId", customer);
        l.put("amount", amount);
        return l;
    }

    static Map<String, Object> debt(String customer, Object amount, String reference) {
        return with(debt(customer, amount), "reference", reference);
    }

    static Map<String, Object> advance(String customer, Object amount, String vat) {
        Map<String, Object> l = debt(customer, amount);
        l.put("area", "customer_advance");
        l.put("vat", new LinkedHashMap<>(Map.of("status", vat)));
        return l;
    }

    static Map<String, Object> with(Map<String, Object> line, String field, Object value) {
        Map<String, Object> l = new LinkedHashMap<>(line);
        l.put(field, value);
        return l;
    }

    @SafeVarargs
    static Map<String, Object> lines(Map<String, Object>... lines) {
        return new LinkedHashMap<>(Map.of("lines", List.of(lines)));
    }

    @SafeVarargs
    final Res tryEnter(Books b, Map<String, Object>... lines) {
        return moneyAs(b, "POST", ENTRIES, lines(lines));
    }

    /** Save an entry; it waits for approval. */
    @SafeVarargs
    final JsonNode enter(Books b, Map<String, Object>... lines) {
        Res r = tryEnter(b, lines);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        assertThat(r.body().get("status").asString()).isEqualTo("waiting_approval");
        return r.body();
    }

    Res tryApprove(Books b, JsonNode entry) {
        return moneyAs(b, "POST", ENTRIES + "/" + id(entry) + "/approve", Map.of("version", entry.get("version")
                .asInt()));
    }

    JsonNode approve(Books b, JsonNode entry) {
        return good(tryApprove(b, entry));
    }

    /** Enter and approve as the same person. */
    @SafeVarargs
    final JsonNode postOld(Books b, Map<String, Object>... lines) {
        JsonNode posted = approve(b, enter(b, lines));
        assertThat(posted.get("status").asString()).as(posted.toString()).isEqualTo("posted");
        return posted;
    }

    JsonNode entry(Books b, String id) {
        return okAs(b, 200, "GET", ENTRIES + "/" + id, null);
    }

    Res tryReverse(Books b, JsonNode entry, String... lineIds) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("reason", "Wrong list"));
        if (lineIds.length > 0) {
            body.put("lineIds", List.of(lineIds));
        }
        return moneyAs(b, "POST", ENTRIES + "/" + id(entry) + "/reverse", body);
    }

    static String id(JsonNode entry) {
        return entry.get("id").asString();
    }

    static JsonNode line(JsonNode entry, int number) {
        return entry.get("lines").get(number - 1);
    }

    static String journalId(JsonNode line) {
        return line.get("journalEntry").get("id").asString();
    }

    static JsonNode good(Res r) {
        assertThat(r.status()).as(r.raw().uri() + " → " + r.raw().body()).isBetween(200, 201);
        return r.body();
    }

    /** The message of a refusal. */
    static String refused(int status, Res r) {
        assertThat(r.status()).as(r.raw().uri() + " → " + r.raw().body()).isEqualTo(status);
        return r.body().get("message").isArray() ? r.body().get("message").toString()
                : r.body().get("message").asString();
    }

    // ------------------------------------------------------------------ ordinary entries

    /** An ordinary entry at this moment, stored like a journal written by hand: it names no source. */
    String ordinary(Books b, Instant at) {
        return post(b, at, null, "5200", "1100");
    }

    String post(Books b, Instant at, String sourceType, String debit, String credit) {
        String source = sourceType == null ? null : UUID.randomUUID().toString();
        String key = sourceType == null ? null : sourceType + ":" + source;
        return (String) inTenant(b.org(), b.ownerId(), () -> posting.post(PostingRequest.of("GEN", at, "Ordinary entry",
                sourceType, source, key, List.of(Line.debit(account(b.org(), debit), "10", "Ordinary"),
                        Line.credit(account(b.org(), credit), "10", "Ordinary"))))).get("id");
    }

    /** Reverse a trial entry on its own day: the two leave nothing behind. */
    void takeOut(Books b, String entryId, Instant at) {
        inTenant(b.org(), b.ownerId(), () -> {
            posting.reverse(entryId, at, "Only a trial");
        });
    }

    /** As {@link #ordinary}, for a caller that expects a refusal: "done", or why not. */
    String tryOrdinary(Books b, Instant at) {
        try {
            ordinary(b, at);
            return "done";
        } catch (RuntimeException e) {
            return NestedExceptionUtils.getMostSpecificCause(e).getMessage();
        }
    }

    // ------------------------------------------------------------------ two people at once

    /** What two crossing calls answered, and whether the second was held up until the first went on. */
    record Crossed<T>(T first, T second, boolean heldUp) {}

    /**
     * Two calls that cross in a fixed way: {@code first} gets as far as a row another session holds, {@code second}
     * comes in and gets as far as it can, then the row is released.
     *
     * @param heldRow table and condition, as in {@code "Partner" WHERE id = '...'}
     */
    <T> Crossed<T> crossing(String heldRow, Supplier<T> first, Supplier<T> second) {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                Connection holder = flyway.getConfiguration().getDataSource().getConnection();
                Connection watcher = flyway.getConfiguration().getDataSource().getConnection();
                Statement hold = holder.createStatement(); Statement watch = watcher.createStatement()) {
            holder.setAutoCommit(false);
            hold.execute("SELECT 1 FROM " + heldRow + " FOR UPDATE");
            CompletableFuture<T> one = CompletableFuture.supplyAsync(first, pool);
            assertThat(waitsForALock(watch, 1, one)).as("the first call waits for " + heldRow).isTrue();
            CompletableFuture<T> two = CompletableFuture.supplyAsync(second, pool);
            waitsForALock(watch, 2, two);
            boolean heldUp = !two.isDone();
            holder.rollback();
            return new Crossed<>(one.join(), two.join(), heldUp);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether {@code sessions} of this database wait for a lock before {@code call} is through. */
    private static boolean waitsForALock(Statement watch, int sessions, CompletableFuture<?> call)
            throws SQLException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!call.isDone() && System.nanoTime() < end) {
            try (ResultSet rs = watch.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname ="
                    + " current_database() AND wait_event_type = 'Lock'")) {
                rs.next();
                if (rs.getInt(1) >= sessions) {
                    return true;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return false;
    }

    // ------------------------------------------------------------------ the ledger

    /** The lines of a journal entry in the company's currency, as in {@code Dr 1300 2500000}. */
    List<String> journal(String entryId) {
        return jdbc.sql("SELECT a.code, l.\"baseDebit\" AS d, l.\"baseCredit\" AS c FROM \"JournalLine\" l JOIN"
                + " \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"journalEntryId\" = ? ORDER BY l.\"lineNumber\"")
                .param(entryId).query((rs, n) -> rs.getBigDecimal("d").signum() > 0
                        ? "Dr " + rs.getString("code") + " " + plain(rs.getBigDecimal("d"))
                        : "Cr " + rs.getString("code") + " " + plain(rs.getBigDecimal("c"))).list();
    }

    Map<String, Object> header(String entryId) {
        return jdbc.sql("SELECT e.*, j.code AS journal, j.\"journalType\"::text AS \"journalType\" FROM"
                + " \"JournalEntry\" e JOIN \"Journal\" j ON j.id = e.\"journalId\" WHERE e.id = ?").param(entryId)
                .query().singleRow();
    }

    /** The instant in a timestamp column, stored without a zone and meant as UTC. */
    static Instant at(Object timestamp) {
        return ((java.sql.Timestamp) timestamp).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC);
    }

    static String plain(BigDecimal v) {
        return v.signum() == 0 ? "0" : v.stripTrailingZeros().toPlainString();
    }

    /** Debits less credits of an account, in the company's currency. */
    String balance(Books b, String code) {
        return plain(jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" JOIN \"Account\" a ON a.id = l.\"accountId\""
                + " WHERE l.\"organizationId\" = ? AND a.code = ? AND e.status::text IN ('posted', 'reversed')")
                .params(b.org(), code).query(BigDecimal.class).single());
    }

    long journalEntries(Books b) {
        return jdbc.sql("SELECT count(*) FROM \"JournalEntry\" WHERE \"organizationId\" = ?").param(b.org())
                .query(Long.class).single();
    }

    /** The code of the account customer advances are kept on. */
    String depositCode(Books b) {
        return mappedCode(b.org(), "customer_deposit");
    }

    /** How many rows the company has in every table that knows companies. */
    Map<String, Long> rows(Books b) {
        List<String> tables = jdbc.sql("SELECT c.table_name FROM information_schema.columns c JOIN"
                + " information_schema.tables t USING (table_schema, table_name) WHERE c.table_schema = 'public' AND"
                + " c.column_name = 'organizationId' AND t.table_type = 'BASE TABLE' ORDER BY 1").query(String.class)
                .list();
        List<String> counts = new ArrayList<>();
        tables.forEach(t -> counts.add("SELECT '" + t + "' AS t, count(*) AS n FROM \"" + t + "\" WHERE"
                + " \"organizationId\" = :org"));
        Map<String, Long> out = new LinkedHashMap<>();
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql(String.join(" UNION ALL ", counts)).param("org", b.org()).query((rs, n) -> out.put(rs.getString(1),
                    rs.getLong(2))).list();
        });
        assertThat(out).containsKeys("JournalEntry", "Document", "OpeningBalanceLine", "Account");
        return out;
    }

    /**
     * Every check of the nightly ledger report passes: entries balance, receivables and advances agree with the
     * customers' open items, and the opening balances keep their rules (I30).
     */
    void ledgerIsSound(Books b) {
        List<String> failing = new ArrayList<>();
        integrity(b).forEach(c -> {
            if (!c.get("ok").asBoolean()) {
                failing.add(c.toString());
            }
        });
        assertThat(failing).isEmpty();
        assertThat(check(b, LedgerIntegrityService.OPENING_BALANCES).path("skipped").asBoolean(false)).isFalse();
        assertThat(check(b, LedgerIntegrityService.AR_AP_TIEOUT).path("skipped").asBoolean(false)).isFalse();
    }

    JsonNode integrity(Books b) {
        return okAs(b, 200, "GET", "/reports/accounting/integrity/live", null).get("checks");
    }

    JsonNode check(Books b, String key) {
        for (JsonNode c : integrity(b)) {
            if (key.equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no check " + key);
    }
}
