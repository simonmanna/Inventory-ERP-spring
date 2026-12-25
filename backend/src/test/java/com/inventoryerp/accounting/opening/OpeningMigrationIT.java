package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.accounting.application.LedgerIntegrityService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: the cut-off date and the two dates of an opening entry: where the boundary lies, what is locked, which day
 * an old balance is posted on, and that nothing but opening entries reaches Opening Balance Equity.
 */
class OpeningMigrationIT extends OpeningMigrationFixtures {

    static final String MIGRATION = "/opening-balances/migration";

    // ------------------------------------------------------------------ the switch

    @Test
    @DisplayName("while the installation has it switched off no cut-off date can be set and nothing is entered")
    void switchedOff() {
        Books b = company(KAMPALA);
        String c = customer(b, "Off Ltd");
        switches.set(false, false, false);
        try {
            JsonNode view = okAs(b, 200, "GET", MIGRATION, null);
            assertThat(view.get("enabled").asBoolean()).isFalse();
            assertThat(view.get("cutOffDate").isNull()).isTrue();
            assertThat(refused(409, tryCutOff(b, cutOffDay()))).contains("not switched on for this installation");
            assertThat(refused(409, tryEnter(b, debt(c, 5)))).contains("not switched on for this installation");
            assertThat(as(b, "POST", "/opening-balances/preview", lines(debt(c, 5))).status()).isEqualTo(409);
            // The page of today works as it did.
            good(moneyAs(b, "POST", "/opening-balances", Map.of("date", cutOffDay().toString(), "customers",
                    List.of(Map.of("partnerId", c, "amount", 5)))));
        } finally {
            switches.set(true, false, false);
        }
        assertThat(refused(409, tryEnter(b, debt(c, 5)))).as("switched on, but no date is set yet")
                .contains("Set the cut-off date first");
    }

    @Test
    @DisplayName("switched off again, a migration that has begun can still be read and reversed; nothing new is"
            + " entered")
    void switchedOffLater() {
        Books b = migrating();
        String c = customer(b, "Begun Ltd");
        JsonNode posted = postOld(b, debt(c, 5));
        JsonNode waiting = enter(b, with(debt(c, 7, "OLD-1"), "addToExisting", true));
        switches.set(false, false, false);
        try {
            assertThat(tryApprove(b, waiting).status()).isEqualTo(409);
            assertThat(tryEnter(b, debt(c, 5, "OLD-2")).status()).isEqualTo(409);
            assertThat(entry(b, id(posted)).get("status").asString()).isEqualTo("posted");
            assertThat(good(tryReverse(b, posted)).get("status").asString()).isEqualTo("reversed");
            assertThat(balance(b, "1300")).isEqualTo("0");
        } finally {
            switches.set(true, false, false);
        }
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a company that sends its invoices to EFRIS cannot start before that test has passed")
    void efris() {
        Books b = company(KAMPALA);
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("INSERT INTO \"SalesSettings\" (\"organizationId\", \"fiscalProvider\") VALUES (?, 'efris') ON"
                    + " CONFLICT (\"organizationId\") DO UPDATE SET \"fiscalProvider\" = 'efris'").param(b.org())
                    .update();
        });
        assertThat(refused(409, tryCutOff(b, cutOffDay()))).contains("sends its invoices to EFRIS");
        switches.set(true, false, true);
        try {
            assertThat(cutOff(b, cutOffDay()).get("cutOffDate").asString()).isEqualTo(cutOffDay().toString());
        } finally {
            switches.set(true, false, false);
        }
    }

    // ------------------------------------------------------------------ the boundary

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {KAMPALA, "Africa/Accra", "UTC", "America/New_York"})
    @DisplayName("the boundary is 00:00 on the cut-off date in the company's time zone: a millisecond earlier is"
            + " refused") void boundary(String zone) {
        Books b = company(zone);
        LocalDate day = LocalDate.now(ZoneId.of(zone)).withDayOfMonth(1);
        monthlyPeriods(b, day.minusMonths(1), day);
        Instant start = day.atStartOfDay(ZoneId.of(zone)).toInstant();
        String early = ordinary(b, start.minusMillis(1));
        String system = post(b, start.minusMillis(1), "acc0", "5200", "1100");
        ordinary(b, start);

        JsonNode asked = okAs(b, 200, "GET", MIGRATION + "?candidate=" + day, null);
        assertThat(Instant.parse(asked.get("boundary").asString())).isEqualTo(start);
        assertThat(asked.get("entriesBefore").asInt()).as("those of 23:59:59.999, not the one of 00:00").isEqualTo(2);
        assertThat(asked.get("firstEntriesBefore").valueStream().map(OpeningMigrationFixtures::id))
                .containsExactlyInAnyOrder(early, system);
        for (String[] held : List.of(new String[] {"opening_balance:create"}, new String[] {"opening_balance:close"},
                new String[] {"opening_balance:create", "journal_entry:read"})) {
            JsonNode theirs = okAs(person(b, held), 200, "GET", MIGRATION + "?candidate=" + day, null);
            assertThat(theirs.get("entriesBefore").asInt()).isEqualTo(2);
            assertThat(theirs.get("firstEntriesBefore")).as(String.join(" + ", held)).hasSize(
                    held.length == 1 && held[0].endsWith(":create") ? 0 : 2);
        }
        assertThat(refused(409, tryCutOff(b, day))).contains("2 entries are dated before " + day);
        takeOut(b, early, start.minusMillis(1));
        assertThat(refused(409, tryCutOff(b, day))).contains("1 entry is dated before " + day);
        takeOut(b, system, start.minusMillis(1));
        cutOff(b, day);

        JsonNode posted = postOld(b, debt(customer(b, "Boundary Ltd"), 9_000));
        Map<String, Object> entry = header(journalId(line(posted, 1)));
        assertThat(at(entry.get("postingDate"))).isEqualTo(start);
        assertThat(at(entry.get("balanceDate"))).isEqualTo(start);
        assertThatThrownBy(() -> ordinary(b, start.minusMillis(1))).as("the old books are closed")
                .hasMessageContaining("locked");
        ordinary(b, start);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a journal somebody wrote by hand before the cut-off date is found, as a draft and once it is posted")
    void journalByHand() {
        Books b = company(KAMPALA);
        LocalDate day = cutOffDay();
        monthlyPeriods(b, day.minusMonths(1), day);
        Map<String, Object> journal = new LinkedHashMap<>(manual(b, "5200"));
        journal.put("date", day.minusDays(1).toString());
        String draft = id(good(as(b, "POST", "/journal-entries", journal)));
        assertThat(refused(409, tryCutOff(b, day))).contains("1 entry is dated before " + day).contains("DRAFT-")
                .contains("delete");
        okAs(b, 204, "DELETE", "/journal-entries/" + draft, null);
        assertThat(okAs(b, 200, "GET", MIGRATION + "?candidate=" + day, null).get("entriesBefore").asInt()).isZero();

        String posted = id(good(as(b, "POST", "/journal-entries", journal)));
        good(as(withRole(b, "Administrator"), "POST", "/journal-entries/" + posted + "/post", null));
        assertThat(okAs(b, 200, "GET", MIGRATION + "?candidate=" + day, null).get("entriesBefore").asInt())
                .isEqualTo(1);
        assertThat(refused(409, tryCutOff(b, day))).contains("1 entry is dated before " + day);
        good(as(b, "POST", "/journal-entries/" + posted + "/reverse", Map.of("description", "Only a trial")));
        cutOff(b, day);
    }

    @Test
    @DisplayName("a trial entry counts by what is left of it before the cut-off date, also when a reversal is reversed")
    void reversedAndRestored() {
        Books b = company(KAMPALA);
        LocalDate day = cutOffDay();
        Instant evening = start(day, KAMPALA).minusSeconds(60);
        String trial = ordinary(b, evening);
        takeOut(b, trial, evening);
        String undone = reversalOf(trial);
        takeOut(b, undone, evening);
        assertThat(refused(409, tryCutOff(b, day))).as("restored: it stands again").contains("1 entry is dated before");
        takeOut(b, reversalOf(undone), evening);
        cutOff(b, day);
        String c = customer(b, "Restored Ltd");
        postOld(b, debt(c, 1_000, "OLD-1"));

        // Restored once more, today: an entry of today. Before the cut-off date nothing changes.
        String last = reversalOf(reversalOf(undone));
        good(as(b, "POST", "/journal-entries/" + last + "/reverse", Map.of("description", "Right after all")));
        assertThat(okAs(b, 200, "GET", MIGRATION, null).get("entriesBefore").asInt()).isZero();
        postOld(b, debt(c, 2_000, "OLD-2"));
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("an entry that got before the cut-off date by other means is reported; the books stay locked, and the"
            + " other balances can still be posted")
    void gotThereByOtherMeans() {
        Books b = migrating();
        String c = customer(b, "Other Means Ltd");
        postOld(b, debt(c, 1_000, "OLD-1"));
        String late = ordinary(b, Instant.now());
        tamper("JournalEntry", "postingDate", late, start(cutOffDay(), KAMPALA).minusSeconds(60));
        assertThat(refused(409, tryLockBooks(b, null))).contains("stay locked through");
        postOld(b, debt(c, 2_000, "OLD-2"));
        assertThat(problems(b)).containsExactly("other entry before the cut-off date");
    }

    @Test
    @DisplayName("an entry that came in after the date was set stops the first balance, also when the books were locked"
            + " by hand")
    void lockedByHandOverAnEntry() {
        Books b = company(KAMPALA);
        LocalDate day = cutOffDay();
        monthlyPeriods(b, day.minusMonths(1), day);
        cutOff(b, day);
        Instant evening = start(day, KAMPALA).minusSeconds(60);
        String late = ordinary(b, evening);
        JsonNode waiting = enter(b, debt(customer(b, "Unseen Ltd"), 1_000));
        good(tryLockBooks(b, day.minusDays(1)));
        assertThat(refused(409, tryApprove(b, waiting))).contains("1 entry is dated before " + day);
        assertThat(journalEntries(b)).isEqualTo(1);
        // No balance stands yet, so the books can be opened again and the entry taken out.
        good(tryLockBooks(b, null));
        takeOut(b, late, evening);
        good(tryLockBooks(b, day.minusDays(1)));
        approve(b, waiting);
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("while an opening balance stands, the time before the cut-off date stays locked")
    void oldTimeStaysLocked() {
        Books b = company(KAMPALA);
        LocalDate thisMonth = cutOffDay();
        LocalDate day = thisMonth.minusMonths(1);
        monthlyPeriods(b, day, thisMonth);
        cutOff(b, day);
        good(tryLockBooks(b, day.minusDays(10)));
        good(tryLockBooks(b, null));
        JsonNode posted = postOld(b, debt(customer(b, "Locked Time Ltd"), 1_000));
        String through = day.minusDays(1).toString();
        assertThat(booksLockedThrough(b)).isEqualTo(through);
        assertThat(refused(409, tryLockBooks(b, null))).contains("stay locked through " + through);
        assertThat(refused(409, tryLockBooks(b, day.minusDays(2)))).contains("stay locked through " + through);
        assertThat(booksLockedThrough(b)).isEqualTo(through);
        // Opened by other means, they can only be locked again as far as that day.
        tamper("Organization", "booksLockDate", b.org(), start(day.minusDays(20), "UTC"));
        assertThat(refused(409, tryLockBooks(b, day.minusDays(10)))).contains("stay locked through " + through);
        good(tryLockBooks(b, day.minusDays(1)));
        // Later than that, and back again, as in any company.
        good(tryLockBooks(b, thisMonth.minusDays(1)));
        good(tryLockBooks(b, day.minusDays(1)));
        good(tryReverse(b, posted));
        good(tryLockBooks(b, null));
        assertThat(okAs(b, 200, "GET", MIGRATION, null).get("booksLockedThrough").isNull()).isTrue();
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("the date can change while nothing is posted, not while an opening entry stands, and again after a"
            + " reversal")
    void changingTheDate() {
        Books b = migrating();
        LocalDate day = cutOffDay();
        String c = customer(b, "Moved Ltd");
        JsonNode waiting = enter(b, debt(c, 1_000, "OLD-1"));
        cutOff(b, day.minusDays(1));
        assertThat(refused(409, tryApprove(b, waiting))).contains("The cut-off date changed after "
                + waiting.get("number").asString() + " was saved");
        Map<String, Object> body = lines(debt(c, 1_000, "OLD-1"));
        body.put("version", 1);
        JsonNode posted = approve(b, good(moneyAs(b, "PUT", ENTRIES + "/" + id(waiting), body)));
        assertThat(at(header(journalId(line(posted, 1))).get("balanceDate"))).isEqualTo(start(day.minusDays(1),
                KAMPALA));

        String reason = refused(409, tryCutOff(b, day));
        assertThat(reason).contains("1 opening entry is posted for it. Reverse it");
        JsonNode same = cutOff(b, day.minusDays(1));
        assertThat(same.get("canChange").asBoolean()).as("the same date is no change").isFalse();
        assertThat(same.get("fixedBecause").asString()).as("the page says so before anybody tries").isEqualTo(reason);
        assertThat(same.get("fixedBy").asString()).isEqualTo("entries");
        good(tryReverse(b, posted));
        assertThat(okAs(b, 200, "GET", MIGRATION, null).get("fixedBecause").isNull()).isTrue();
        assertThat(cutOff(b, day).get("cutOffDate").asString()).isEqualTo(day.toString());
        postOld(b, debt(c, 1_000, "OLD-1"));
        ledgerIsSound(b);
        assertThat(jdbc.sql("SELECT count(*) FROM \"AuditLog\" WHERE \"organizationId\" = ? AND entity ="
                + " 'OpeningBalanceMigration'").param(b.org()).query(Long.class).single()).as("set, changed, changed"
                + " back").isEqualTo(3);
        assertThat(tryCutOff(b, LocalDate.now().plusYears(3)).status()).isIn(400, 409);
        assertThat(moneyAs(b, "PUT", MIGRATION, Map.of("cutOffDate", "31/12/2026")).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("the time zone cannot move the balance date to another day, or an entry across the boundary")
    void timeZone() {
        Books b = migrating();
        JsonNode posted = postOld(b, debt(customer(b, "Zone Ltd"), 1_000));
        String settings = "/organizations/me/settings";
        assertThat(refused(409, as(b, "PATCH", settings, Map.of("timezone", "UTC")))).contains("time zone cannot"
                + " change");
        // Eastwards it stays on its day, and nothing crosses the boundary; the next one is posted at the new midnight.
        okAs(b, 200, "PATCH", settings, Map.of("timezone", "Asia/Dubai"));
        ledgerIsSound(b);
        JsonNode next = postOld(b, debt(customer(b, "Dubai Ltd"), 2_000));
        assertThat(at(header(journalId(line(next, 1))).get("balanceDate"))).isEqualTo(start(cutOffDay(), "Asia/Dubai"));
        ledgerIsSound(b);
        assertThat(refused(409, as(b, "PATCH", settings, Map.of("timezone", KAMPALA)))).as("westwards again")
                .contains("time zone cannot change");
        good(tryReverse(b, next));
        good(tryReverse(b, posted));
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("a company whose time zone has a short name, which the database does not know, chooses the full name"
            + " before the cut-off date and keeps one from then on")
    void zoneByItsFullName() {
        String settings = "/organizations/me/settings";
        Books b = company("Egypt");
        LocalDate day = LocalDate.now(ZoneId.of("Africa/Cairo")).withDayOfMonth(1);
        assertThat(refused(409, tryCutOff(b, day))).contains("\"Egypt\"").contains("region and city");
        okAs(b, 200, "PATCH", settings, Map.of("timezone", "Africa/Cairo"));
        cutOff(b, day);
        for (int balances = 0; balances < 2; balances++) {
            assertThat(refused(409, as(b, "PATCH", settings, Map.of("timezone", "Egypt")))).as("balances: " + balances)
                    .contains("cannot change to Egypt").contains("region and city");
            postOld(b, debt(customer(b, "Cairo " + balances + " Ltd"), 1_000));
        }
        ledgerIsSound(b);
        Books other = company("Egypt");
        okAs(other, 200, "PATCH", settings, Map.of("timezone", "Turkey"));
    }

    // ------------------------------------------------------------------ the two dates

    @Test
    @DisplayName("found after the month is closed: posted today, with the balance date of the cut-off")
    void postedInALaterPeriod() {
        Books b = company(KAMPALA);
        LocalDate thisMonth = cutOffDay();
        LocalDate lastMonth = thisMonth.minusMonths(1);
        monthlyPeriods(b, lastMonth, thisMonth);
        cutOff(b, lastMonth);
        String c = customer(b, "Late Ltd");
        JsonNode first = postOld(b, debt(c, 10_000_000, "OLD-1"));
        assertThat(at(header(journalId(line(first, 1))).get("postingDate"))).isEqualTo(start(lastMonth, KAMPALA));
        closePeriod(b, lastMonth.toString());

        Instant before = Instant.now().minusSeconds(1);
        JsonNode p = good(as(b, "POST", "/opening-balances/preview", lines(debt(c, 3_000_000, "OLD-2"))));
        assertThat(p.get("postingDate").asString()).isEqualTo(today(b));
        JsonNode late = postOld(b, debt(c, 3_000_000, "OLD-2"), with(advance(c, 500_000, "not_applicable"), "reference",
                "REC-1"));
        for (int i = 1; i <= 2; i++) {
            Map<String, Object> entry = header(journalId(line(late, i)));
            assertThat(at(entry.get("postingDate"))).isBetween(before, Instant.now().plusSeconds(1));
            assertThat(at(entry.get("balanceDate"))).isEqualTo(start(lastMonth, KAMPALA));
        }
        assertThat(header(journalId(line(late, 1))).get("postingDate")).as("one time for the whole entry")
                .isEqualTo(header(journalId(line(late, 2))).get("postingDate"));
        // The closed month keeps its figure; the late balance is in the ledger from today on.
        assertThat(tbAsOf(b.org(), lastMonth.plusMonths(1).minusDays(1).toString(), TbView.POST_CLOSING).get("1300"))
                .isEqualByComparingTo("10000000");
        assertThat(balance(b, "1300")).isEqualTo("13000000");
        ledgerIsSound(b);

        // Undone after the close as well: the closed month stays, and the reversal is no movement either.
        good(tryReverse(b, first));
        Map<String, Object> undone = header(reversalOf(journalId(line(first, 1))));
        assertThat(at(undone.get("postingDate"))).isBetween(before, Instant.now().plusSeconds(1));
        assertThat(at(undone.get("balanceDate"))).isEqualTo(start(lastMonth, KAMPALA));
        assertThat(tbAsOf(b.org(), lastMonth.plusMonths(1).minusDays(1).toString(), TbView.POST_CLOSING).get("1300"))
                .isEqualByComparingTo("10000000");
        assertThat(balance(b, "1300")).isEqualTo("3000000");
        ledgerIsSound(b);
    }

    @Test
    @DisplayName("books that are locked past the cut-off date stay locked: the balance is posted today")
    void booksLockedFurther() {
        Books b = company(KAMPALA);
        LocalDate thisMonth = cutOffDay();
        LocalDate lastMonth = thisMonth.minusMonths(1);
        monthlyPeriods(b, lastMonth, thisMonth);
        cutOff(b, lastMonth);
        String locked = thisMonth.minusDays(1).toString();
        good(tryLockBooks(b, thisMonth.minusDays(1)));
        JsonNode posted = postOld(b, debt(customer(b, "Locked Ltd"), 1_000));
        Map<String, Object> entry = header(journalId(line(posted, 1)));
        assertThat(at(entry.get("postingDate"))).isAfter(start(thisMonth, KAMPALA).minusMillis(1));
        assertThat(at(entry.get("balanceDate"))).isEqualTo(start(lastMonth, KAMPALA));
        assertThat(booksLockedThrough(b)).isEqualTo(locked);
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ stock and fixed assets

    @Test
    @DisplayName("in a migration an opening count, a stock import and an asset import go to 3900 with the balance date")
    void stockAndAssets() {
        Books b = migrating();
        Books checker = withRole(b, "Administrator");
        String store = okAs(b, 201, "POST", "/inventory/locations", Map.of("code", "STORE", "name", "Store", "type",
                "storage_room")).get("id").asString();
        String rice = product(b, "RICE", 4_000);
        product(b, "SUGAR", 3_500);
        openingCount(b, checker, store, rice, 10);
        assertOpening(b, "stock_adjustment", "Dr 1400 40000", "Cr 3900 40000");

        okAs(b, 201, "POST", "/inventory/locations", Map.of("code", "SHOP", "name", "Shop", "type", "storage_room"));
        List<Map<String, Object>> rows = List.of(new LinkedHashMap<>(Map.of("rowNo", 1, "productCode", "SUGAR",
                "locationCode", "SHOP", "quantity", "20", "unitCost", "3400")));
        JsonNode preview = good(as(b, "POST", "/inventory/opening-stock/preview", Map.of("rows", rows)));
        assertThat(preview.toString()).contains("OPENING").contains("3900");
        good(call("POST", "/inventory/opening-stock/import", Map.of("rows", rows, "previewToken",
                preview.get("previewToken").asString(), "approve", true, "fileName", "opening.csv"), checker.token()));
        assertOpening(b, "opening_stock_import", "Dr 1400 68000", "Cr 3900 68000");

        String category = okAs(b, 201, "POST", "/asset-categories", Map.of("name", "Vehicles", "depreciationMethod",
                "straight_line")).get("id").asString();
        Map<String, Object> file = new LinkedHashMap<>(Map.of("openingDate", cutOffDay().minusDays(1).toString(),
                "rows", List.of(Map.of("name", "Truck", "category", category, "cost", 10_000_000,
                        "accumulatedDepreciation", 6_000_000, "inServiceDate", (cutOffDay().getYear() - 2) + "-01-01",
                        "usefulLife", 60))));
        JsonNode early = good(as(b, "POST", "/fixed-assets/import/preview", file));
        assertThat(early.toString()).contains("openingDate cannot be before the cut-off date");
        file.put("openingDate", cutOffDay().toString());
        JsonNode fine = good(as(b, "POST", "/fixed-assets/import/preview", file));
        file.put("previewToken", fine.get("previewToken").asString());
        file.put("approve", true);
        good(as(b, "POST", "/fixed-assets/import", file));
        String asset = entryOf(b, "asset_import");
        assertThat(journal(asset)).contains("Cr 3900 4000000").hasSize(3);
        assertThat(at(header(asset).get("balanceDate"))).isEqualTo(start(cutOffDay(), KAMPALA));

        assertThat(balance(b, "3900")).isEqualTo("-4108000");
        assertThat(balance(b, "3100")).as("Retained Earnings is not touched").isEqualTo("0");
        // An ordinary count difference is one of its own day: no opening entry, no 3900.
        count(b, checker, "spot", store, rice, 12);
        assertThat(balance(b, "3900")).isEqualTo("-4108000");
        ledgerIsSound(b);

        // The asset import can be taken back, opening stock cannot: from then on the date is final, and it says so.
        String batch = id(okAs(b, 200, "GET", "/fixed-assets/import/batches", null).get(0));
        good(as(b, "POST", "/fixed-assets/import/batches/" + batch + "/reverse", null));
        assertThat(at(header(reversalOf(asset)).get("balanceDate"))).isEqualTo(start(cutOffDay(), KAMPALA));
        assertThat(balance(b, "3900")).isEqualTo("-108000");
        assertThat(refused(409, tryCutOff(b, cutOffDay().minusDays(1)))).contains("opening stock").contains(
                "cannot be reversed").doesNotContain("Reverse");
        ledgerIsSound(b);
    }

    private void assertOpening(Books b, String sourceType, String... lines) {
        String entry = entryOf(b, sourceType);
        assertThat(journal(entry)).containsExactlyInAnyOrder(lines);
        Map<String, Object> header = header(entry);
        assertThat(header.get("journal")).isEqualTo("OPENING");
        assertThat(at(header.get("balanceDate"))).isEqualTo(start(cutOffDay(), KAMPALA));
        assertThat(at(header.get("postingDate"))).as("the goods came in today")
                .isAfter(Instant.now().minus(Duration.ofMinutes(10)));
    }

    private String entryOf(Books b, String sourceType) {
        return jdbc.sql("SELECT id FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ?")
                .params(b.org(), sourceType).query(String.class).single();
    }

    private String product(Books b, String code, int cost) {
        String id = UUID.randomUUID().toString();
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"costingMethod\","
                    + " \"salesPrice\", \"costPrice\", \"trackInventory\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                    + " 'stockable', 'AVCO', 0, ?, true, now())").params(id, b.org(), code, code, cost).update();
        });
        return id;
    }

    private void openingCount(Books b, Books checker, String store, String product, int quantity) {
        count(b, checker, "opening", store, product, quantity);
    }

    private void count(Books b, Books checker, String type, String store, String product, int quantity) {
        good(tryCount(b, checker, type, store, product, quantity));
    }

    private Res tryCount(Books b, Books checker, String type, String store, String product, int quantity) {
        JsonNode session = okAs(b, 201, "POST", "/inventory/counts/start", Map.of("locationId", store, "countType",
                type, "scopeProductIds", List.of(product)));
        okAs(b, 200, "PATCH", "/inventory/counts/" + id(session) + "/draft", Map.of("lines", List.of(Map.of("lineId",
                id(session.get("lines").get(0)), "countedQty", quantity, "reason", "Counted"))));
        return call("POST", "/inventory/counts/" + id(session) + "/submit", Map.of(), checker.token());
    }

    // ------------------------------------------------------------------ Opening Balance Equity

    @Test
    @DisplayName("3900 and its journal are created with the cut-off date; only opening entries reach the account")
    void openingBalanceEquity() {
        Books b = company(KAMPALA);
        assertThat(accounts(b, "3900")).isZero();
        cutOff(b, cutOffDay());
        assertThat(mappedCode(b.org(), "opening_balance_equity")).isEqualTo("3900");
        assertThat(jdbc.sql("SELECT \"allowManualPosting\" FROM \"Account\" WHERE id = ?").param(account(b.org(),
                "3900")).query(Boolean.class).single()).isFalse();
        assertThat(refused(400, as(b, "POST", "/journal-entries", manual(b, "3900")))).contains(
                "Account 3900 does not allow manual posting");
        assertThatThrownBy(() -> post(b, Instant.now(), "acc0", "3900", "1100")).hasMessageContaining(
                "3900 Opening Balance Equity only takes the balances brought from the old books");
        // Nor when the company opens the account to manual posting by itself.
        jdbc.sql("UPDATE \"Account\" SET \"allowManualPosting\" = true WHERE id = ?").param(account(b.org(), "3900"))
                .update();
        Res staged = as(b, "POST", "/journal-entries", manual(b, "3900"));
        assertThat(refused(400, staged.status() < 300 ? as(b, "POST", "/journal-entries/" + id(staged.body()) + "/post",
                null) : staged)).contains("only takes the balances brought from the old books");
        assertThat(balance(b, "3900")).isEqualTo("0");
    }

    @Test
    @DisplayName("an account 3900 the company uses already is not taken over: it chooses another equity account")
    void otherAccount3900() {
        Books b = company(KAMPALA);
        String equity = jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = 'equity'").query(String.class)
                .single();
        okAs(b, 201, "POST", "/accounts", Map.of("code", "3900", "name", "Owner's private account", "categoryId",
                equity));
        assertThat(refused(409, tryCutOff(b, cutOffDay()))).contains("Account 3900 (Owner's private account) exists"
                + " already");
        assertThat(okAs(b, 200, "GET", MIGRATION, null).get("cutOffDate").isNull()).isTrue();

        okAs(b, 200, "PUT", "/account-mappings/opening_balance_equity", Map.of("accountId", account(b.org(), "3100"),
                "force", true));
        assertThat(refused(409, tryCutOff(b, cutOffDay()))).contains("is Retained Earnings");
        String own = id(okAs(b, 201, "POST", "/accounts", Map.of("code", "3950", "name", "Opening balances",
                "categoryId", equity)));
        okAs(b, 200, "PUT", "/account-mappings/opening_balance_equity", Map.of("accountId", own, "force", true));
        assertThat(cutOff(b, cutOffDay()).get("equityAccount").get("code").asString()).isEqualTo("3950");
        JsonNode posted = postOld(b, debt(customer(b, "Own Account Ltd"), 1_000));
        assertThat(journal(journalId(line(posted, 1)))).containsExactly("Dr 1300 1000", "Cr 3950 1000");
        assertThat(balance(b, "3900")).isEqualTo("0");
        ledgerIsSound(b);
    }

    private long accounts(Books b, String code) {
        return jdbc.sql("SELECT count(*) FROM \"Account\" WHERE \"organizationId\" = ? AND code = ?").params(b.org(),
                code).query(Long.class).single();
    }

    private Map<String, Object> manual(Books b, String code) {
        return Map.of("journalCode", "GEN", "date", today(b), "description", "By hand", "lines", List.of(
                Map.of("accountId", account(b.org(), code), "debit", 10), Map.of("accountId", account(b.org(), "1100"),
                        "credit", 10)));
    }

    // ------------------------------------------------------------------ finished

    @Test
    @DisplayName("a finished migration takes nothing more and gives nothing back")
    void finished() {
        Books b = migrating();
        Books checker = withRole(b, "Administrator");
        String c = customer(b, "Finished Ltd");
        JsonNode posted = postOld(b, debt(c, 1_000, "OLD-1"));
        JsonNode waiting = enter(b, debt(c, 2_000, "OLD-2"));
        String store = okAs(b, 201, "POST", "/inventory/locations", Map.of("code", "STORE", "name", "Store", "type",
                "storage_room")).get("id").asString();
        String rice = product(b, "RICE", 4_000);
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("UPDATE \"OpeningBalanceMigration\" SET status = 'finished' WHERE \"organizationId\" = ?")
                    .param(b.org()).update();
        });
        for (Res r : List.of(tryEnter(b, debt(c, 5, "OLD-3")), tryApprove(b, waiting), tryReverse(b, posted),
                tryCutOff(b, cutOffDay().minusDays(1)), moneyAs(b, "POST", "/invoices/" + id(line(posted, 1)
                        .get("document")) + "/cancel", Map.of("reason", "x")))) {
            assertThat(refused(409, r)).contains("is finished");
        }
        assertThat(refused(400, tryCount(b, checker, "opening", store, rice, 10))).contains("is finished");
        assertThat(balance(b, "1300")).isEqualTo("1000");
        assertThat(balance(b, "1400")).isEqualTo("0");
        ledgerIsSound(b);
    }

    // ------------------------------------------------------------------ the nightly check

    @Test
    @DisplayName("I30 finds what came in by other means: a wrong date, a wrong account, an ordinary entry on 3900, open"
            + " books")
    void nightlyCheck() {
        Books b = migrating();
        JsonNode posted = postOld(b, debt(customer(b, "Checked Ltd"), 1_000), debt(customer(b, "Undone Ltd"), 2_000));
        good(tryReverse(b, posted, id(line(posted, 2))));
        String opening = journalId(line(posted, 1));
        String reversal = reversalOf(journalId(line(posted, 2)));
        String ordinary = ordinary(b, Instant.now());
        ledgerIsSound(b);
        Instant start = start(cutOffDay(), KAMPALA);
        Instant dayBefore = start(cutOffDay().minusDays(1), KAMPALA);

        for (String other : List.of(ordinary, post(b, Instant.now(), "acc0", "5200", "1100"))) {
            finds(b, "other entry before the cut-off date", "JournalEntry", "postingDate", other,
                    start.minusSeconds(1));
        }
        finds(b, "other entry on Opening Balance Equity", "JournalLine", "accountId", lineOn(ordinary, "1100"),
                account(b.org(), "3900"));
        finds(b, "balance date is not the cut-off date", "JournalEntry", "balanceDate", opening, dayBefore);
        finds(b, "reversal has another balance date than its original", "JournalEntry", "balanceDate", reversal,
                dayBefore);
        finds(b, "account outside the balance sheet", "JournalLine", "accountId", lineOn(opening, "1300"),
                account(b.org(), "5200"));
        finds(b, "books open before the cut-off date", "Organization", "booksLockDate", b.org(), dayBefore);
    }

    @Test
    @DisplayName("what is posted is evidence: the application can change neither the two dates nor a posted line")
    void evidence() {
        Books b = migrating();
        JsonNode posted = postOld(b, debt(customer(b, "Evidence Ltd"), 1_000, "OLD-1"));
        String opening = "\"JournalEntry\" WHERE id = '" + journalId(line(posted, 1)) + "'";
        String ordinary = "\"JournalEntry\" WHERE id = '" + ordinary(b, Instant.now()) + "'";
        String line = "\"OpeningBalanceLine\" WHERE id = '" + id(line(posted, 1)) + "'";
        List<String> changes = List.of(change(opening, "\"balanceDate\" = NULL"),
                change(opening, "\"postingDate\" = \"postingDate\" + interval '1 day'"),
                change(ordinary, "\"balanceDate\" = \"postingDate\""), change(line, "amount = 5"),
                change(line, "\"duplicateKey\" = NULL"), change(line, "status = 'waiting'"), "DELETE FROM " + line,
                "DELETE FROM \"OpeningBalanceBatch\" WHERE id = '" + id(posted) + "'");
        for (String change : changes) {
            assertThatThrownBy(() -> inTenant(b.org(), b.ownerId(), () -> jdbc.sql(change).update())).as(change)
                    .isInstanceOf(DataIntegrityViolationException.class).hasMessageMatching(
                            "(?s).*(reverse it|cannot move from posted to waiting).*");
        }
        ledgerIsSound(b);
    }

    private static String change(String row, String set) {
        return "UPDATE " + row.replace(" WHERE ", " SET " + set + " WHERE ");
    }

    /** Change one value as only the owner of the tables can, see that the check names it, and change it back. */
    private void finds(Books b, String problem, String table, String column, String id, Object wrong) {
        Object right = jdbc.sql("SELECT \"" + column + "\" FROM \"" + table + "\" WHERE id = ?").param(id).query()
                .singleValue();
        tamper(table, column, id, wrong);
        assertThat(problems(b)).containsExactly(problem);
        tamper(table, column, id, right);
        ledgerIsSound(b);
    }

    /** What I30 reports. */
    private List<String> problems(Books b) {
        JsonNode found = check(b, LedgerIntegrityService.OPENING_BALANCES);
        List<String> out = found.get("rows").valueStream().map(r -> r.get("problem").asString()).toList();
        assertThat(found.get("ok").asBoolean()).as(found.toString()).isEqualTo(out.isEmpty());
        return out;
    }

    private void tamper(String table, String column, String id, Object value) {
        String sql = "UPDATE \"" + table + "\" SET \"" + column + "\" = ? WHERE id = ?";
        try (Connection owner = flyway.getConfiguration().getDataSource().getConnection()) {
            owner.setAutoCommit(false);
            try (Statement off = owner.createStatement(); PreparedStatement change = owner.prepareStatement(sql)) {
                off.execute("SET LOCAL session_replication_role = replica");
                change.setObject(1, switch (value) {
                    case Instant at -> at.atOffset(ZoneOffset.UTC).toLocalDateTime();
                    case Timestamp at -> at.toLocalDateTime();
                    default -> value;
                });
                change.setString(2, id);
                assertThat(change.executeUpdate()).isEqualTo(1);
            }
            owner.commit();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private String reversalOf(String entryId) {
        return jdbc.sql("SELECT id FROM \"JournalEntry\" WHERE \"reversalOfId\" = ?").param(entryId)
                .query(String.class).single();
    }

    private String lineOn(String entryId, String code) {
        return jdbc.sql("SELECT l.id FROM \"JournalLine\" l JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE"
                + " l.\"journalEntryId\" = ? AND a.code = ?").params(entryId, code).query(String.class).single();
    }

    // ------------------------------------------------------------------ helpers

    private Res tryCutOff(Books b, LocalDate day) {
        return moneyAs(b, "PUT", MIGRATION, Map.of("cutOffDate", day.toString()));
    }
}
