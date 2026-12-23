package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S108: nothing changes for a company that has no opening-balance migration. The cases drive the public routes of
 * the four services that open balances, and of normal accounting, in a new company each, and compare everything the
 * company then has in its ledger with a recording ({@link LedgerRecording}).
 *
 * <p>The recordings were made on the code before the migration feature. The same cases run in each situation in which
 * a company has no migration: one subclass per situation, which only overrides {@link #situation()}.
 */
abstract class OpeningRegressionCases extends AccountingFixtures {

    static final String KAMPALA = "Africa/Kampala";

    private int products;

    /** Puts the installation into the situation the cases run in, once, before the first case. */
    protected void situation() {}

    @BeforeAll
    void enterSituation() {
        situation();
    }

    /** A new company: books, the token of a second Administrator, its recording and last year. */
    record Company(Books books, String checker, LedgerRecording ledger, int year) {

        String org() {
            return books.org();
        }

        String day(int month, int day) {
            return LocalDate.of(year, month, day).toString();
        }
    }

    // ------------------------------------------------------------------ opening balances

    @Test
    @DisplayName("opening balances: accounts, customers, suppliers, foreign currency, refusals, list and reversal")
    void openingBalances() {
        openingBalances("opening-balances", KAMPALA);
    }

    @Test
    @DisplayName("opening balances of a company that keeps UTC days")
    void openingBalancesInUtc() {
        openingBalances("opening-balances-utc", "UTC");
    }

    private void openingBalances(String recording, String zone) {
        Company c = company(zone);
        Books b = c.books();
        String cash = account(b.org(), "1100");
        String loan = newAccount(c, "2500", "Bank loan", "non_current_liability");
        String dollars = c.ledger().name(okAs(b, 201, "POST", "/accounts/cash-flow", Map.of("code", "1210", "name",
                "Dollar bank", "accountType", "bank", "currencyId", "USD")).get("id").asString(), "dollar bank");
        String closed = newAccount(c, "2600", "Closed to manual posting", "current_liability");
        okAs(b, 200, "PATCH", "/accounts/" + closed, Map.of("allowManualPosting", false));
        String first = partner(c, "CUST-A", "Customer A", true);
        String second = partner(c, "CUST-B", "Customer B", true);
        String supplier = partner(c, "SUPP-S", "Supplier S", false);
        c.ledger().rememberSetUp();

        JsonNode posted = answer(c, "Post accounts, customers and suppliers", moneyAs(b, "POST", "/opening-balances",
                Map.of("date", c.day(12, 1), "reference", "Old books", "accounts", List.of(
                                Map.of("accountId", cash, "debit", 5_000_000),
                                Map.of("accountId", loan, "credit", 2_000_000, "description", "Loan of the old bank"),
                                Map.of("accountId", dollars, "debit", 500, "currencyCode", "USD", "exchangeRate", 3700)),
                        "customers", List.of(
                                Map.of("partnerId", first, "amount", 1_000_000, "dueDate", c.day(12, 31), "reference",
                                        "OLD-001"),
                                Map.of("partnerId", first, "amount", 750_000, "reference", "OLD-002"),
                                Map.of("partnerId", second, "amount", 200, "currencyCode", "USD", "exchangeRate", 3700)),
                        "suppliers", List.of(
                                Map.of("partnerId", supplier, "amount", 900_000, "dueDate", c.day(12, 31), "reference",
                                        "BILL-7"),
                                Map.of("partnerId", supplier, "amount", 300, "currencyCode", "USD", "exchangeRate",
                                        3750)))));
        answer(c, "List", sorted(as(b, "GET", "/opening-balances", null)));
        String batch = posted.get("batchId").asString();
        answer(c, "Reverse on the original date", moneyAs(b, "POST", "/opening-balances/" + batch + "/reverse",
                Map.of("reason", "Wrong file")));
        answer(c, "Reverse it again", moneyAs(b, "POST", "/opening-balances/" + batch + "/reverse", Map.of("reason",
                "Wrong file")));

        JsonNode more = answer(c, "Post debts and a debit difference", moneyAs(b, "POST", "/opening-balances", Map.of(
                "date", c.day(12, 1), "accounts", List.of(Map.of("accountId", loan, "credit", 300_000)), "customers",
                List.of(Map.of("partnerId", second, "amount", 250_000)))));
        answer(c, "Reverse on a later date", moneyAs(b, "POST", "/opening-balances/" + more.get("batchId").asString()
                + "/reverse", Map.of("reason", "Entered twice", "date", c.day(12, 20))));

        refusals(c, cash, first, closed);
        record(c, recording);
    }

    private void refusals(Company c, String cash, String customer, String closed) {
        Books b = c.books();
        String day = c.day(12, 1);
        answer(c, "Refused: nothing entered", moneyAs(b, "POST", "/opening-balances", Map.of("date", day)));
        answer(c, "Refused: receivable account", moneyAs(b, "POST", "/opening-balances", Map.of("date", day, "accounts",
                List.of(Map.of("accountId", account(b.org(), "1300"), "debit", 10)))));
        answer(c, "Refused: stock account", moneyAs(b, "POST", "/opening-balances", Map.of("date", day, "accounts",
                List.of(Map.of("accountId", account(b.org(), "1400"), "debit", 10)))));
        answer(c, "Accepted: tax account", moneyAs(b, "POST", "/opening-balances", Map.of("date", day, "accounts",
                List.of(Map.of("accountId", account(b.org(), "2200"), "credit", 10)))));
        answer(c, "Refused: account closed to manual posting", moneyAs(b, "POST", "/opening-balances", Map.of("date",
                day, "accounts", List.of(Map.of("accountId", closed, "credit", 10)))));
        answer(c, "Refused: debit and credit on one line", moneyAs(b, "POST", "/opening-balances", Map.of("date", day,
                "accounts", List.of(Map.of("accountId", cash, "debit", 10, "credit", 10)))));
        answer(c, "Refused: a customer balance of zero", moneyAs(b, "POST", "/opening-balances", Map.of("date", day,
                "customers", List.of(Map.of("partnerId", customer, "amount", 0)))));
    }

    // ------------------------------------------------------------------ stock

    @Test
    @DisplayName("stock: approved opening count, a gain and a loss of a normal count, opening stock import with preview")
    void stock() {
        Company c = company(KAMPALA);
        Books b = c.books();
        String store = location(c, "STORE", "Store");
        location(c, "SHOP", "Shop");
        String rice = product(c, "RICE", "Rice", 4000);
        product(c, "SUGAR", "Sugar", 3500);
        product(c, "OIL", "Cooking oil", 6000);
        c.ledger().rememberSetUp();

        count(c, "opening", store, rice, 10);
        count(c, "spot", store, rice, 12);
        count(c, "spot", store, rice, 9);

        List<Map<String, Object>> rows = List.of(importRow(1, "SUGAR", 20, 3400), importRow(2, "OIL", 5, 6200));
        JsonNode preview = answer(c, "Preview the import", as(b, "POST", "/inventory/opening-stock/preview", Map.of(
                "rows", rows)));
        Map<String, Object> file = Map.of("rows", rows, "previewToken", preview.get("previewToken").asString(),
                "approve", true, "fileName", "opening.csv");
        JsonNode run = answer(c, "Import", call("POST", "/inventory/opening-stock/import", file, c.checker()));
        answer(c, "Import the file again", call("POST", "/inventory/opening-stock/import", file, c.checker()));
        answer(c, "Reconciliation of the import", as(b, "GET", "/inventory/opening-stock/runs/" + run.get("id").asString()
                + "/reconciliation", null));
        JsonNode tie = okAs(b, 200, "GET", "/reports/inventory/gl-tieout", null);
        assertThat(tie.get("variance").decimalValue()).as(tie.toString()).isEqualByComparingTo("0");
        record(c, "stock");
    }

    private static Map<String, Object> importRow(int no, String product, int quantity, int cost) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rowNo", no);
        row.put("productCode", product);
        row.put("locationCode", "SHOP");
        row.put("quantity", String.valueOf(quantity));
        row.put("unitCost", String.valueOf(cost));
        return row;
    }

    /** Counted by the owner, submitted by the second Administrator (separation of duties is on for stock counts). */
    private Res count(Company c, String type, String location, String product, int quantity) {
        JsonNode session = okAs(c.books(), 201, "POST", "/inventory/counts/start", Map.of("locationId", location,
                "countType", type, "scopeProductIds", List.of(product)));
        String id = session.get("id").asString();
        okAs(c.books(), 200, "PATCH", "/inventory/counts/" + id + "/draft", Map.of("lines", List.of(Map.of("lineId",
                session.get("lines").get(0).get("id").asString(), "countedQty", quantity, "reason", "Counted"))));
        return call("POST", "/inventory/counts/" + id + "/submit", Map.of(), c.checker());
    }

    // ------------------------------------------------------------------ fixed assets

    @Test
    @DisplayName("fixed assets: import with preview, depreciation, revaluation, realised surplus on disposal, reversal")
    void fixedAssets() {
        Company c = company(KAMPALA);
        Books b = c.books();
        String surplus = newAccount(c, "3200", "Revaluation surplus", "equity");
        okAs(b, 200, "PUT", "/account-mappings/asset_revaluation_surplus", Map.of("accountId", surplus, "force", true));
        String category = c.ledger().name(okAs(b, 201, "POST", "/asset-categories", Map.of("name", "Vehicles",
                "depreciationMethod", "straight_line")).get("id").asString(), "category");
        c.ledger().rememberSetUp();

        String truck = importAsset(c, "truck", category, 10_000_000, 6_000_000).get("assets").get(0).get("id").asString();
        okAs(b, 201, "POST", "/fixed-assets/" + truck + "/depreciation/run", Map.of("period", c.year() + "-07", "assetId",
                truck, "postEntries", true));
        okAs(b, 201, "POST", "/fixed-assets/" + truck + "/revaluations", Map.of("newValue", 5_000_000,
                "revaluationDate", c.day(8, 20), "reason", "Valuer's report"));
        okAs(b, 201, "POST", "/fixed-assets/" + truck + "/depreciation/run", Map.of("period", c.year() + "-09", "assetId",
                truck, "postEntries", true));
        okAs(b, 201, "POST", "/fixed-assets/" + truck + "/disposal", Map.of("disposalMethod", "sold", "disposalValue",
                4_500_000, "disposalDate", c.day(10, 15), "proceedsMode", "cash", "proceedsAccountId",
                account(b.org(), "1100")));

        JsonNode desk = importAsset(c, "desk", category, 800_000, 200_000);
        answer(c, "Reverse the import of the desk", moneyAs(b, "POST", "/fixed-assets/import/batches/"
                + desk.get("id").asString() + "/reverse", null));
        record(c, "fixed-assets");
    }

    private Map<String, Object> assetFile(Company c, String name, String category, int cost, int accumulated) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("category", category);
        row.put("cost", cost);
        row.put("accumulatedDepreciation", accumulated);
        row.put("inServiceDate", (c.year() - 2) + "-07-01");
        row.put("usefulLife", 60);
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("openingDate", c.day(6, 30));
        file.put("rows", List.of(row));
        return file;
    }

    private JsonNode importAsset(Company c, String name, String category, int cost, int accumulated) {
        Map<String, Object> file = assetFile(c, name, category, cost, accumulated);
        JsonNode preview = answer(c, "Preview the import of the " + name, as(c.books(), "POST",
                "/fixed-assets/import/preview", file));
        file.put("previewToken", preview.get("previewToken").asString());
        file.put("approve", true);
        return answer(c, "Import the " + name, as(c.books(), "POST", "/fixed-assets/import", file));
    }

    // ------------------------------------------------------------------ normal accounting

    @Test
    @DisplayName("normal accounting: invoice, deposit, payments, bill, manual journal, month-end and year-end close")
    void normalAccounting() {
        Company c = company(KAMPALA);
        Books b = c.books();
        JsonNode year = okAs(b, 201, "POST", "/fiscal-years", Map.of("startDate", c.day(1, 1), "periodicity", "monthly"));
        String customer = partner(c, "CUST-A", "Customer A", true);
        String supplier = partner(c, "SUPP-S", "Supplier S", false);
        String service = service(c);
        c.ledger().rememberSetUp();

        String invoice = document(c, "/invoices", customer, service, c.day(3, 10), 1_000_000, "invoice");
        String deposit = c.ledger().name(money(b, "/customer-deposits", Map.of("partnerId", customer, "amount", 200_000,
                "paymentMethod", "cash", "receivedDate", c.day(3, 12))).get("id").asString(), "deposit");
        money(b, "/customer-deposits/" + deposit + "/apply", Map.of("documentId", invoice));
        money(b, "/payments", Map.of("partnerId", customer, "paymentDate", c.day(3, 20), "amount", 300_000,
                "paymentMethod", "bank", "allocations", List.of(Map.of("documentId", invoice, "amount", 300_000))));
        money(b, "/payments", Map.of("partnerId", customer, "paymentDate", c.day(3, 25), "amount", 600_000,
                "paymentMethod", "cash", "allowOverpayment", true, "allocations", List.of(Map.of("documentId", invoice,
                        "amount", 500_000))));
        String bill = document(c, "/vendor-bills", supplier, service, c.day(3, 15), 400_000, "bill");
        money(b, "/supplier-payments", Map.of("partnerId", supplier, "paymentDate", c.day(3, 28), "amount", 400_000,
                "paymentMethod", "cheque", "allocations", List.of(Map.of("documentId", bill, "amount", 400_000))));
        String manual = c.ledger().name(postManualJe(b, c.day(3, 30), List.of(JeLine.dr("5200", 50_000), JeLine.cr("1100",
                50_000))), "manual entry");
        okAs(b, 200, "POST", "/journal-entries/" + manual + "/reverse", null);
        postManualJe(b, c.day(3, 31), List.of(JeLine.dr("5200", 70_000), JeLine.cr("1100", 70_000)));

        answer(c, "Close March", as(b, "POST", "/fiscal-periods/" + periodFor(b.org(), c.day(3, 31)) + "/close", null));
        String yearId = c.ledger().name(year.get("id").asString(), "last year");
        for (JsonNode s : okAs(b, 200, "GET", "/fiscal-years/" + yearId + "/close-checklist", null).get("signOffs")) {
            okAs(b, 200, "PUT", "/fiscal-years/" + yearId + "/close-checklist/" + s.get("key").asString(), Map.of(
                    "signed", true));
        }
        answer(c, "Close the year", without("periods", as(b, "POST", "/fiscal-years/" + yearId + "/close", Map.of(
                "lockPeriods", false))));
        answer(c, "Trial balance of the year", as(b, "GET", "/reports/accounting/trial-balance?from=" + c.day(1, 1)
                + "&to=" + c.day(12, 31), null));
        record(c, "normal-accounting");
    }

    private String document(Company c, String route, String partner, String service, String date, int amount,
            String name) {
        String id = c.ledger().name(okAs(c.books(), 200, "POST", route, Map.of("partnerId", partner, "issueDate", date,
                "lines", List.of(Map.of("productId", service, "quantity", 1, "unitPrice", amount)))).get("id")
                .asString(), name);
        okAs(c.books(), 200, "POST", route + "/" + id + "/post", Map.of());
        return id;
    }

    private JsonNode money(Books b, String path, Map<String, Object> body) {
        Res r = moneyAs(b, "POST", path, body);
        assertThat(r.status()).as(path + " → " + r.raw().body()).isBetween(200, 201);
        return r.body();
    }

    // ------------------------------------------------------------------ account not set

    @Test
    @DisplayName("without the retained earnings setting every way to open a balance is refused with the same message")
    void retainedEarningsNotSet() {
        Company c = company(KAMPALA);
        Books b = c.books();
        String cash = account(b.org(), "1100");
        String customer = partner(c, "CUST-A", "Customer A", true);
        String store = location(c, "STORE", "Store");
        location(c, "SHOP", "Shop");
        String rice = product(c, "RICE", "Rice", 4000);
        String category = c.ledger().name(okAs(b, 201, "POST", "/asset-categories", Map.of("name", "Vehicles",
                "depreciationMethod", "straight_line")).get("id").asString(), "category");
        document(c, "/invoices", customer, service(c), c.day(3, 10), 1_000_000, "invoice");
        okAs(b, 201, "POST", "/fiscal-years", Map.of("startDate", c.day(1, 1), "periodicity", "monthly"));
        inTenant(b.org(), b.ownerId(), () -> {
            jdbc.sql("DELETE FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key = 'retained_earnings'")
                    .param(b.org()).update();
        });
        c.ledger().rememberSetUp();

        answer(c, "Opening balance of an account", moneyAs(b, "POST", "/opening-balances", Map.of("date", c.day(12, 1),
                "accounts", List.of(Map.of("accountId", cash, "debit", 100)))));
        answer(c, "Opening balance of a customer", moneyAs(b, "POST", "/opening-balances", Map.of("date", c.day(12, 1),
                "customers", List.of(Map.of("partnerId", customer, "amount", 100)))));
        answer(c, "Opening count", count(c, "opening", store, rice, 10));
        answer(c, "Preview of an opening stock import", as(b, "POST", "/inventory/opening-stock/preview", Map.of("rows",
                List.of(importRow(1, "RICE", 20, 3400)))));
        answer(c, "Preview of an asset import", as(b, "POST", "/fixed-assets/import/preview", assetFile(c, "truck",
                category, 10_000_000, 6_000_000)));
        answer(c, "Close March", as(b, "POST", "/fiscal-periods/" + periodFor(b.org(), c.day(3, 31)) + "/close", null));
        record(c, "retained-earnings-not-set");
    }

    // ------------------------------------------------------------------ the company

    /** A new company in shillings, with the default chart of accounts and two Administrators. */
    private Company company(String zone) {
        Instant started = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String code = "obr-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "owner@" + code + ".test";
        Res boot = call("POST", "/organizations/bootstrap", Map.of("organizationCode", code, "organizationName",
                "Opening regression", "adminEmail", email, "adminFirstName", "Owner", "adminPassword", "Owner@12345",
                "timezone", zone, "currencyCode", "UGX"), (String) null);
        assertThat(boot.status()).as(boot.raw().body()).isEqualTo(201);
        String org = boot.body().get("organization").get("id").asString();
        String owner = boot.body().get("adminUser").get("id").asString();
        Books b = new Books(org, code, login(code, email, "Owner@12345"), owner);
        String role = jdbc.sql("SELECT \"A\" FROM \"_UserRoles\" WHERE \"B\" = ? LIMIT 1").param(owner)
                .query(String.class).single();
        String checkerMail = "checker@" + code + ".test";
        String checker = createUser(org, checkerMail, "Checker@12345", role);
        LedgerRecording ledger = new LedgerRecording(jdbc, org, code, ZoneId.of(zone), started);
        ledger.name(org, "company");
        ledger.name(owner, "owner");
        ledger.name(checker, "checker");
        return new Company(b, login(code, checkerMail, "Checker@12345"), ledger, LocalDate.now(ZoneId.of(zone))
                .getYear() - 1);
    }

    private String newAccount(Company c, String code, String name, String category) {
        String categoryId = jdbc.sql("SELECT id FROM \"AccountCategory\" WHERE key = ?").param(category)
                .query(String.class).single();
        return c.ledger().name(okAs(c.books(), 201, "POST", "/accounts", Map.of("code", code, "name", name, "categoryId",
                categoryId)).get("id").asString(), name.toLowerCase());
    }

    private String partner(Company c, String code, String name, boolean customer) {
        return c.ledger().name(okAs(c.books(), 201, "POST", "/partners", Map.of("code", code, "name", name, customer
                ? "isCustomer" : "isSupplier", true)).get("id").asString(), name);
    }

    private String location(Company c, String code, String name) {
        return c.ledger().name(okAs(c.books(), 201, "POST", "/inventory/locations", Map.of("code", code, "name", name,
                "type", "storage_room")).get("id").asString(), name.toLowerCase());
    }

    private String product(Company c, String code, String name, int cost) {
        return newProduct(c, code, name, "stockable", cost, true);
    }

    private String service(Company c) {
        return newProduct(c, "SERVICE", "Service", "service", 0, false);
    }

    /** The ids rise in order of creation: stock is posted in order of product id, so the recording needs one order. */
    private String newProduct(Company c, String code, String name, String type, int cost, boolean tracked) {
        String id = String.format("%08x", ++products) + UUID.randomUUID().toString().substring(8);
        inTenant(c.org(), c.books().ownerId(), () -> {
            jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"costingMethod\","
                    + " \"salesPrice\", \"costPrice\", \"trackInventory\", \"updatedAt\") VALUES (?, ?, ?, ?, ?, 'AVCO', 0,"
                    + " ?, ?, now())").params(id, c.org(), code, name, type, cost, tracked).update();
        });
        return c.ledger().name(id, name.toLowerCase());
    }

    // ------------------------------------------------------------------ recording

    private JsonNode answer(Company c, String title, Res r) {
        c.ledger().answer(title, r.status(), r.body());
        return r.body();
    }

    /** The list is ordered by creation time, which two documents of one batch can share: put it in order of number. */
    private Res sorted(Res r) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String part : List.of("entries", "documents")) {
            List<JsonNode> rows = new java.util.ArrayList<>();
            r.body().get(part).forEach(rows::add);
            rows.sort(java.util.Comparator.comparing(n -> n.get(part.equals("entries") ? "entryNumber" : "documentNumber")
                    .asString()));
            out.put(part, rows);
        }
        assertThat(r.body()).hasSize(2);
        return new Res(r.status(), mapper.valueToTree(out), r.raw());
    }

    private Res without(String field, Res r) {
        ((tools.jackson.databind.node.ObjectNode) r.body()).remove(field);
        return r;
    }

    /** What must hold for every company without a migration, then the comparison with the recording. */
    private void record(Company c, String name) {
        inTenant(c.org(), c.books().ownerId(), () -> {
            assertThat(jdbc.sql("SELECT code FROM \"Account\" WHERE \"organizationId\" = ? AND code IN ('3900', '3910')")
                    .param(c.org()).query(String.class).list()).as("migration accounts").isEmpty();
            assertThat(jdbc.sql("SELECT code FROM \"Journal\" WHERE \"organizationId\" = ? AND \"journalType\"::text ="
                    + " 'opening'").param(c.org()).query(String.class).list()).as("opening journals").isEmpty();
            assertThat(jdbc.sql("SELECT key FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key LIKE"
                    + " 'opening_balance%'").param(c.org()).query(String.class).list()).as("migration settings").isEmpty();
            assertThat(jdbc.sql("SELECT e.\"entryNumber\" FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ? AND"
                    + " to_jsonb(e) ->> 'balanceDate' IS NOT NULL").param(c.org()).query(String.class).list())
                    .as("entries with a balance date").isEmpty();
            LedgerRecording.verify(name, c.ledger().text());
        });
    }
}
