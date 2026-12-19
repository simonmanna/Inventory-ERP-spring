package com.inventoryerp.fixedasset;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Fixed assets on Testcontainers Postgres (ENABLE_ASSETS on in the test profile): categories, the register,
 * depreciation runs with GL posting, the lifecycle sub-records, dashboards, validation, tenant isolation and the
 * 401/403 matrix (68 routes).
 */
class FixedAssetIT extends ApiTestSupport {

    String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    JsonNode category(String method) {
        return ok(201, "POST", "/asset-categories", Map.of("name", "Cat " + suffix(), "depreciationMethod", method));
    }

    JsonNode asset(Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Laptop " + suffix()));
        body.putAll(extra);
        return ok(201, "POST", "/fixed-assets", body);
    }

    /**
     * ADR-S103: only an asset on the books is depreciated; its acquisition capitalises it, and the month of {@code date}
     * is its first month of service (charged in full).
     */
    void acquire(String id, String date) {
        ok(201, "POST", "/fixed-assets/" + id + "/acquisition", Map.of("vendor", "FA IT", "acquisitionDate", date));
    }

    @Test
    @DisplayName("categories: CRUD with parent and _count, root tree, delete refused while assets exist")
    void categories() {
        JsonNode parent = category("straight_line");
        String pid = parent.get("id").asString();
        assertThat(parent.get("_count").get("assets").asLong()).isZero();
        assertThat(parent.get("parent").isNull()).isTrue();
        JsonNode child = ok(201, "POST", "/asset-categories", Map.of("name", "Child " + suffix(), "parentId", pid));
        assertThat(child.get("parent").get("id").asString()).isEqualTo(pid);
        asset(Map.of("categoryId", child.get("id").asString()));

        JsonNode tree = ok(200, "GET", "/asset-categories/all", null);
        JsonNode root = null;
        for (JsonNode r : tree) {
            if (r.get("id").asString().equals(pid)) {
                root = r;
            }
        }
        assertThat(root).isNotNull();
        assertThat(root.get("children")).hasSize(1);
        assertThat(root.get("children").get(0).get("_count").get("assets").asLong()).isEqualTo(1);

        Res refused = as("DELETE", "/asset-categories/" + child.get("id").asString(), null);
        assertThat(refused.status()).isEqualTo(404);
        assertThat(refused.body().get("message").asString()).isEqualTo("Cannot delete category with 1 assigned assets");
        JsonNode renamed = ok(200, "PATCH", "/asset-categories/" + pid, Map.of("name", "Renamed " + suffix()));
        assertThat(renamed.get("name").asString()).startsWith("Renamed");
        assertThat(as("DELETE", "/asset-categories/" + pid, null).status()).isEqualTo(204);
        Res gone = as("GET", "/asset-categories/" + pid, null);
        assertThat(gone.body().get("message").asString()).isEqualTo("AssetCategory " + pid + " not found");
        assertThat(ok(200, "GET", "/asset-categories?pageSize=5", null).get("meta").get("pageSize").asInt())
                .isEqualTo(5);
    }

    @Test
    @DisplayName("register: sequence code, value default, filters, lookups, detail includes, delete / restore")
    void register() {
        String barcode = "BC-" + suffix();
        JsonNode a = asset(Map.of("purchaseCost", 1500, "barcode", barcode, "location", "Front Office"));
        String id = a.get("id").asString();
        String code = a.get("assetCode").asString();
        assertThat(code).startsWith("AST-");
        assertThat(a.get("currentValue").asString()).isEqualTo("1500");
        assertThat(a.get("status").asString()).isEqualTo("active");
        assertThat(a.get("usefulLife").asInt()).isEqualTo(60);
        assertThat(a.get("category").isNull()).isTrue();

        assertThat(ok(200, "GET", "/fixed-assets/by-code/" + code, null).get("id").asString()).isEqualTo(id);
        assertThat(ok(200, "GET", "/fixed-assets/by-barcode/" + barcode, null).get("id").asString()).isEqualTo(id);
        assertThat(as("GET", "/fixed-assets/by-barcode/nope", null).body().get("message").asString())
                .isEqualTo("Asset with barcode nope not found");
        assertThat(ok(200, "GET", "/fixed-assets/search?q=" + barcode.toLowerCase(), null)).hasSize(1);
        JsonNode list = ok(200, "GET", "/fixed-assets?location=front&search=" + barcode, null);
        assertThat(list.get("meta").get("total").asLong()).isEqualTo(1);
        assertThat(as("GET", "/fixed-assets?status=broken", null).status()).isEqualTo(400);

        JsonNode one = ok(200, "GET", "/fixed-assets/" + id, null);
        for (String k : List.of("category", "acquisition", "assignments", "transfers", "depreciations",
                "maintenanceLogs", "repairs", "warranties", "insurance", "inspections", "disposals", "revaluations",
                "checkInOuts", "documents")) {
            assertThat(one.has(k)).as(k).isTrue();
        }
        assertThat(ok(200, "PATCH", "/fixed-assets/" + id, Map.of("notes", "spare")).get("notes").asString())
                .isEqualTo("spare");
        Res bad = as("POST", "/fixed-assets", Map.of("name", ""));
        assertThat(bad.status()).isEqualTo(400);

        assertThat(as("DELETE", "/fixed-assets/" + id, null).status()).isEqualTo(204);
        assertThat(as("GET", "/fixed-assets/" + id, null).status()).isEqualTo(404);
        // ADR-S103: restore brings a deleted asset back (Nest matched live rows only, so it always answered 404); a live
        // asset has nothing to restore.
        assertThat(ok(200, "PATCH", "/fixed-assets/" + id + "/restore", null).get("id").asString()).isEqualTo(id);
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("assetCode").asString()).isEqualTo(code);
        assertThat(as("PATCH", "/fixed-assets/" + id + "/restore", null).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("depreciation: straight line, idempotent per period, GL posting Dr expense / Cr accumulated")
    void depreciation() {
        String cat = category("straight_line").get("id").asString();
        String id = asset(Map.of("purchaseCost", 1200, "salvageValue", 0, "usefulLife", 12, "categoryId", cat))
                .get("id").asString();
        String base = "/fixed-assets/" + id + "/depreciation";
        // Register-only (no acquisition): nothing to depreciate.
        assertThat(ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id))).isEmpty();
        acquire(id, "2026-01-10");
        JsonNode run = ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id));
        assertThat(run).hasSize(1);
        assertThat(run.get(0).get("depreciationAmount").asString()).isEqualTo("100");
        assertThat(run.get(0).get("bookValue").asString()).isEqualTo("1100");
        assertThat(run.get(0).get("isPosted").asBoolean()).isFalse();
        // ADR-S103: a draft is not on the books; the register value follows the ledger (posted months).
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("currentValue").asString()).isEqualTo("1200");
        // Running the month again refreshes its draft: still one entry.
        JsonNode rerun = ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id));
        assertThat(rerun).hasSize(1);
        assertThat(rerun.get(0).get("id").asString()).isEqualTo(run.get(0).get("id").asString());

        // Posting through February posts the January draft first, then February.
        JsonNode second = ok(201, "POST", base + "/run", Map.of("period", "2026-02", "assetId", id,
                "postEntries", true));
        assertThat(second).hasSize(2);
        assertThat(second.get(0).get("id").asString()).isEqualTo(run.get(0).get("id").asString());
        assertThat(second.get(1).get("accumulatedDepr").asString()).isEqualTo("200");
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("currentValue").asString()).isEqualTo("1000");
        assertThat(ok(201, "POST", base + "/run", Map.of("period", "2026-02", "assetId", id, "postEntries", true)))
                .isEmpty();
        String depId = second.get(1).get("id").asString();
        Map<String, Object> posted = jdbc.sql("SELECT \"isPosted\", \"journalEntryId\" FROM \"AssetDepreciation\""
                + " WHERE id = ?").param(depId).query().singleRow();
        assertThat(posted.get("isPosted")).isEqualTo(true);
        String je = (String) posted.get("journalEntryId");
        List<Map<String, Object>> lines = jdbc.sql("SELECT a.code, l.debit, l.credit FROM \"JournalLine\" l JOIN"
                + " \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"journalEntryId\" = ? ORDER BY l.debit DESC")
                .param(je).query().listOfRows();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).get("code")).isEqualTo("5600");
        assertThat(((BigDecimal) lines.get(0).get("debit"))).isEqualByComparingTo("100");
        assertThat(lines.get(1).get("code")).isEqualTo("1490");
        assertThat(((BigDecimal) lines.get(1).get("credit"))).isEqualByComparingTo("100");

        JsonNode again = ok(201, "POST", base + "/" + depId + "/post", null);
        assertThat(again.get("journalEntryId").asString()).isEqualTo(je);
        String firstId = run.get(0).get("id").asString();
        JsonNode manual = ok(201, "POST", base + "/" + firstId + "/post", null);
        assertThat(manual.get("isPosted").asBoolean()).isTrue();
        assertThat(ok(200, "GET", base, null)).hasSize(2);
        JsonNode byPeriod = ok(200, "GET", base + "/period/2026-02", null);
        assertThat(byPeriod.toString()).contains(depId);
        assertThat(as("POST", base + "/" + UUID.randomUUID() + "/post", null).status()).isEqualTo(404);
        assertThat(as("POST", base + "/run", Map.of()).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("[R14] units of production needs total units and the month's usage; no straight-line fallback")
    void unitsOfProduction() {
        String cat = category("units_of_production").get("id").asString();
        String id = asset(Map.of("purchaseCost", 1100, "salvageValue", 100, "usefulLife", 12, "categoryId", cat))
                .get("id").asString();
        String base = "/fixed-assets/" + id + "/depreciation";
        acquire(id, "2026-01-10");
        // No total units: skipped (straight line would have charged 1000 / 12).
        assertThat(ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id))).isEmpty();
        assertThat(as("PATCH", "/fixed-assets/" + id, Map.of("totalUnits", 0)).status()).isEqualTo(400);
        assertThat(ok(200, "PATCH", "/fixed-assets/" + id, Map.of("totalUnits", 10000)).get("totalUnits").asString())
                .isEqualTo("10000");
        // Total known but no usage for the month: still skipped.
        assertThat(ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id))).isEmpty();
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("currentValue").asString()).isEqualTo("1100");

        assertThat(ok(201, "POST", base + "/usage", Map.of("period", "2026-01", "units", 1200)).get("units")
                .asString()).isEqualTo("1200");
        JsonNode corrected = ok(201, "POST", base + "/usage", Map.of("period", "2026-01", "units", 1500,
                "notes", "meter reading"));
        assertThat(corrected.get("units").asString()).isEqualTo("1500");
        JsonNode run = ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id));
        assertThat(run).hasSize(1);
        // (1100 − 100) × 1500 / 10000 = 150
        assertThat(run.get(0).get("depreciationAmount").asString()).isEqualTo("150");
        assertThat(run.get(0).get("method").asString()).isEqualTo("units_of_production");
        // A draft month's usage can still be corrected; once the month is posted it is fixed.
        ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id, "postEntries", true));
        Res late = as("POST", base + "/usage", Map.of("period", "2026-01", "units", 10));
        assertThat(late.status()).isEqualTo(400);
        assertThat(late.body().get("message").asString())
                .isEqualTo("Depreciation for 2026-01 is already recorded; its usage can no longer change");

        // More units than remain: the charge stops at the residual value.
        ok(201, "POST", base + "/usage", Map.of("period", "2026-02", "units", 20000));
        JsonNode capped = ok(201, "POST", base + "/run", Map.of("period", "2026-02", "assetId", id));
        assertThat(capped).hasSize(1);
        assertThat(capped.get(0).get("depreciationAmount").asString()).isEqualTo("850");
        assertThat(capped.get(0).get("bookValue").asString()).isEqualTo("100");
        assertThat(ok(200, "GET", base + "/usage", null)).hasSize(2);
        assertThat(as("POST", base + "/usage", Map.of("period", "2026-3", "units", 1)).status()).isEqualTo(400);
        assertThat(as("POST", base + "/usage", Map.of("period", "2026-03", "units", -1)).status()).isEqualTo(400);
        assertThat(as("POST", "/fixed-assets/" + UUID.randomUUID() + "/depreciation/usage", Map.of("period",
                "2026-03", "units", 1)).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("[R14] declining balance uses the category factor (default 2); double declining stays 2x")
    void decliningFactor() {
        assertThat(category("declining_balance").get("decliningFactor").asString()).isEqualTo("2");
        String cat = ok(201, "POST", "/asset-categories", Map.of("name", "DB15 " + suffix(), "depreciationMethod",
                "declining_balance", "decliningFactor", 1.5)).get("id").asString();
        assertThat(as("POST", "/asset-categories", Map.of("name", "Bad " + suffix(), "decliningFactor", 0)).status())
                .isEqualTo(400);
        assertThat(as("PATCH", "/asset-categories/" + cat, "{\"decliningFactor\":null}").status()).isEqualTo(400);
        String id = asset(Map.of("purchaseCost", 1200, "salvageValue", 0, "usefulLife", 60, "categoryId", cat))
                .get("id").asString();
        acquire(id, "2026-01-10");
        JsonNode run = ok(201, "POST", "/fixed-assets/" + id + "/depreciation/run", Map.of("period", "2026-01",
                "assetId", id));
        // 1.5 / 5 years = 30 % a year: 1200 × 0.3 / 12 = 30 (the old fixed 2× charged 40).
        assertThat(run.get(0).get("depreciationAmount").asString()).isEqualTo("30");

        String ddb = ok(201, "POST", "/asset-categories", Map.of("name", "DDB " + suffix(), "depreciationMethod",
                "double_declining", "decliningFactor", 1.5)).get("id").asString();
        String other = asset(Map.of("purchaseCost", 1200, "salvageValue", 0, "usefulLife", 60, "categoryId", ddb))
                .get("id").asString();
        acquire(other, "2026-01-10");
        JsonNode dd = ok(201, "POST", "/fixed-assets/" + other + "/depreciation/run", Map.of("period", "2026-01",
                "assetId", other));
        assertThat(dd.get(0).get("depreciationAmount").asString()).isEqualTo("40");
    }

    @Test
    @DisplayName("[R14] a failed GL post rolls the asset back (no entry, book value unchanged); a later run works")
    void failedPostRollsBack() {
        // ADR-S103: a closed period no longer fails the post (the entry is dated today), so an inactive expense account
        // makes it fail: a copy of the depreciation expense account, named by the category, then deactivated.
        String expense = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Account\" (id, \"organizationId\", code, name, \"categoryId\", \"normalBalance\","
                + " \"reportSection\", \"updatedAt\") SELECT ?, \"organizationId\", ?, 'R14 depreciation', \"categoryId\","
                + " \"normalBalance\", \"reportSection\", now() FROM \"Account\" WHERE id = (SELECT \"accountId\" FROM"
                + " \"AccountMapping\" WHERE \"organizationId\" = ? AND key = 'depreciation_expense' AND \"deletedAt\" IS"
                + " NULL)").params(expense, "56" + suffix().substring(0, 5), demoOrg).update();
        String cat = ok(201, "POST", "/asset-categories", Map.of("name", "R14 " + suffix(), "depreciationMethod",
                "straight_line", "depreciationExpenseAccountId", expense)).get("id").asString();
        String id = asset(Map.of("purchaseCost", 1200, "salvageValue", 0, "usefulLife", 12, "categoryId", cat))
                .get("id").asString();
        acquire(id, "2026-01-10");
        String base = "/fixed-assets/" + id + "/depreciation";
        ok(200, "PATCH", "/accounts/" + expense, Map.of("isActive", false));
        JsonNode run = ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id, "postEntries", true));
        assertThat(run).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM \"AssetDepreciation\" WHERE \"assetId\" = ?").param(id)
                .query(Long.class).single()).isZero();
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("currentValue").asString()).isEqualTo("1200");

        ok(200, "PATCH", "/accounts/" + expense, Map.of("isActive", true));
        JsonNode posted = ok(201, "POST", base + "/run", Map.of("period", "2026-01", "assetId", id,
                "postEntries", true));
        assertThat(posted).hasSize(1);
        assertThat(posted.get(0).get("isPosted").asBoolean()).isTrue();
        assertThat(posted.get(0).get("journalEntryId").isNull()).isFalse();
        assertThat(ok(200, "GET", "/fixed-assets/" + id, null).get("currentValue").asString()).isEqualTo("1100");
    }

    @Test
    @DisplayName("lifecycle: maintenance, repair, assignment, check-in/out, warranty, insurance, transfer, revaluation,"
            + " acquisition, disposal")
    void lifecycle() {
        String id = asset(Map.of("purchaseCost", 800, "location", "Store")).get("id").asString();
        String p = "/fixed-assets/" + id;

        JsonNode m = ok(201, "POST", p + "/maintenance", Map.of("title", "Service", "maintenanceType", "preventive"));
        assertThat(m.get("status").asString()).isEqualTo("scheduled");
        assertThat(ok(200, "GET", p, null).get("status").asString()).isEqualTo("under_maintenance");
        ok(200, "PATCH", p + "/maintenance/" + m.get("id").asString(), Map.of("status", "completed"));
        assertThat(ok(200, "GET", p, null).get("status").asString()).isEqualTo("active");

        JsonNode r = ok(201, "POST", p + "/repairs", Map.of("breakdownDate", "2026-03-01"));
        assertThat(ok(200, "GET", p, null).get("status").asString()).isEqualTo("in_repair");
        ok(200, "PATCH", p + "/repairs/" + r.get("id").asString(), Map.of("status", "completed"));
        assertThat(ok(200, "GET", p, null).get("status").asString()).isEqualTo("active");

        JsonNode asg = ok(201, "POST", p + "/assignments", Map.of("assignedToId", "emp-1", "assignedToType",
                "employee"));
        assertThat(ok(200, "GET", p, null).get("assignedToType").asString()).isEqualTo("employee");
        JsonNode returned = ok(200, "PATCH", p + "/assignments/" + asg.get("id").asString()
                + "/return?condition=good", null);
        assertThat(returned.get("conditionAfter").asString()).isEqualTo("good");
        JsonNode co = ok(201, "POST", p + "/checkinout", Map.of("checkedOutTo", "Ann"));
        assertThat(co.get("status").asString()).isEqualTo("checked_out");
        assertThat(ok(200, "PATCH", p + "/checkinout/" + co.get("id").asString() + "/checkin", null)
                .get("status").asString()).isEqualTo("returned");

        String soon = java.time.LocalDate.now().plusDays(10).toString();
        ok(201, "POST", p + "/warranties", Map.of("warrantyStart", "2026-01-01", "warrantyEnd", soon));
        assertThat(ok(200, "GET", p + "/warranties/expiring?days=30", null).toString()).contains(id);
        JsonNode ins = ok(201, "POST", p + "/insurance", Map.of("policyNumber", "P-1", "premium", 50));
        assertThat(ok(200, "PATCH", p + "/insurance/" + ins.get("id").asString(), Map.of("company", "Acme"))
                .get("company").asString()).isEqualTo("Acme");
        ok(201, "POST", p + "/inspections", Map.of("isWorking", true));

        ok(201, "POST", p + "/transfers", Map.of("fromLocation", "Store", "toLocation", "Kitchen"));
        assertThat(ok(200, "GET", p, null).get("location").asString()).isEqualTo("Kitchen");
        // ADR-S103: only an asset on the books can be revalued.
        Res offBooks = as("POST", p + "/revaluations", Map.of("newValue", 700));
        assertThat(offBooks.status()).isEqualTo(400);

        assertThat(as("GET", p + "/acquisition", null).status()).isEqualTo(404);
        ok(201, "POST", p + "/acquisition", Map.of("vendor", "Dell", "freight", 20));
        // F8: capitalised freight is part of the cost.
        assertThat(ok(200, "GET", p, null).get("currentValue").asString()).isEqualTo("820");
        assertThat(ok(201, "POST", p + "/acquisition", Map.of("vendor", "HP")).get("freight").asString())
                .isEqualTo("20");
        assertThat(ok(200, "GET", p + "/acquisition", null).get("vendor").asString()).isEqualTo("HP");
        // Removing the acquisition reverses the capitalisation; recording it again puts the asset back on the books.
        assertThat(as("DELETE", p + "/acquisition", null).status()).isEqualTo(200);
        assertThat(ok(200, "GET", p, null).get("capitalised").asBoolean()).isFalse();
        ok(201, "POST", p + "/acquisition", Map.of("vendor", "HP", "freight", 20));
        ok(201, "POST", p + "/revaluations", Map.of("previousValue", 820, "newValue", 700));
        assertThat(ok(200, "GET", p, null).get("currentValue").asString()).isEqualTo("700");

        JsonNode d = ok(201, "POST", p + "/disposal", Map.of("disposalMethod", "sold", "disposalValue", 750));
        assertThat(d.get("bookValueAtDisposal").asString()).isEqualTo("700");
        assertThat(d.get("gainLoss").asString()).isEqualTo("50");
        JsonNode after = ok(200, "GET", p, null);
        assertThat(after.get("status").asString()).isEqualTo("disposed");
        assertThat(after.get("currentValue").asString()).isEqualTo("0");
        Res twice = as("POST", p + "/disposal", Map.of("disposalMethod", "sold"));
        assertThat(twice.body().get("message").asString()).isEqualTo("Asset " + id + " already disposed");
        assertThat(as("POST", p + "/disposal", Map.of()).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("ADR-S105: maintenance due today and a warranty ending today are still listed today, yesterday's are not")
    void dueTodayIsStillToCome() {
        String today = demoToday().toString();
        String yesterday = demoToday().minusDays(1).toString();
        String due = asset(Map.of("purchaseCost", 10)).get("id").asString();
        String over = asset(Map.of("purchaseCost", 10)).get("id").asString();
        for (String[] a : new String[][] {{due, today}, {over, yesterday}}) {
            ok(201, "POST", "/fixed-assets/" + a[0] + "/maintenance", Map.of("title", "Service", "maintenanceType",
                    "preventive", "nextMaintenanceDate", a[1]));
            ok(201, "POST", "/fixed-assets/" + a[0] + "/warranties", Map.of("warrantyStart", "2026-01-01",
                    "warrantyEnd", a[1]));
        }
        JsonNode upcoming = ok(200, "GET", "/fixed-assets-dashboard/upcoming", null);
        assertThat(upcoming.get("maintenanceDue").findValuesAsString("assetId")).contains(due).doesNotContain(over);
        assertThat(upcoming.get("warrantyExpiring").findValuesAsString("assetId")).contains(due).doesNotContain(over);
        assertThat(ok(200, "GET", "/fixed-assets/dashboard", null).get("warrantyExpiring").findValuesAsString("assetId"))
                .contains(due).doesNotContain(over);
        assertThat(ok(200, "GET", "/fixed-assets/" + due + "/warranties/expiring?days=1", null)
                .findValuesAsString("assetId")).contains(due).doesNotContain(over);
        // The list of jobs due includes the overdue ones.
        assertThat(ok(200, "GET", "/fixed-assets/" + due + "/maintenance/due", null).findValuesAsString("assetId"))
                .contains(due, over);
    }

    @Test
    @DisplayName("dashboards and reports")
    void dashboards() {
        asset(Map.of("purchaseCost", 100, "department", "Kitchen", "purchaseDate", "2025-01-15"));
        JsonNode summary = ok(200, "GET", "/fixed-assets-dashboard/summary", null);
        assertThat(summary.get("totalAssets").asLong()).isPositive();
        assertThat(summary.has("byCategory")).isTrue();
        JsonNode upcoming = ok(200, "GET", "/fixed-assets-dashboard/upcoming", null);
        assertThat(upcoming.get("recentAssets").size()).isPositive();
        assertThat(ok(200, "GET", "/fixed-assets-dashboard/reports/by-department", null).has("Kitchen")).isTrue();
        assertThat(ok(200, "GET", "/fixed-assets-dashboard/reports/by-status", null).has("active")).isTrue();
        assertThat(ok(200, "GET", "/fixed-assets-dashboard/reports/age-analysis", null).size()).isPositive();
        assertThat(ok(200, "GET", "/fixed-assets-dashboard/reports/unknown", null).size()).isZero();
        assertThat(ok(200, "GET", "/fixed-assets/dashboard", null).has("disposalCount")).isTrue();
    }

    @Test
    @DisplayName("tenant isolation and 401/403 matrix (68 routes)")
    void isolationAndAuth() {
        String id = asset(Map.of()).get("id").asString();
        assertThat(call("GET", "/fixed-assets/" + id, null, otherToken).status()).isIn(403, 404);
        assertThat(assertAuthorizationMatrix("com.inventoryerp.fixedasset")).isEqualTo(68);
    }
}
