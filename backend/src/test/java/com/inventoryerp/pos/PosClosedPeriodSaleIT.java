package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * POS readiness W2 (2026-12-14, owner decision 2026-12-08): a sale that happened in a period closed since — an offline
 * sale that reaches the server late — is not refused. Its revenue and its payment are posted on the first open day
 * (today), and the bill is flagged for review ({@code offline_closed_period}) with the time it really happened.
 */
class PosClosedPeriodSaleIT extends ApiTestSupport {

    /** A sale time inside the locked books. */
    static final String DEVICE_TIME = "2019-06-01T10:00:00.000Z";

    String sfx;
    String registerId;
    String sessionId;
    String productId;
    Timestamp lockBefore;

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "CPS-" + sfx, "name", "Late till " + sfx))
                .get("id").asString();
        Res opened = keyed("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
        productId = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Product\" (id, \"organizationId\", code, name, \"productType\", \"trackInventory\","
                + " \"costingMethod\", \"costPrice\", \"salesPrice\", \"updatedAt\") VALUES (?, ?, ?, ?, 'service', false,"
                + " 'AVCO', 0, 500, now())").params(productId, demoOrg, "CPS-" + sfx, "Late sale " + sfx).update();
        lockBefore = jdbc.sql("SELECT \"booksLockDate\" FROM \"Organization\" WHERE id = ?").param(demoOrg)
                .query((rs, n) -> java.util.Optional.ofNullable(rs.getTimestamp(1))).single().orElse(null);
        // Books locked through 2020: far behind every other test's postings, in front of DEVICE_TIME.
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = '2020-01-01 00:00:00' WHERE id = ?").param(demoOrg)
                .update();
    }

    @AfterAll
    void cleanup() {
        jdbc.sql("UPDATE \"Organization\" SET \"booksLockDate\" = ? WHERE id = ?").params(lockBefore, demoOrg).update();
        releaseHeldOrders();
        forceCloseSessions(List.of(registerId));
    }

    Res keyed(String method, String path, Object body) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer " + adminToken);
        h.put("Idempotency-Key", UUID.randomUUID().toString());
        return call(method, path, body, h);
    }

    String serviceOrder() {
        return ok(201, "POST", "/pos/orders", Map.of("orderType", "takeaway", "guestCount", 1, "cashSessionId",
                sessionId, "lines", List.of(Map.of("productId", productId, "description", "Late sale " + sfx, "quantity", 1,
                        "unitPrice", 500)))).get("id").asString();
    }

    @Test
    @DisplayName("a sale dated in locked books posts today — bill, revenue and payment — and is flagged once with its"
            + " device time")
    void lateSalePostsOnTheFirstOpenDay() {
        String orderId = serviceOrder();
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId,
                "occurredAt", DEVICE_TIME, "tenders", List.of(Map.of("method", "cash", "amount", 500))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        String invoiceId = paid.body().get("invoiceId").asString();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        LocalDate issued = jdbc.sql("SELECT \"issueDate\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query((rs, n) -> rs.getTimestamp(1).toLocalDateTime().toLocalDate()).single();
        assertThat(issued).as("the bill is dated on the first open day").isBetween(today.minusDays(1), today.plusDays(1));
        List<LocalDate> posted = jdbc.sql("SELECT \"postingDate\" FROM \"JournalEntry\" WHERE \"organizationId\" = ?"
                + " AND ((\"sourceType\" = 'pos_invoice' AND \"sourceId\" = ?) OR id IN (SELECT \"journalEntryId\" FROM"
                + " \"Payment\" p JOIN \"PaymentAllocation\" a ON a.\"paymentId\" = p.id WHERE a.\"invoiceId\" = ?))")
                .params(demoOrg, invoiceId, invoiceId)
                .query((rs, n) -> rs.getTimestamp(1).toLocalDateTime().toLocalDate()).list();
        assertThat(posted).as("revenue entry and payment entry").hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(d -> assertThat(d).isBetween(today.minusDays(1), today.plusDays(1)));
        assertThat(jdbc.sql("SELECT \"settlementStatus\"::text FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query(String.class).single()).isEqualTo("settled");

        List<String> flags = jdbc.sql("SELECT payload::text FROM \"InventoryException\" WHERE \"organizationId\" = ?"
                + " AND kind = 'offline_closed_period' AND \"invoiceId\" = ? AND status = 'open'")
                .params(demoOrg, invoiceId).query(String.class).list();
        assertThat(flags).as("one flag for the bill, not one more for its payment").hasSize(1);
        assertThat(flags.get(0)).contains("2019-06-01T10:00:00Z").contains("pos_invoice");

        boolean listed = false;
        for (JsonNode d : ok(200, "GET", "/sync/stock-discrepancies?kind=offline_closed_period&status=open", null)) {
            listed |= d.get("reason").asString().contains("2019-06-01");
        }
        assertThat(listed).as("shown with the offline discrepancies").isTrue();
    }

    @Test
    @DisplayName("a sale dated in an open period keeps its own date and is not flagged")
    void openPeriodSaleKeepsItsDate() {
        String orderId = serviceOrder();
        String yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1) + "T10:00:00.000Z";
        Res paid = keyed("POST", "/pos/orders/" + orderId + "/settle", Map.of("cashSessionId", sessionId,
                "occurredAt", yesterday, "tenders", List.of(Map.of("method", "cash", "amount", 500))));
        assertThat(paid.status()).as(paid.raw().body()).isEqualTo(200);
        String invoiceId = paid.body().get("invoiceId").asString();
        assertThat(jdbc.sql("SELECT \"issueDate\" FROM \"Invoice\" WHERE id = ?").param(invoiceId)
                .query((rs, n) -> rs.getTimestamp(1).toLocalDateTime().toLocalDate()).single())
                .isEqualTo(LocalDate.now(ZoneOffset.UTC).minusDays(1));
        assertThat(jdbc.sql("SELECT count(*) FROM \"InventoryException\" WHERE kind = 'offline_closed_period'"
                + " AND \"invoiceId\" = ?").param(invoiceId).query(Long.class).single()).isZero();
    }
}
