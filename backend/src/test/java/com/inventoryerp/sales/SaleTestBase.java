package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Fixtures of the sales-order ITs that post invoices: a branch with goods in stock, a revenue category, a fresh VAT
 * per test, the organization's fiscal provider (ADR-S095: an org setting, reset to {@code none} after the class), and
 * HTTP, ledger and user helpers.
 */
abstract class SaleTestBase extends ApiTestSupport {

    @Autowired
    StockService stock;

    @Autowired
    AccountResolverService accounts;

    @Autowired
    Flyway flyway;

    final String sfx = UUID.randomUUID().toString().substring(0, 8);
    SalesLedgerAssertions ledger;
    String adminId;
    String income;
    String category;
    String branch;
    String location;
    String goods;
    String vat;
    String vatAccount;

    @BeforeAll
    void fixtures() {
        ledger = new SalesLedgerAssertions(jdbc, demoOrg);
        adminId = jdbc.sql("SELECT id FROM \"User\" WHERE \"organizationId\" = ? AND email = 'admin@demo.test'")
                .param(demoOrg).query(String.class).single();
        // A category with its own income account, so revenue per customer is exact.
        String revenueCategory = jdbc.sql("SELECT \"categoryId\" FROM \"Account\" WHERE id = ?")
                .param(ledger.mapped("sales_revenue")).query(String.class).single();
        income = ok(201, "POST", "/accounts", Map.of("code", "4" + rnd(), "name", "Order sales " + sfx, "categoryId",
                revenueCategory)).get("id").asString();
        category = ok(201, "POST", "/product-categories", Map.of("name", "Orders " + sfx, "incomeAccountId", income))
                .get("id").asString();
        branch = branch("Sales branch " + sfx);
        location = location("Sales floor " + sfx, branch);
        goods = product("Cement " + sfx, "warn");
        receive(goods, location, 100_000);
    }

    @BeforeEach
    void freshVat() {
        String[] id = new String[1];
        inTenant(() -> id[0] = accounts.ensureByCode("229" + rnd(), "Output VAT SO " + sfx, "current_liability", null));
        vatAccount = id[0];
        vat = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Tax\" (id, \"organizationId\", name, code, rate, \"accountId\", \"updatedAt\") VALUES"
                + " (?, ?, ?, ?, 18, ?, now())").params(vat, demoOrg, "VAT 18 SO " + UUID.randomUUID().toString()
                        .substring(0, 8), "SO" + UUID.randomUUID().toString().substring(0, 6), vatAccount).update();
    }

    @AfterAll
    void localFiscalProvider() {
        fiscalProvider("none");
    }

    // ------------------------------------------------------------------ fixtures

    static String rnd() {
        return String.valueOf(ThreadLocalRandom.current().nextInt(100_000, 1_000_000));
    }

    void inTenant(Runnable r) {
        TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), () -> new TransactionTemplate(txm)
                .executeWithoutResult(s -> r.run()));
    }

    /** {@code body} as the admin of the DEMO organization, outside any transaction (as a job or a route runs it). */
    <T> T asTenant(java.util.function.Supplier<T> body) {
        return TenantContext.run(TenantContext.TenantStore.user(demoOrg, adminId), body);
    }

    /** The organization's fiscal provider ({@code none}: registered locally at once; {@code mock}: queued). */
    void fiscalProvider(String provider) {
        ok(200, "GET", "/sales/settings", null); // created with defaults on first read
        jdbc.sql("UPDATE \"SalesSettings\" SET \"fiscalProvider\" = ? WHERE \"organizationId\" = ?")
                .params(provider, demoOrg).update();
    }

    String branch(String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Branch\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES (?, ?, ?, ?, now())")
                .params(id, demoOrg, "B-" + UUID.randomUUID().toString().substring(0, 8), name).update();
        return id;
    }

    String location(String name, String branchId) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"InventoryLocation\" (id, \"organizationId\", code, name, type, \"branchId\", \"updatedAt\")"
                + " VALUES (?, ?, ?, ?, 'store', ?, now())").params(id, demoOrg, "L-" + UUID.randomUUID().toString()
                        .substring(0, 8), name, branchId).update();
        return id;
    }

    String partner(String name, String tin) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isCustomer\", \"taxNumber\", phone,"
                + " \"updatedAt\") VALUES (?, ?, ?, ?, true, ?, '0772000111', now())").params(id, demoOrg, "SOC-"
                        + UUID.randomUUID().toString().substring(0, 8), name, tin).update();
        return id;
    }

    String customer() {
        return partner("Order customer " + UUID.randomUUID().toString().substring(0, 6), null);
    }

    String product(String name, String stockPolicy) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"salesPrice\","
                + " \"costPrice\", \"trackInventory\", \"categoryId\", \"stockPolicy\", \"updatedAt\") VALUES (?, ?, ?, ?,"
                + " 'stockable', 100, 60, true, ?, ?::\"PosStockPolicy\", now())").params(id, demoOrg, "SOP-"
                        + UUID.randomUUID().toString().substring(0, 8), name, category, stockPolicy).update();
        return id;
    }

    void receive(String product, String loc, int qty) {
        inTenant(() -> stock.receive(StockMove.of(product, loc, new BigDecimal(qty)).unitCost(new BigDecimal("60"))));
    }

    /** A user holding only {@code permissions}, working at {@code branchId} (null: none); returns the token. */
    String user(String name, String branchId, String... permissions) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, demoOrg, name + " " + sfx, permissions).update();
        String email = name + "-" + sfx + "@demo.test";
        String id = createUser(demoOrg, email, "Orders@12345", role);
        if (branchId != null) {
            jdbc.sql("UPDATE \"User\" SET \"defaultBranchId\" = ? WHERE id = ?").params(branchId, id).update();
        }
        return login("DEMO", email, "Orders@12345");
    }

    Map<String, String> key(String token) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + token);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return h;
    }

    /** A sales order body of {@code qty} × {@code product} at 100 + VAT 18 %. */
    Map<String, Object> orderBody(String b, String customer, String product, int qty) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("branchId", b);
        body.put("partnerId", customer);
        body.put("lines", List.of(Map.of("productId", product, "quantity", qty, "unitPrice", 100, "taxId", vat)));
        return body;
    }

    JsonNode sale(String id) {
        return ok(200, "GET", "/sales/orders/" + id, null);
    }

    /** A posting route called with an idempotency key; asserts success. */
    JsonNode money(String path, Object body) {
        Res r = call("POST", path, body, key(adminToken));
        assertThat(r.status()).as(path + " → " + r.raw().body()).isLessThan(300);
        return r.body();
    }

    static String message(Res r) {
        JsonNode m = r.body() == null ? null : r.body().get("message");
        return m == null ? null : m.isArray() ? m.get(0).asString() : m.asString();
    }

    /** {@code sql} as the owner of the schema, with the evidence triggers of {@code table} off for this change only. */
    void asOwner(String table, String sql) throws Exception {
        try (Connection c = flyway.getConfiguration().getDataSource().getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("ALTER TABLE \"" + table + "\" DISABLE TRIGGER USER");
                assertThat(st.executeUpdate(sql)).isEqualTo(1);
                st.execute("ALTER TABLE \"" + table + "\" ENABLE TRIGGER USER");
            }
            c.commit();
        }
    }

    long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    /** Posted balance (debit − credit) of an account, for one customer when {@code partner} is given. */
    BigDecimal balance(String account, String partner) {
        return jdbc.sql("SELECT COALESCE(SUM(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l JOIN"
                + " \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE e.\"organizationId\" = ? AND e.status::text IN"
                + " ('posted', 'reversed') AND l.\"accountId\" = ? AND (?::text IS NULL OR l.\"partnerId\" = ?)")
                .params(demoOrg, account, partner, partner).query(BigDecimal.class).single();
    }
}
