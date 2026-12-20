package com.inventoryerp.invoicing;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.crud.SqlRows;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** FIN-2: the list filters behind the vendor bill screens and the supplier row of the AP aging screen. */
class VendorBillListIT extends ApiTestSupport {

    String supplier;
    String otherSupplier;
    String today = demoToday().toString();

    @BeforeAll
    void fixtures() {
        supplier = supplier();
        otherSupplier = supplier();
    }

    String supplier() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Partner\" (id, \"organizationId\", code, name, \"isSupplier\", \"updatedAt\")"
                        + " VALUES (?, ?, ?, ?, true, now())")
                .params(id, demoOrg, "S-" + UUID.randomUUID().toString().substring(0, 8), "Supplier " + id)
                .update();
        return id;
    }

    JsonNode bill(String partnerId, int price) {
        return ok(200, "POST", "/vendor-bills", Map.of("partnerId", partnerId, "issueDate", today, "lines",
                List.of(Map.of("description", "Haulage", "quantity", 1, "unitPrice", price))));
    }

    @Test
    @DisplayName("GET /vendor-bills filters by status and supplier; an unknown filter stays rejected")
    void filters() {
        String draft = bill(supplier, 10).get("id").asString();
        String posted = bill(supplier, 20).get("id").asString();
        String other = bill(otherSupplier, 30).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + posted + "/post", Map.of());

        JsonNode mine = ok(200, "GET", "/vendor-bills?partnerId=" + supplier, null);
        assertThat(mine.get("meta").get("total").asInt()).isEqualTo(2);
        assertThat(mine.toString()).contains(draft, posted).doesNotContain(other);

        JsonNode postedOnly = ok(200, "GET", "/vendor-bills?status=posted&partnerId=" + supplier, null);
        assertThat(postedOnly.get("data")).hasSize(1);
        assertThat(postedOnly.get("data").get(0).get("id").asString()).isEqualTo(posted);

        assertThat(as("GET", "/vendor-bills?colour=red", null).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("issue date: 'today' is the company's calendar day (UTC+14 company), a later day is refused")
    void issueDateInCompanyZone() {
        String tz = jdbc.sql("SELECT timezone FROM \"Organization\" WHERE id = ?").param(demoOrg).query(String.class)
                .single();
        jdbc.sql("UPDATE \"Organization\" SET timezone = 'Pacific/Kiritimati' WHERE id = ?").param(demoOrg).update();
        String own = supplier();
        try {
            LocalDate local = LocalDate.now(java.time.ZoneId.of("Pacific/Kiritimati"));
            Res ok = as("POST", "/vendor-bills", Map.of("partnerId", own, "issueDate", local.toString(), "lines",
                    List.of(Map.of("description", "Haulage", "quantity", 1, "unitPrice", 5))));
            assertThat(ok.status()).as(ok.raw().body()).isEqualTo(200);
            Res future = as("POST", "/vendor-bills", Map.of("partnerId", own, "issueDate",
                    local.plusDays(1).toString(), "lines",
                    List.of(Map.of("description", "Haulage", "quantity", 1, "unitPrice", 5))));
            assertThat(future.status()).isEqualTo(400);
            assertThat(future.body().get("message").asString()).isEqualTo("Issue date cannot be in the future");
        } finally {
            jdbc.sql("UPDATE \"Organization\" SET timezone = ? WHERE id = ?").params(tz, demoOrg).update();
        }
    }

    @Test
    @DisplayName("AP aging: a bill 40 days overdue lands in the 31-60 bucket of its supplier")
    void agingBucket() {
        String overdue = supplier();
        String id = bill(overdue, 75).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + id + "/post", Map.of());
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = now() - interval '40 days' WHERE id = ?").param(id).update();
        jdbc.sql("DELETE FROM \"ReportApAgingSnapshot\" WHERE \"organizationId\" = ?").param(demoOrg).update();

        JsonNode aging = ok(200, "GET", "/reports/ap/aging", null);
        assertThat(aging.get("source").asString()).isEqualTo("live");
        JsonNode row = null;
        for (JsonNode p : aging.get("partners")) {
            if (overdue.equals(p.get("partnerId").asString())) {
                row = p;
            }
        }
        assertThat(row).isNotNull();
        assertThat(new BigDecimal(row.get("total").asString())).isEqualByComparingTo("75");
        assertThat(new BigDecimal(row.get("buckets").get("b31_60").asString())).isEqualByComparingTo("75");
        assertThat(new BigDecimal(row.get("buckets").get("current").asString())).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("SUPP-1: supplier balances and list stats use the AP aging measure; other org sees nothing")
    void supplierBalancesAndStats() {
        String own = supplier();
        String late = bill(own, 75).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + late + "/post", Map.of());
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = now() - interval '40 days' WHERE id = ?").param(late).update();
        String fresh = bill(own, 25).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + fresh + "/post", Map.of());
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = now() + interval '3 days' WHERE id = ?").param(fresh).update();
        bill(own, 10); // draft: owes nothing yet
        jdbc.sql("DELETE FROM \"ReportApAgingSnapshot\" WHERE \"organizationId\" = ?").param(demoOrg).update();

        JsonNode rows = ok(200, "GET", "/procurement/suppliers/balances?ids=" + own + "," + UUID.randomUUID(), null);
        assertThat(rows).hasSize(1);
        JsonNode b = rows.get(0);
        assertThat(b.get("partnerId").asString()).isEqualTo(own);
        assertThat(new BigDecimal(b.get("payable").asString())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(b.get("overdue").asString())).isEqualByComparingTo("75");
        assertThat(new BigDecimal(b.get("dueSoon").asString())).isEqualByComparingTo("25");
        assertThat(b.get("lastBillDate").isNull()).isFalse();
        assertThat(b.get("openOrders").asInt()).isZero();

        JsonNode aging = ok(200, "GET", "/reports/ap/aging", null);
        BigDecimal agingOverdue = BigDecimal.ZERO;
        for (String k : List.of("b1_30", "b31_60", "b61_90", "b90p")) {
            agingOverdue = agingOverdue.add(new BigDecimal(aging.get("buckets").get(k).get("amount").asString()));
        }
        JsonNode stats = ok(200, "GET", "/procurement/suppliers/stats", null);
        assertThat(new BigDecimal(stats.get("payable").asString()))
                .isEqualByComparingTo(new BigDecimal(aging.get("total").asString()));
        assertThat(new BigDecimal(stats.get("overdue").asString())).isEqualByComparingTo(agingOverdue);
        assertThat(stats.get("total").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(stats.get("withOverdue").asInt()).isGreaterThanOrEqualTo(1);

        assertThat(call("GET", "/procurement/suppliers/balances?ids=" + own, null, otherToken).body()).isEmpty();
        String many = String.join(",", java.util.stream.IntStream.range(0, 201).mapToObj(i -> "id" + i).toList());
        assertThat(as("GET", "/procurement/suppliers/balances?ids=" + many, null).status()).isEqualTo(400);
    }

    String due(String partnerId, int price, Instant dueAt) {
        String id = bill(partnerId, price).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + id + "/post", Map.of());
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = ? WHERE id = ?").params(SqlRows.ts(dueAt), id).update();
        return id;
    }

    @Test
    @DisplayName("ADR-S105: overdue is a company day, not 24 hours — the supplier list agrees with the AP aging")
    void overdueIsACompanyDay() {
        String own = supplier();
        // Owed since the last minute of yesterday: less than 24 hours ago for nearly all of today.
        due(own, 60, demoToday().atStartOfDay(ZoneId.of("Africa/Kampala")).minusMinutes(1).toInstant());
        due(own, 30, demoToday().atStartOfDay(ZoneOffset.UTC).toInstant());
        due(own, 5, demoToday().plusDays(7).atStartOfDay(ZoneOffset.UTC).toInstant());
        due(own, 3, demoToday().plusDays(8).atStartOfDay(ZoneOffset.UTC).toInstant());
        jdbc.sql("DELETE FROM \"ReportApAgingSnapshot\" WHERE \"organizationId\" = ?").param(demoOrg).update();

        JsonNode b = ok(200, "GET", "/procurement/suppliers/balances?ids=" + own, null).get(0);
        assertThat(new BigDecimal(b.get("overdue").asString())).isEqualByComparingTo("60");
        assertThat(new BigDecimal(b.get("dueSoon").asString())).as("today and the next 7 days").isEqualByComparingTo("35");
        JsonNode row = null;
        for (JsonNode p : ok(200, "GET", "/reports/ap/aging", null).get("partners")) {
            if (own.equals(p.get("partnerId").asString())) {
                row = p;
            }
        }
        assertThat(row).isNotNull();
        assertThat(new BigDecimal(row.get("buckets").get("b1_30").asString())).isEqualByComparingTo("60");
        assertThat(new BigDecimal(row.get("buckets").get("current").asString())).isEqualByComparingTo("38");
    }

    @Test
    @DisplayName("STMT-1: supplier statement ties to the AP measure; PDF letterhead, partner block, open bills; e-mail")
    void supplierStatement() throws Exception {
        String own = supplier();
        ok(201, "POST", "/partners/" + own + "/addresses", Map.of("type", "office", "line1", "Plot 9 Quarry Road",
                "city", "Mukono", "isPrimary", true));
        String late = bill(own, 75).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + late + "/post", Map.of());
        jdbc.sql("UPDATE \"Document\" SET \"dueDate\" = now() - interval '40 days' WHERE id = ?").param(late).update();
        String fresh = bill(own, 25).get("id").asString();
        ok(200, "POST", "/vendor-bills/" + fresh + "/post", Map.of());

        JsonNode st = ok(200, "GET", "/reports/ap/suppliers/" + own + "/statement", null);
        assertThat(new BigDecimal(st.get("closingBalance").asString())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(st.get("aging").get("totalOpen").asString())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(st.get("aging").get("buckets").get("d31_60").asString())).isEqualByComparingTo("75");
        assertThat(st.get("aging").get("documents")).hasSize(2);
        assertThat(st.get("partner").get("address").asString()).contains("Plot 9 Quarry Road", "Mukono");
        assertThat(st.get("statementDate").isNull()).isFalse();
        JsonNode payable = ok(200, "GET", "/procurement/suppliers/balances?ids=" + own, null).get(0);
        assertThat(new BigDecimal(payable.get("payable").asString()))
                .isEqualByComparingTo(new BigDecimal(st.get("aging").get("totalOpen").asString()));

        var pdf = downloadBytes("/reports/ap/suppliers/" + own + "/statement.pdf");
        assertThat(pdf.statusCode()).isEqualTo(200);
        String text = new org.openpdf.text.pdf.parser.PdfTextExtractor(new org.openpdf.text.pdf.PdfReader(pdf.body()))
                .getTextFromPage(1);
        assertThat(text).contains("STATEMENT OF ACCOUNT", "Supplier statement", "Balance we owe", "100.00",
                "Plot 9 Quarry Road", "Open bills and unbilled receipts", "Aging of open items", "Page 1");

        Res noEmail = as("POST", "/reports/ap/suppliers/" + own + "/statement/email", Map.of());
        assertThat(noEmail.status()).isEqualTo(400);
        JsonNode mailed = ok(200, "POST", "/reports/ap/suppliers/" + own + "/statement/email?from=" + today,
                Map.of("to", "accounts@supplier.test", "message", "Please confirm."));
        assertThat(mailed.get("sentTo").asString()).isEqualTo("accounts@supplier.test");
        assertThat(call("GET", "/reports/ap/suppliers/" + own + "/statement", null, otherToken).status())
                .isEqualTo(404);
    }
}
