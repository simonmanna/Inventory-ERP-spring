package com.inventoryerp.qbmigration;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.security.Permissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** ADR-S110: the lists of a QuickBooks Desktop company — check, decisions, links, starting again, tenancy, permissions. */
class QuickbooksImportIT extends ApiTestSupport {

    static final String BASE = "/quickbooks/lists";
    final String sfx = UUID.randomUUID().toString().substring(0, 8);

    static Map<String, Object> row(String name, Object... kv) {
        Map<String, Object> m = new HashMap<>(Map.of("name", name));
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    JsonNode check(String kind, Map<String, Object> row) {
        return ok(200, "POST", BASE + "/check", Map.of("kind", kind, "rows", List.of(row)));
    }

    String run() {
        return keyed(BASE + "/runs", Map.of("fileNames", "lists.iif"), adminToken).body().get("id").asString();
    }

    Res keyed(String path, Object body, String token) {
        return call("POST", path, body, Map.of("Authorization", "Bearer " + token, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    Res rows(String run, String kind, List<Map<String, Object>> rows) {
        return keyed(BASE + "/runs/" + run + "/rows", Map.of("kind", kind, "rows", rows), adminToken);
    }

    JsonNode done(String run, String kind, List<Map<String, Object>> rows) {
        Res r = rows(run, kind, rows);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
        return r.body();
    }

    long count(String table, String name) {
        return jdbc.sql("SELECT count(*) FROM \"" + table + "\" WHERE \"organizationId\" = ? AND name = ?")
                .params(demoOrg, name).query(Long.class).single();
    }

    @Test
    @DisplayName("accounts: receivables are matched, others created in the right category; the same list twice does nothing")
    void accounts() {
        JsonNode ar = check("account", row("Accounts Receivable", "type", "AR"));
        JsonNode arRow = ar.get("rows").get(0);
        assertThat(arRow.get("mustMatch").asBoolean()).isTrue();
        assertThat(arRow.get("suggestion").get("categoryKey").asString()).isEqualTo("receivable");
        assertThat(ar.get("targets").size()).isPositive();
        assertThat(ar.get("categories").size()).isPositive();
        String arId = arRow.get("suggestion").get("id").asString();
        assertThat(check("account", row("Estimates", "type", "NONPOSTING")).get("rows").get(0).get("status").asString())
                .isEqualTo("blocked");

        String name = "Utilities " + sfx + ":Water";
        JsonNode exp = check("account", row(name, "type", "EXP", "number", "Q" + sfx)).get("rows").get(0);
        assertThat(exp.get("status").asString()).isEqualTo("new");
        assertThat(exp.get("code").asString()).isEqualTo("Q" + sfx);
        assertThat(exp.get("categoryKey").asString()).isEqualTo("operating_expense");
        assertThat(count("Account", name)).as("a check writes nothing").isZero();

        String run = run();
        String receivable = "Receivable " + sfx;
        List<Map<String, Object>> list = List.of(row(receivable, "type", "AR", "action", "match", "targetId", arId),
                row(name, "type", "EXP", "action", "create", "code", "Q" + sfx, "description", "Water bills"),
                row("Card " + sfx, "type", "CCARD", "action", "create"),
                row("Not wanted " + sfx, "type", "EXP", "action", "skip"));
        JsonNode r = done(run, "account", list);
        assertThat(r.get("created").asInt()).isEqualTo(2);
        assertThat(r.get("matched").asInt()).isEqualTo(1);
        assertThat(r.get("skipped").asInt()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT c.key FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                + " a.\"organizationId\" = ? AND a.code = ?").params(demoOrg, "Q" + sfx).query(String.class).single())
                .isEqualTo("operating_expense");
        assertThat(jdbc.sql("SELECT code FROM \"Account\" WHERE \"organizationId\" = ? AND name = ?")
                .params(demoOrg, "Card " + sfx).query(String.class).single()).matches("QB-\\d{4}");

        JsonNode again = done(run(), "account", list);
        assertThat(again.get("created").asInt()).isZero();
        assertThat(again.get("alreadyDone").asInt()).isEqualTo(3);
        assertThat(count("Account", name)).isEqualTo(1);
        assertThat(check("account", row(name.toUpperCase(), "type", "EXP")).get("rows").get(0).get("status").asString())
                .isEqualTo("linked");
    }

    @Test
    @DisplayName("accounts: a second receivables account, a match of another kind and a used code are refused, and nothing of the call stays")
    void accountsRefused() {
        String run = run();
        String good = "Good " + sfx;
        Map<String, Object> first = row(good, "type", "EXP", "action", "create");
        Res ar = rows(run, "account", List.of(first, row("AR 2", "type", "AR", "action", "create")));
        assertThat(ar.status()).isEqualTo(400);
        assertThat(ar.body().get("message").asString()).startsWith("AR 2: Match this account");
        assertThat(count("Account", good)).as("all or nothing").isZero();

        String arId = check("account", row("X " + sfx, "type", "AR")).get("rows").get(0).get("suggestion").get("id")
                .asString();
        assertThat(rows(run, "account", List.of(row("Fuel " + sfx, "type", "EXP", "action", "match", "targetId", arId)))
                .status()).isEqualTo(400);
        assertThat(rows(run, "account", List.of(row("Fuel " + sfx, "type", "EXP", "action", "create", "categoryKey",
                "bank"))).status()).isEqualTo(400);
        assertThat(rows(run, "account", List.of(row("Fuel " + sfx, "type", "EXP", "action", "create", "code", "1300")))
                .status()).isEqualTo(409);
    }

    @Test
    @DisplayName("customers and vendors: a job stands for its customer, one name in both lists stays two records")
    void partners() {
        String run = run();
        String name = "Kato Traders " + sfx;
        List<Map<String, Object>> list = List.of(
                row(name, "email", "bad; kato@example.test", "phone", "0700 111222", "altPhone", "0700 333444",
                        "contact", "Mary K", "address", List.of(name, "Plot 1", "Kampala"), "action", "create"),
                row(name + ":Roof", "action", "create"));
        JsonNode r = done(run, "customer", list);
        assertThat(r.get("created").asInt()).isEqualTo(1);
        assertThat(r.get("matched").asInt()).isEqualTo(1);
        assertThat(done(run, "vendor", List.of(row(name, "action", "create", "inactive", true))).get("created").asInt())
                .isEqualTo(1);

        Map<String, Object> customer = jdbc.sql("SELECT id, email, code, status::text AS status FROM \"Partner\" WHERE"
                + " \"organizationId\" = ? AND name = ? AND \"isCustomer\"").params(demoOrg, name).query().singleRow();
        assertThat(customer.get("email")).isEqualTo("kato@example.test");
        assertThat((String) customer.get("code")).matches("QBC-\\d{5}");
        assertThat(customer.get("status")).isEqualTo("active");
        JsonNode p = ok(200, "GET", "/partners/" + customer.get("id"), null);
        assertThat(p.get("addresses").get(0).get("line1").asString()).isEqualTo("Plot 1");
        assertThat(p.get("addresses").get(0).get("line2").asString()).isEqualTo("Kampala");
        assertThat(p.get("contacts").get(0).get("firstName").asString()).isEqualTo("Mary K");
        assertThat(p.get("contacts").get(0).get("phone").asString()).isEqualTo("0700 333444");
        assertThat(jdbc.sql("SELECT status::text FROM \"Partner\" WHERE \"organizationId\" = ? AND name = ? AND"
                + " \"isSupplier\" AND NOT \"isCustomer\"").params(demoOrg, name).query(String.class).single())
                .isEqualTo("inactive");

        // the customer was known before QuickBooks: it is proposed, and stays one record
        String known = "Known " + sfx;
        String knownId = ok(201, "POST", "/partners", Map.of("code", "KN-" + sfx, "name", known, "isCustomer", true))
                .get("id").asString();
        assertThat(check("customer", row(known.toUpperCase())).get("rows").get(0).get("suggestion").get("id").asString())
                .isEqualTo(knownId);
        assertThat(check("vendor", row(known)).get("rows").get(0).get("suggestion").isNull()).isTrue();
    }

    @Test
    @DisplayName("items: types become product types, a percentage is no price, groups and taxes are not products")
    void items() {
        String run = run();
        String beer = "Drinks:Beer " + sfx;
        JsonNode pct = check("item", row("Fee " + sfx, "type", "SERV", "price", "5%")).get("rows").get(0);
        assertThat(pct.get("notes").get(0).asString()).isEqualTo("Price 5% is left out");
        assertThat(check("item", row("VAT", "type", "COMPTAX")).get("rows").get(0).get("status").asString())
                .isEqualTo("blocked");
        assertThat(rows(run, "item", List.of(row("Set", "type", "GRP", "action", "create"))).status()).isEqualTo(400);

        List<Map<String, Object>> list = new ArrayList<>(List.of(
                row(beer, "type", "INVENTORY", "description", "Bottle", "price", "5,000.50", "cost", "3000",
                        "reorderPoint", "12", "action", "create"),
                row("Fee " + sfx, "type", "SERV", "price", "5%", "action", "create")));
        String longName = "L".repeat(70) + sfx;
        list.add(row(longName, "type", "PART", "action", "create"));
        assertThat(done(run, "item", list).get("created").asInt()).isEqualTo(3);
        Map<String, Object> p = jdbc.sql("SELECT name, \"productType\"::text AS type, \"salesPrice\", \"costPrice\","
                + " \"trackInventory\" FROM \"Product\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, beer)
                .query().singleRow();
        assertThat(p.get("name")).isEqualTo("Beer " + sfx);
        assertThat(p.get("type")).isEqualTo("stockable");
        assertThat((java.math.BigDecimal) p.get("salesPrice")).isEqualByComparingTo("5000.50");
        assertThat(p.get("trackInventory")).isEqualTo(true);
        assertThat(jdbc.sql("SELECT code FROM \"Product\" WHERE \"organizationId\" = ? AND name = ?")
                .params(demoOrg, longName).query(String.class).single()).matches("QBI-\\d{5}");

        // a deleted product does not count as imported, and its code stays taken
        String id = jdbc.sql("SELECT id FROM \"Product\" WHERE \"organizationId\" = ? AND code = ?").params(demoOrg, beer)
                .query(String.class).single();
        jdbc.sql("UPDATE \"Product\" SET \"deletedAt\" = now() WHERE id = ?").param(id).update();
        assertThat(check("item", row(beer, "type", "INVENTORY")).get("rows").get(0).get("status").asString())
                .isEqualTo("new");
        assertThat(rows(run, "item", List.of(row(beer, "type", "INVENTORY", "action", "create"))).status()).isEqualTo(409);
    }

    @Test
    @DisplayName("another company sees nothing; a match to its record is refused; permissions and the key are needed")
    void tenancyAndAccess() {
        String run = run();
        String name = "Tenancy " + sfx;
        done(run, "customer", List.of(row(name, "action", "create")));
        JsonNode runs = ok(200, "GET", BASE + "/runs", null);
        assertThat(runs.findValuesAsString("id")).contains(run);
        assertThat(call("GET", BASE + "/runs", null, otherToken).body().size()).isZero();
        Res check = call("POST", BASE + "/check", Map.of("kind", "customer", "rows", List.of(row(name))), otherToken);
        assertThat(check.body().get("rows").get(0).get("status").asString()).isEqualTo("new");
        assertThat(check.body().get("rows").get(0).get("suggestion").isNull()).isTrue();
        assertThat(keyed(BASE + "/runs/" + run + "/rows", Map.of("kind", "customer", "rows",
                List.of(row(name, "action", "create"))), otherToken).status()).isEqualTo(404);
        String foreign = jdbc.sql("SELECT id FROM \"Partner\" WHERE \"organizationId\" = ? AND name = ?")
                .params(demoOrg, name).query(String.class).single();
        String otherRun = keyed(BASE + "/runs", Map.of("fileNames", "a.iif"), otherToken).body().get("id").asString();
        assertThat(keyed(BASE + "/runs/" + otherRun + "/rows", Map.of("kind", "customer", "rows",
                List.of(row(name, "action", "match", "targetId", foreign))), otherToken).status()).isEqualTo(400);

        assertThat(call("POST", BASE + "/runs", Map.of("fileNames", "a.iif"), Map.of("Authorization", "Bearer " + adminToken))
                .status()).as("no Idempotency-Key").isEqualTo(400);
        String none = userWith(Permissions.PARTNER__CREATE);
        assertThat(call("GET", BASE + "/runs", null, none).status()).isEqualTo(403);
        String accountsOnly = userWith(Permissions.ACCOUNT__CREATE);
        assertThat(call("POST", BASE + "/check", Map.of("kind", "customer", "rows", List.of(row("A"))), accountsOnly)
                .status()).isEqualTo(403);
        assertThat(call("POST", BASE + "/check", Map.of("kind", "account", "rows", List.of(row("A", "type", "EXP"))),
                accountsOnly).status()).isEqualTo(200);
    }

    String userWith(String permission) {
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\") VALUES"
                + " (?, ?, ?, false, ?, now())").params(role, demoOrg, "QB " + role, new String[] {permission}).update();
        String email = "qb-" + role.substring(0, 8) + "@demo.test";
        createUser(demoOrg, email, "Qb@123456", role);
        return login("DEMO", email, "Qb@123456");
    }
}
