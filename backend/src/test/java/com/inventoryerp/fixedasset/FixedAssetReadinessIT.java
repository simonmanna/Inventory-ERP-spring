package com.inventoryerp.fixedasset;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * ADR-S103 (fixed-asset readiness, 2026-12-08): the eleven defects the review reproduced (F1–F11) now hold the
 * other way round, and the owner's decisions D1–D4 (depreciation while idle, the month-end rule, cash or invoiced
 * disposal proceeds, revaluation by elimination) work end to end on the DEMO books. Each asset is put in service six
 * months ago, so every month asserted has ended.
 */
class FixedAssetReadinessIT extends AccountingFixtures {

    static final ZoneId ZONE = ZoneId.of("Africa/Kampala");

    /** The in-service month of the assets: six months ago. */
    static final YearMonth A = YearMonth.now(ZONE).minusMonths(6);

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** Day {@code day} of month A + {@code months}. */
    static LocalDate a(int months, int day) {
        return A.plusMonths(months).atDay(day);
    }

    String category(String method) {
        return ok(201, "POST", "/asset-categories", Map.of("name", "FAR " + sfx(), "depreciationMethod", method))
                .get("id").asString();
    }

    String asset(int cost, int lifeMonths) {
        return asset(cost, lifeMonths, Map.of());
    }

    String asset(int cost, int lifeMonths, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "FAR asset " + sfx(), "purchaseCost", cost,
                "salvageValue", 0, "usefulLife", lifeMonths, "categoryId", category("straight_line"), "purchaseDate",
                a(0, 10).toString()));
        body.putAll(extra);
        return ok(201, "POST", "/fixed-assets", body).get("id").asString();
    }

    void acquire(String id, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("vendor", "FAR", "acquisitionDate", a(0, 10).toString()));
        body.putAll(extra);
        ok(201, "POST", "/fixed-assets/" + id + "/acquisition", body);
    }

    JsonNode run(String id, YearMonth through, boolean post) {
        return ok(201, "POST", "/fixed-assets/" + id + "/depreciation/run", Map.of("period", through.toString(),
                "assetId", id, "postEntries", post));
    }

    JsonNode get(String id) {
        return ok(200, "GET", "/fixed-assets/" + id, null);
    }

    BigDecimal value(String id) {
        return new BigDecimal(get(id).get("currentValue").asString());
    }

    /** Every GL entry of the asset: acquisition / revaluation / disposal (source = asset), depreciation, reversals. */
    List<String> entries(String assetId) {
        return jdbc.sql("WITH base AS (SELECT e.id FROM \"JournalEntry\" e WHERE e.\"organizationId\" = ? AND"
                + " (e.\"sourceId\" = ? OR e.\"sourceId\" IN (SELECT id FROM \"AssetDepreciation\" WHERE \"assetId\" = ?)))"
                + " SELECT id FROM base UNION SELECT r.id FROM \"JournalEntry\" r WHERE r.\"reversalOfId\" IN"
                + " (SELECT id FROM base)").params(demoOrg, assetId, assetId).query(String.class).list();
    }

    BigDecimal net(String key, String assetId) {
        return netOn(mapped(demoOrg, key), assetId);
    }

    BigDecimal netOn(String accountId, String assetId) {
        List<String> ids = entries(assetId);
        return jdbc.sql("SELECT coalesce(sum(l.\"baseDebit\" - l.\"baseCredit\"), 0) FROM \"JournalLine\" l WHERE"
                + " l.\"journalEntryId\" = ANY(?::text[]) AND l.\"accountId\" = ?").params(ids.toArray(String[]::new),
                accountId).query(BigDecimal.class).single();
    }

    /** The asset's net book value in the general ledger (cost less accumulated depreciation). */
    BigDecimal glNbv(String id) {
        return net("fixed_asset_valuation", id).add(net("accumulated_depreciation", id));
    }

    String cashAccount() {
        return jdbc.sql("SELECT a.id FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE"
                + " a.\"organizationId\" = ? AND c.\"isCashEquivalent\" AND a.\"isPostable\" AND a.\"isActive\" AND"
                + " a.\"deletedAt\" IS NULL ORDER BY a.code LIMIT 1").param(demoOrg).query(String.class).single();
    }

    // ------------------------------------------------------------------ F1–F11

    @Test
    @DisplayName("[F1][D4] a revaluation survives the next depreciation run: register = GL, revalued amount spread")
    void revaluationSurvivesDepreciation() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        run(id, A.plusMonths(1), true);
        assertThat(value(id)).isEqualByComparingTo("1000");
        ok(201, "POST", "/fixed-assets/" + id + "/revaluations", Map.of("newValue", 1500, "revaluationDate",
                a(2, 15).toString(), "reason", "F1"));
        assertThat(value(id)).isEqualByComparingTo("1500");
        // 1 500 over the 10 months left: 150 a month
        JsonNode r = run(id, A.plusMonths(3), true);
        assertThat(r).hasSize(2);
        assertThat(new BigDecimal(r.get(0).get("depreciationAmount").asString())).isEqualByComparingTo("150");
        assertThat(value(id)).isEqualByComparingTo("1200");
        // elimination: cost 1 200 − 200 + 500 = 1 500; accumulated 200 − 200 + 300 = 300
        assertThat(net("fixed_asset_valuation", id)).isEqualByComparingTo("1500");
        assertThat(glNbv(id)).isEqualByComparingTo("1200");
        assertThat(net("asset_revaluation_surplus", id)).isEqualByComparingTo("-500");
    }

    @Test
    @DisplayName("[F2][D1] an asset under maintenance keeps depreciating")
    void maintenanceDoesNotStopDepreciation() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        ok(201, "POST", "/fixed-assets/" + id + "/maintenance", Map.of("title", "Service", "maintenanceType",
                "preventive", "scheduledDate", LocalDate.now(ZONE).plusMonths(1).toString()));
        assertThat(get(id).get("status").asString()).isEqualTo("under_maintenance");
        JsonNode r = run(id, A, true);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).get("isPosted").asBoolean()).isTrue();
        assertThat(value(id)).isEqualByComparingTo("1100");
        assertThat(get(id).get("status").asString()).isEqualTo("under_maintenance");
    }

    @Test
    @DisplayName("[F3] an asset already depreciated comes in through the go-live import and keeps its book value")
    void openingBalancesThroughTheImport() {
        // The old path: an uncapitalised asset is register-only, and a run leaves it alone.
        String registerOnly = asset(10000, 60, Map.of("currentValue", 4000));
        assertThat(run(registerOnly, A, true)).isEmpty();
        assertThat(value(registerOnly)).isEqualByComparingTo("4000");

        String cat = category("straight_line");
        Map<String, Object> file = importFile(cat, "F3 truck " + sfx(), 10000, 6000);
        JsonNode preview = ok(200, "POST", "/fixed-assets/import/preview", file);
        assertThat(preview.get("valid").asBoolean()).as(preview.toString()).isTrue();
        assertThat(preview.get("rows").get(0).get("monthsUsed").asInt()).isEqualTo(24);
        assertThat(preview.get("rows").get(0).get("bookValue").asString()).isEqualTo("4000");
        assertThat(preview.get("journal")).hasSize(3);
        Map<String, Object> body = new LinkedHashMap<>(file);
        body.put("previewToken", preview.get("previewToken").asString());
        body.put("approve", true);
        JsonNode imported = ok(201, "POST", "/fixed-assets/import", body);
        String id = imported.get("assets").get(0).get("id").asString();
        assertThat(value(id)).isEqualByComparingTo("4000");
        // 4 000 over the 36 months left, in the base currency's decimals (DEMO: UGX, none)
        JsonNode r = run(id, A, true);
        assertThat(r).hasSize(1);
        assertThat(new BigDecimal(r.get(0).get("depreciationAmount").asString())).isEqualByComparingTo("111");
        assertThat(value(id)).isEqualByComparingTo("3889");

        // A file is imported once; an import whose assets moved cannot be reversed.
        assertThat(as("POST", "/fixed-assets/import", body).body().get("message").asString())
                .isEqualTo("This file was already imported");
        Res moved = as("POST", "/fixed-assets/import/batches/" + imported.get("id").asString() + "/reverse", null);
        assertThat(moved.status()).as(moved.raw().body()).isEqualTo(400);
        assertThat(moved.body().get("message").asString()).contains("has moved since the import");
    }

    @Test
    @DisplayName("[F3] a go-live import is validated row by row and can be reversed while untouched")
    void importValidationAndReversal() {
        String cat = category("straight_line");
        Map<String, Object> bad = new LinkedHashMap<>(importFile(cat, "F3 bad " + sfx(), 1000, 1200));
        JsonNode invalid = ok(200, "POST", "/fixed-assets/import/preview", bad);
        assertThat(invalid.get("valid").asBoolean()).isFalse();
        assertThat(invalid.get("previewToken").isNull()).isTrue();
        assertThat(invalid.get("rows").get(0).get("errors").toString()).contains("below the salvage value");

        Map<String, Object> file = importFile(cat, "F3 desk " + sfx(), 800, 200);
        JsonNode preview = ok(200, "POST", "/fixed-assets/import/preview", file);
        Map<String, Object> body = new LinkedHashMap<>(file);
        body.put("previewToken", preview.get("previewToken").asString());
        body.put("approve", true);
        JsonNode imported = ok(201, "POST", "/fixed-assets/import", body);
        String id = imported.get("assets").get(0).get("id").asString();
        String je = imported.get("journalEntryId").asString();
        ok(201, "POST", "/fixed-assets/import/batches/" + imported.get("id").asString() + "/reverse", null);
        assertThat(as("GET", "/fixed-assets/" + id, null).status()).isEqualTo(404);
        assertThat(jdbc.sql("SELECT status::text FROM \"JournalEntry\" WHERE id = ?").param(je).query(String.class)
                .single()).isEqualTo("reversed");
        assertThat(ok(200, "GET", "/fixed-assets/import/batches", null).toString()).contains(imported.get("id")
                .asString());
    }

    Map<String, Object> importFile(String category, String name, int cost, int accumulated) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("category", category);
        row.put("cost", cost);
        row.put("accumulatedDepreciation", accumulated);
        row.put("inServiceDate", A.minusMonths(24).atDay(1).toString());
        row.put("usefulLife", 60);
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("openingDate", A.minusMonths(1).atEndOfMonth().toString());
        file.put("rows", List.of(row));
        return file;
    }

    @Test
    @DisplayName("[F4] the period is a YYYY-MM month and a month is charged once")
    void periodIsAMonthAndChargedOnce() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        Res bad = as("POST", "/fixed-assets/" + id + "/depreciation/run", Map.of("period", A + "-15", "assetId", id,
                "postEntries", true));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(run(id, A, true)).hasSize(1);
        assertThat(run(id, A, true)).isEmpty();
        assertThat(net("depreciation_expense", id)).isEqualByComparingTo("100");
        Res future = as("POST", "/fixed-assets/" + id + "/depreciation/run", Map.of("period",
                YearMonth.now(ZONE).plusMonths(1).toString(), "assetId", id, "postEntries", true));
        assertThat(future.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("[F5] disposing of an asset never capitalised posts nothing to the fixed-asset account")
    void disposalOfARegisterOnlyAsset() {
        String id = asset(1000, 12);
        ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped"));
        assertThat(get(id).get("status").asString()).isEqualTo("disposed");
        assertThat(entries(id)).isEmpty();
    }

    @Test
    @DisplayName("[F6] the acquisition of a disposed asset cannot be removed")
    void acquisitionOfADisposedAssetStays() {
        String id = asset(1000, 12);
        acquire(id, Map.of());
        ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped"));
        Res r = as("DELETE", "/fixed-assets/" + id + "/acquisition", null);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        assertThat(net("fixed_asset_valuation", id)).isEqualByComparingTo("0");
        assertThat(net("accumulated_depreciation", id)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("[F7] an asset on the books cannot be deleted")
    void capitalisedAssetCannotBeDeleted() {
        String id = asset(1000, 12);
        acquire(id, Map.of());
        Res r = as("DELETE", "/fixed-assets/" + id, null);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).contains("is on the books");
        assertThat(as("GET", "/fixed-assets/" + id, null).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("[F8] depreciation runs on the capitalised cost (freight included)")
    void depreciationUsesTheCapitalisedCost() {
        String id = asset(1200, 12);
        acquire(id, Map.of("freight", 120));
        assertThat(net("fixed_asset_valuation", id)).isEqualByComparingTo("1320");
        JsonNode r = run(id, A, true);
        assertThat(new BigDecimal(r.get(0).get("depreciationAmount").asString())).isEqualByComparingTo("110");
        assertThat(value(id)).isEqualByComparingTo("1210");
    }

    @Test
    @DisplayName("[F9] a disposed asset cannot be revalued")
    void disposedAssetCannotBeRevalued() {
        String id = asset(1000, 12);
        acquire(id, Map.of());
        ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped"));
        Res r = as("POST", "/fixed-assets/" + id + "/revaluations", Map.of("newValue", 500));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("message").asString()).isEqualTo("A disposed asset cannot be revalued");
        assertThat(net("asset_revaluation_surplus", id)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("[F10][D2] a disposal posts the depreciation due first, so register and GL agree on the loss")
    void disposalCatchesUpDepreciation() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        String draft = run(id, A, false).get(0).get("id").asString();
        // disposed in month A+2: months A and A+1 are charged (month-end rule), A+2 is not
        JsonNode d = ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped",
                "disposalDate", a(2, 5).toString()));
        assertThat(new BigDecimal(d.get("gainLoss").asString())).isEqualByComparingTo("-1000");
        assertThat(new BigDecimal(d.get("bookValueAtDisposal").asString())).isEqualByComparingTo("1000");
        assertThat(net("asset_gain_loss", id)).isEqualByComparingTo("1000");
        assertThat(net("fixed_asset_valuation", id)).isEqualByComparingTo("0");
        assertThat(net("accumulated_depreciation", id)).isEqualByComparingTo("0");
        // the draft of month A was posted by the disposal; posting it again changes nothing
        JsonNode again = ok(201, "POST", "/fixed-assets/" + id + "/depreciation/" + draft + "/post", null);
        assertThat(again.get("isPosted").asBoolean()).isTrue();
        assertThat(net("accumulated_depreciation", id)).isEqualByComparingTo("0");
        assertThat(net("asset_gain_loss", id)).isEqualByComparingTo("1000");
        assertThat(value(id)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("[F11] completing maintenance does not revive a disposed asset")
    void maintenanceDoesNotReviveADisposedAsset() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        JsonNode m = ok(201, "POST", "/fixed-assets/" + id + "/maintenance", Map.of("title", "Service"));
        ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped"));
        as("PATCH", "/fixed-assets/" + id + "/maintenance/" + m.get("id").asString(), Map.of("status", "completed"));
        assertThat(get(id).get("status").asString()).isEqualTo("disposed");
        assertThat(run(id, YearMonth.now(ZONE).minusMonths(1), true)).isEmpty();
        assertThat(value(id)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("cancelling the last open maintenance job or repair returns the asset to active; unknown statuses refused")
    void cancelledJobsFreeTheAsset() {
        String id = asset(1200, 12);
        String p = "/fixed-assets/" + id;
        JsonNode m = ok(201, "POST", p + "/maintenance", Map.of("title", "Service", "maintenanceType", "preventive"));
        assertThat(get(id).get("status").asString()).isEqualTo("under_maintenance");
        assertThat(as("PATCH", p + "/maintenance/" + m.get("id").asString(), Map.of("status", "done")).status())
                .isEqualTo(400);
        ok(200, "PATCH", p + "/maintenance/" + m.get("id").asString(), Map.of("status", "cancelled"));
        assertThat(get(id).get("status").asString()).isEqualTo("active");
        JsonNode first = ok(201, "POST", p + "/repairs", Map.of("breakdownDate", a(0, 12).toString()));
        JsonNode second = ok(201, "POST", p + "/repairs", Map.of("breakdownDate", a(0, 13).toString()));
        assertThat(get(id).get("status").asString()).isEqualTo("in_repair");
        ok(200, "PATCH", p + "/repairs/" + first.get("id").asString(), Map.of("status", "cancelled"));
        assertThat(get(id).get("status").asString()).as("another repair is still open").isEqualTo("in_repair");
        ok(200, "PATCH", p + "/repairs/" + second.get("id").asString(), Map.of("status", "completed"));
        assertThat(get(id).get("status").asString()).isEqualTo("active");
    }

    // ------------------------------------------------------------------ D3: disposal proceeds

    @Test
    @DisplayName("[D3] a cash sale's proceeds go to the bank or cash account picked")
    void cashSale() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        String cash = cashAccount();
        JsonNode d = ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "sold",
                "disposalValue", 900, "disposalDate", a(1, 20).toString(), "proceedsAccountId", cash));
        // month A charged: book value 1 100, proceeds 900: loss 200
        assertThat(new BigDecimal(d.get("gainLoss").asString())).isEqualByComparingTo("-200");
        assertThat(netOn(cash, id)).isEqualByComparingTo("900");
        assertThat(net("asset_gain_loss", id)).isEqualByComparingTo("200");
        Res notCash = as("POST", "/fixed-assets/" + asset(500, 12) + "/disposal", Map.of("disposalMethod", "sold",
                "disposalValue", 100, "proceedsAccountId", mapped(demoOrg, "depreciation_expense")));
        assertThat(notCash.body().get("message").asString()).isEqualTo("proceedsAccountId must be a bank or cash"
                + " account");
    }

    @Test
    @DisplayName("[D3] a credit sale invoices the buyer through the disposal clearing account; reversing the disposal"
            + " cancels the invoice and restores the asset")
    void creditSaleAndReversal() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        String buyer = demoPartner("FA buyer", false);
        JsonNode d = ok(201, "POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "sold",
                "disposalValue", 900, "disposalDate", a(1, 20).toString(), "buyerId", buyer));
        assertThat(d.get("proceedsMode").asString()).isEqualTo("invoice");
        String invoice = d.get("invoiceId").asString();
        Map<String, Object> inv = jdbc.sql("SELECT status::text AS status, \"partnerId\" FROM \"Document\" WHERE"
                + " id = ?").param(invoice).query().singleRow();
        assertThat(inv.get("status")).isEqualTo("draft");
        assertThat(inv.get("partnerId")).isEqualTo(buyer);
        String clearing = jdbc.sql("SELECT coalesce((SELECT \"accountId\" FROM \"AccountMapping\" WHERE"
                + " \"organizationId\" = ? AND key = 'asset_disposal_clearing' AND \"deletedAt\" IS NULL), (SELECT id FROM"
                + " \"Account\" WHERE \"organizationId\" = ? AND code = 'ASSET-DISPOSAL-CLEARING' AND \"deletedAt\" IS"
                + " NULL))").params(demoOrg, demoOrg).query(String.class).single();
        assertThat(netOn(clearing, id)).isEqualByComparingTo("900");
        assertThat(as("POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "sold", "buyerId",
                buyer)).status()).isEqualTo(404);

        ok(201, "POST", "/fixed-assets/" + id + "/disposal/reverse", null);
        assertThat(get(id).get("status").asString()).isEqualTo("active");
        assertThat(value(id)).isEqualByComparingTo("1100");
        assertThat(glNbv(id)).isEqualByComparingTo("1100");
        assertThat(netOn(clearing, id)).isEqualByComparingTo("0");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Document\" WHERE id = ? AND status::text <> 'cancelled'")
                .param(invoice).query(Long.class).single()).isZero();
        Res again = as("POST", "/fixed-assets/" + id + "/disposal", Map.of("disposalMethod", "scrapped",
                "disposalDate", a(1, 20).toString()));
        assertThat(again.status()).as(again.raw().body()).isEqualTo(201);
    }

    // ------------------------------------------------------------------ reversals and controls

    @Test
    @DisplayName("a posted month is reversed while it is the asset's latest movement and becomes a draft")
    void depreciationReversal() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        JsonNode r = run(id, A.plusMonths(1), true);
        String first = r.get(0).get("id").asString();
        String second = r.get(1).get("id").asString();
        Res notLatest = as("POST", "/fixed-assets/" + id + "/depreciation/" + first + "/reverse", null);
        assertThat(notLatest.status()).isEqualTo(400);
        ok(201, "POST", "/fixed-assets/" + id + "/depreciation/" + second + "/reverse", null);
        assertThat(value(id)).isEqualByComparingTo("1100");
        assertThat(glNbv(id)).isEqualByComparingTo("1100");
        assertThat(jdbc.sql("SELECT \"isPosted\" FROM \"AssetDepreciation\" WHERE id = ?").param(second)
                .query(Boolean.class).single()).isFalse();
        assertThat(run(id, A.plusMonths(1), true)).hasSize(1);
        assertThat(value(id)).isEqualByComparingTo("1000");
    }

    @Test
    @DisplayName("a revaluation is reversed while it is the asset's latest movement")
    void revaluationReversal() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        JsonNode rev = ok(201, "POST", "/fixed-assets/" + id + "/revaluations", Map.of("newValue", 1500,
                "revaluationDate", a(1, 15).toString()));
        assertThat(value(id)).isEqualByComparingTo("1500");
        ok(201, "POST", "/fixed-assets/" + id + "/revaluations/" + rev.get("id").asString() + "/reverse", null);
        // the depreciation the revaluation posted first (month A) stays
        assertThat(value(id)).isEqualByComparingTo("1100");
        assertThat(glNbv(id)).isEqualByComparingTo("1100");
        assertThat(net("asset_revaluation_surplus", id)).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("an impairment needs the depreciation due before its date to be posted")
    void impairmentNeedsDepreciationUpToDate() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        Res r = as("POST", "/fixed-assets/" + id + "/impairments", Map.of("recoverableAmount", 500, "date",
                a(2, 15).toString()));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(400);
        run(id, A.plusMonths(1), true);
        Res ok = as("POST", "/fixed-assets/" + id + "/impairments", Map.of("recoverableAmount", 500, "date",
                a(2, 15).toString()));
        assertThat(ok.status()).as(ok.raw().body()).isLessThan(300);
        assertThat(value(id)).isEqualByComparingTo("500");
    }

    @Test
    @DisplayName("an asset cannot be set to disposed, and a capitalised asset's cost moves only through the ledger")
    void registerGuards() {
        String id = asset(1200, 12);
        assertThat(as("PATCH", "/fixed-assets/" + id, Map.of("status", "disposed")).status()).isEqualTo(400);
        acquire(id, Map.of());
        assertThat(as("PATCH", "/fixed-assets/" + id, Map.of("purchaseCost", 2000)).status()).isEqualTo(400);
        assertThat(as("PATCH", "/fixed-assets/" + id, Map.of("salvageValue", 100)).status()).isEqualTo(200);
        Map<String, Object> created = new HashMap<>(Map.of("name", "FAR disposed " + sfx(), "purchaseCost", 10,
                "status", "disposed"));
        assertThat(as("POST", "/fixed-assets", created).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("the org-wide preview writes nothing and the run reports what it posted and skipped")
    void orgWidePreviewAndRun() {
        String id = asset(1200, 12);
        acquire(id, Map.of());
        JsonNode preview = ok(200, "POST", "/fixed-assets/depreciation/preview", Map.of("period", A.toString(),
                "assetId", id));
        assertThat(preview.get("assets")).hasSize(1);
        assertThat(preview.get("assets").get(0).get("amount").asString()).isEqualTo("100");
        assertThat(jdbc.sql("SELECT count(*) FROM \"AssetDepreciation\" WHERE \"assetId\" = ?").param(id)
                .query(Long.class).single()).isZero();
        JsonNode run = ok(201, "POST", "/fixed-assets/depreciation/run", Map.of("period", A.toString(), "assetId",
                id, "postEntries", true));
        assertThat(run.get("postedAmount").asString()).isEqualTo("100");
        assertThat(run.get("entries")).hasSize(1);
        Res noKey = call("POST", "/fixed-assets/depreciation/run", Map.of("period", A.toString(), "postEntries", true),
                Map.of("Authorization", "Bearer " + adminToken, NO_IDEMPOTENCY_KEY, "1"));
        assertThat(noKey.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("the close checklist flags an asset whose depreciation through the period end is not posted (advisory)")
    void periodCloseFlagsDepreciation() {
        Books b = freshBooks();
        LocalDate[] months = lastAndThisMonth();
        monthlyPeriods(b, months[0], months[1]);
        String cat = okAs(b, 201, "POST", "/asset-categories", Map.of("name", "FAR close", "depreciationMethod",
                "straight_line")).get("id").asString();
        String id = okAs(b, 201, "POST", "/fixed-assets", Map.of("name", "FAR close asset", "purchaseCost", 1200,
                "salvageValue", 0, "usefulLife", 12, "categoryId", cat, "purchaseDate", months[0].plusDays(4)
                        .toString())).get("id").asString();
        Res acq = moneyAs(b, "POST", "/fixed-assets/" + id + "/acquisition", Map.of("vendor", "FAR",
                "acquisitionDate", months[0].plusDays(4).toString()));
        assertThat(acq.status()).as(acq.raw().body()).isEqualTo(201);
        String period = periodFor(b.org(), months[0].toString());
        // The month was never run: the old check counted only unposted rows of the period and passed.
        JsonNode check = depreciationCheck(b, period);
        assertThat(check.get("blocking").asBoolean()).as("advisory (B5)").isFalse();
        assertThat(check.get("ok").asBoolean()).isFalse();
        assertThat(check.get("count").asLong()).isEqualTo(1);
        // A draft is not posted: still flagged.
        Res draft = moneyAs(b, "POST", "/fixed-assets/depreciation/run", Map.of("period", YearMonth.from(months[0])
                .toString()));
        assertThat(draft.status()).as(draft.raw().body()).isEqualTo(201);
        assertThat(depreciationCheck(b, period).get("count").asLong()).isEqualTo(1);
        Res run = moneyAs(b, "POST", "/fixed-assets/depreciation/run", Map.of("period", YearMonth.from(months[0])
                .toString(), "postEntries", true));
        assertThat(run.status()).as(run.raw().body()).isEqualTo(201);
        assertThat(depreciationCheck(b, period).get("ok").asBoolean()).isTrue();
        closePeriod(b, months[0].toString());
    }

    JsonNode depreciationCheck(Books b, String period) {
        JsonNode checklist = okAs(b, 200, "GET", "/fiscal-periods/" + period + "/close-checklist", null);
        for (JsonNode c : checklist.get("checks")) {
            if ("depreciation_posted".equals(c.get("key").asString())) {
                return c;
            }
        }
        throw new AssertionError("no depreciation_posted check in " + checklist);
    }

    @Test
    @DisplayName("the reconciliation reads the asset ledger: register and GL tie; a journal around the register shows")
    void reconciliationTies() {
        Books b = freshBooks();
        String cat = okAs(b, 201, "POST", "/asset-categories", Map.of("name", "FAR rec", "depreciationMethod",
                "straight_line")).get("id").asString();
        String id = okAs(b, 201, "POST", "/fixed-assets", Map.of("name", "FAR rec asset", "purchaseCost", 1200,
                "salvageValue", 0, "usefulLife", 12, "categoryId", cat, "purchaseDate", a(0, 10).toString()))
                .get("id").asString();
        assertThat(moneyAs(b, "POST", "/fixed-assets/" + id + "/acquisition", Map.of("vendor", "FAR",
                "acquisitionDate", a(0, 10).toString())).status()).isEqualTo(201);
        Res run = moneyAs(b, "POST", "/fixed-assets/depreciation/run", Map.of("period", A.toString(), "postEntries",
                true));
        assertThat(run.status()).as(run.raw().body()).isEqualTo(201);
        String asOf = LocalDate.now(ZONE).toString();
        JsonNode rec = okAs(b, 200, "POST", "/reports/run/fa.reconciliation", Map.of("asOf", asOf));
        assertThat(cell(rec, "COST", "register")).isEqualByComparingTo("1200");
        assertThat(cell(rec, "COST", "gl")).isEqualByComparingTo("1200");
        assertThat(cell(rec, "ACC", "register")).isEqualByComparingTo("100");
        assertThat(cell(rec, "ACC", "gl")).isEqualByComparingTo("100");
        // a journal on the cost account that the register does not know shows as a difference
        postManualJe(b, asOf, List.of(JeLine.dr(mappedCode(b.org(), "fixed_asset_valuation"), 50),
                JeLine.cr(mappedCode(b.org(), "retained_earnings"), 50)));
        JsonNode after = okAs(b, 200, "POST", "/reports/run/fa.reconciliation", Map.of("asOf", asOf));
        assertThat(cell(after, "COST", "difference")).isEqualByComparingTo("-50");
    }

    static BigDecimal cell(JsonNode result, String row, String column) {
        for (JsonNode r : result.get("rows")) {
            if (r.get("id").asString().equals(row)) {
                return new BigDecimal(r.get("values").get(column).asString());
            }
        }
        throw new AssertionError("no row " + row + " in " + result.get("rows"));
    }
}
