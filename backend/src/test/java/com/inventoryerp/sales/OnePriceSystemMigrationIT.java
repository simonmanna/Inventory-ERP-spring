package com.inventoryerp.sales;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;

/**
 * V887.13 (ADR-S115, step 3) on a database of its own that stands at the version before it. It either takes over every
 * price of a default list or stops and changes nothing.
 */
class OnePriceSystemMigrationIT extends ApiTestSupport {

    private static final String BEFORE = "887.12";
    private static final String AFTER = "887.13";

    @Autowired
    private Flyway flyway;

    @Autowired
    private ObjectProvider<FlywayConnectionDetails> owner;

    private String template;
    private String database;
    private Connection db;

    @BeforeAll
    void databaseBeforeTheChange() throws SQLException {
        Assumptions.assumeTrue(owner.getIfAvailable() != null, "needs the test container's superuser");
        template = "price_before_" + UUID.randomUUID().toString().substring(0, 8);
        administer("CREATE DATABASE " + template);
        migrate(template, BEFORE);
    }

    @AfterAll
    void dropTemplate() throws SQLException {
        if (template != null) {
            administer("DROP DATABASE IF EXISTS " + template + " WITH (FORCE)");
        }
    }

    @BeforeEach
    void copy() throws SQLException {
        database = "price_case_" + UUID.randomUUID().toString().substring(0, 8);
        administer("CREATE DATABASE " + database + " TEMPLATE " + template);
        db = connect(database);
        run("INSERT INTO \"Currency\" (id, code, symbol, name, \"updatedAt\") VALUES ('usd', 'USD', '$', 'US Dollar', now())"
                + " ON CONFLICT (code) DO NOTHING");
        run("INSERT INTO \"Organization\" (id, code, name, \"updatedAt\") VALUES ('shop', 'SHOP', 'Shop', now()),"
                + " ('other', 'OTHER', 'Other', now())");
        run("INSERT INTO \"UnitOfMeasure\" (id, \"organizationId\", code, name, \"updatedAt\") VALUES"
                + " ('piece', 'shop', 'PC', 'Piece', now()), ('carton', 'shop', 'CTN', 'Carton', now())");
        run("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"uomId\", \"salesPrice\", \"updatedAt\") VALUES"
                + " ('cola', 'shop', 'COLA', 'Cola', 'piece', 0.75, now()), ('gin', 'shop', 'GIN', 'Gin', 'piece', 10, now())");
        run("INSERT INTO \"ProductUom\" (id, \"organizationId\", \"productId\", \"uomId\", factor, \"isSales\", \"salePrice\")"
                + " VALUES ('u1', 'shop', 'cola', 'carton', 12, true, 8.40), ('u2', 'shop', 'gin', 'carton', 12, true, 110)");
        run("INSERT INTO \"ProductVariant\" (id, \"organizationId\", \"productId\", name, \"updatedAt\") VALUES"
                + " ('small', 'shop', 'gin', '350 ml', now()), ('large', 'shop', 'gin', '1 L', now())");
        run("INSERT INTO \"Pricelist\" (id, \"organizationId\", code, name, \"isDefault\") VALUES"
                + " ('retail', 'shop', 'RETAIL', 'Retail prices', true), ('trade', 'shop', 'TRADE', 'Wholesale', false),"
                + " ('usual', 'other', 'RETAIL', 'Usual prices', true)");
        rule("r1", "retail", "cola", null, "12", "0.70");
    }

    @AfterEach
    void drop() throws SQLException {
        if (db != null) {
            db.close();
            administer("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    // ------------------------------------------------------------------ helpers

    private Connection connect(String name) throws SQLException {
        FlywayConnectionDetails o = owner.getObject();
        return DriverManager.getConnection(url(name), o.getUsername(), o.getPassword());
    }

    private String url(String name) {
        var m = Pattern.compile("(jdbc:postgresql://[^/]+/)[^?]+(.*)").matcher(owner.getObject().getJdbcUrl());
        assertThat(m.matches()).isTrue();
        return m.group(1) + name + m.group(2);
    }

    private void administer(String sql) throws SQLException {
        FlywayConnectionDetails o = owner.getObject();
        try (Connection c = DriverManager.getConnection(o.getJdbcUrl(), o.getUsername(), o.getPassword());
                var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private void migrate(String name, String target) {
        FlywayConnectionDetails o = owner.getObject();
        Flyway.configure().configuration(flyway.getConfiguration()).dataSource(url(name), o.getUsername(), o.getPassword())
                .target(target).load().migrate();
    }

    private void run(String sql, Object... params) throws SQLException {
        try (PreparedStatement s = db.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                s.setObject(i + 1, params[i]);
            }
            s.execute();
        }
    }

    private List<String> read(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (var s = db.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) {
                out.add(r.getString(1));
            }
        }
        return out;
    }

    /** A fixed price per piece from so many pieces on. */
    private void rule(String id, String list, String product, String variant, String from, String price)
            throws SQLException {
        run("INSERT INTO \"PricelistItem\" (id, \"organizationId\", \"pricelistId\", \"productId\", \"variantId\","
                + " \"minQuantity\", value) VALUES (?, 'shop', ?, ?, ?, ?, ?)", id, list, product, variant,
                new BigDecimal(from), new BigDecimal(price));
    }

    private void stops(String... words) throws SQLException {
        assertThatThrownBy(() -> migrate(database, AFTER)).hasStackTraceContaining("V887.13 stopped")
                .satisfies(e -> assertThat(messages(e)).contains(words));
        assertThat(read("SELECT id FROM \"PricelistItem\" WHERE id = 'r1'")).as("the rules are untouched").hasSize(1);
        assertThat(read("SELECT 1 FROM \"PricingPolicy\"")).as("no switch is on").isEmpty();
        assertThat(read("SELECT to_regclass('\"PriceList\"')::text")).as("the old tables are there").doesNotContainNull();
    }

    private static String messages(Throwable e) {
        StringBuilder b = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            b.append(t.getMessage()).append('\n');
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ cases

    @Test
    @DisplayName("copies of pack prices go, the company gets the switch, variants keep what they paid, rights move")
    void takesOver() throws SQLException {
        rule("r2", "retail", "gin", null, "12", "9.166667");
        rule("r3", "retail", "gin", "large", "12", "15");
        rule("t1", "trade", "cola", null, "0", "0.65");
        run("INSERT INTO \"PricingPolicy\" (\"organizationId\", precedence) VALUES ('other', '{agreement,crm_rule,price_list,"
                + "org_default}')");
        run("INSERT INTO \"Role\" (id, \"organizationId\", name, permissions, \"updatedAt\") VALUES ('seller', 'shop',"
                + " 'Seller', '{crm:pricing:read,crm:pricing:manage,price_list:read,price_list:manage}', now())");

        migrate(database, AFTER);

        assertThat(read("SELECT id FROM \"PricelistItem\"")).as("only the trade price is left").containsExactly("t1");
        assertThat(read("SELECT name FROM \"Pricelist\" WHERE \"isDefault\" AND \"organizationId\" = 'shop'"))
                .containsExactly("Retail prices");
        assertThat(read("SELECT \"organizationId\" FROM \"PricingPolicy\" WHERE \"packPricing\"")).containsExactly("shop");
        assertThat(read("SELECT \"variantId\" || ' ' || trim_scale(\"salePrice\") FROM \"ProductVariantUomPrice\""
                + " ORDER BY 1")).containsExactly("large 180", "small 110");
        assertThat(read("SELECT array_to_string(precedence, ',') FROM \"PricingPolicy\" WHERE \"organizationId\" = 'other'"))
                .containsExactly("agreement,org_default");
        assertThat(read("SELECT p FROM \"Role\", unnest(permissions) p WHERE id = 'seller' ORDER BY 1"))
                .containsExactly("price_list:read", "sales:pricing:read");
        assertThat(read("SELECT relname FROM pg_class WHERE relname IN ('PriceList', 'PriceListItem',"
                + " 'PriceListAssignment', 'CrmPriceRule')")).isEmpty();
        assertThatThrownBy(() -> rule("t2", "trade", "cola", null, "0", "0.60"))
                .hasMessageContaining("PricelistItem_same_rule_key");
    }

    @Test
    @DisplayName("it stops for a row in an old table")
    void oldTableInUse() throws SQLException {
        run("INSERT INTO \"PriceList\" (id, \"organizationId\", code, name) VALUES ('old', 'other', 'OLD', 'Old list')");
        stops("OTHER", "Old list");
    }

    @Test
    @DisplayName("it stops for a CRM price rule")
    void crmRuleInUse() throws SQLException {
        run("INSERT INTO \"CrmPriceRule\" (id, \"organizationId\", name, value) VALUES ('c', 'shop', 'Friends', 5)");
        stops("SHOP", "Friends");
    }

    @Test
    @DisplayName("it stops for a price on the default list that differs from the pack price")
    void anotherPrice() throws SQLException {
        rule("r2", "retail", "gin", null, "12", "9");
        stops("SHOP", "Retail prices", "GIN", "12");
    }

    @Test
    @DisplayName("it stops for a rule on the default list that is no pack at all")
    void noPack() throws SQLException {
        rule("r2", "retail", "gin", null, "6", "9.50");
        stops("SHOP", "GIN", "6");
    }

    @Test
    @DisplayName("it stops for a general percentage on the default list")
    void percentage() throws SQLException {
        run("INSERT INTO \"PricelistItem\" (id, \"organizationId\", \"pricelistId\", scope, compute, value) VALUES"
                + " ('p', 'shop', 'retail', 'all', 'discount', 5)");
        stops("SHOP", "all products");
    }

    @Test
    @DisplayName("it stops for the same rule twice on any list")
    void sameRuleTwice() throws SQLException {
        rule("t1", "trade", "cola", null, "0", "0.65");
        rule("t2", "trade", "cola", null, "0", "0.60");
        stops("SHOP", "Wholesale", "COLA");
    }
}
