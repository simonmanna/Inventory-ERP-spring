package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * POS W8 (pilot drill §2.8, owner decision 2026-11-30): split bills are in whole currency units. An equal 3-way split
 * of 35,000 UGX gave 11,666.662 / 11,666.662 / 11,666.676, change in fractions of a shilling and a drawer the next shift
 * could not open. Also the split/settle race CI caught (a split committed after the settle checked) and the table name
 * on kitchen tickets ("Ready: T101 …").
 */
class PosSplitRoundingIT extends ApiTestSupport {

    static final AtomicInteger NUMBER = new AtomicInteger((int) (Math.random() * 1000) * 1000 + 900_000);

    String sfx;
    String productId;
    String registerId;
    String sessionId;
    final List<String> orders = new ArrayList<>();

    @BeforeAll
    void fixtures() {
        sfx = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        productId = ok(201, "POST", "/products", Map.of("code", "W8S-" + sfx, "name", "W8 dish " + sfx,
                "productType", "service", "salesPrice", 1000)).get("id").asString();
        registerId = ok(201, "POST", "/cash-registers", Map.of("code", "W8S-" + sfx, "name", "W8 till " + sfx))
                .get("id").asString();
        Res opened = call("POST", "/cash-sessions/open", Map.of("cashRegisterId", registerId, "openingFloat", 0),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(opened.status()).as(opened.raw().body()).isEqualTo(200);
        sessionId = opened.body().get("id").asString();
    }

    @AfterAll
    void cleanup() {
        for (String id : orders) {
            jdbc.sql("UPDATE \"Order\" SET status = 'cancelled' WHERE id = ? AND status NOT IN ('closed', 'cancelled')")
                    .param(id).update();
        }
        forceCloseSessions(List.of(registerId));
    }

    String table(String name) {
        int n = NUMBER.incrementAndGet();
        return ok(201, "POST", "/pos/tables", Map.of("name", name + " " + n, "number", n)).get("id").asString();
    }

    final Map<Integer, String> products = new java.util.HashMap<>();

    /** A tab line takes its product's sales price, so there is one service product per price. */
    Map<String, Object> line(String description, int qty, int price) {
        String id = products.computeIfAbsent(price, pr -> ok(201, "POST", "/products", Map.of("code", "W8S-" + sfx + "-"
                + pr, "name", "W8 dish " + sfx + " " + pr, "productType", "service", "salesPrice", pr)).get("id")
                .asString());
        return Map.of("productId", id, "description", description, "quantity", qty, "unitPrice", price);
    }

    Res keyed(String method, String path, Object body) {
        return call(method, path, body, Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key",
                UUID.randomUUID().toString()));
    }

    String tab(String tableId, List<Map<String, Object>> lines) {
        String id = ok(201, "POST", "/pos/tabs/" + tableId + "/save", Map.of("cashSessionId", sessionId, "lines", lines,
                "newRound", true)).get("id").asString();
        orders.add(id);
        return id;
    }

    static boolean whole(BigDecimal v) {
        return v.stripTrailingZeros().scale() <= 0;
    }

    /** Splits equally, checks every bill is whole and they add up to the tab, settles each in cash; returns totals. */
    List<BigDecimal> splitAndSettle(String tableId, int count, BigDecimal tabTotal) {
        JsonNode state = ok(201, "POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", count));
        List<BigDecimal> totals = new ArrayList<>();
        for (JsonNode bill : state.get("bills")) {
            totals.add(new BigDecimal(bill.get("totalAmount").asString()));
        }
        assertThat(totals).as("every bill in whole shillings: " + totals).allMatch(PosSplitRoundingIT::whole);
        assertThat(totals.stream().reduce(BigDecimal.ZERO, BigDecimal::add)).as("bills add up to the tab: " + totals)
                .isEqualByComparingTo(tabTotal);
        for (JsonNode bill : state.get("bills")) {
            BigDecimal due = new BigDecimal(bill.get("totalAmount").asString());
            BigDecimal tendered = due.add(new BigDecimal("1000"));
            Res settled = keyed("POST", "/pos/split-bills/" + bill.get("id").asString() + "/settle", Map.of(
                    "cashSessionId", sessionId, "expectedTotal", due, "amountTendered", tendered, "tenders",
                    List.of(Map.of("method", "cash", "amount", due))));
            assertThat(settled.status()).as(settled.raw().body()).isEqualTo(200);
            assertThat(new BigDecimal(settled.body().get("change").asString())).as("change is whole")
                    .isEqualByComparingTo("1000");
            BigDecimal invoiced = jdbc.sql("SELECT \"totalAmount\" FROM \"Invoice\" WHERE id = ?")
                    .param(settled.body().get("invoiceId").asString()).query(BigDecimal.class).single();
            assertThat(invoiced).as("invoice = bill").isEqualByComparingTo(due);
        }
        return totals;
    }

    @Test
    @DisplayName("W8: 35,000 split 3 ways is 11,667 / 11,667 / 11,666, change is whole, invoices add up to the tab")
    void equalSplitIsWholeShillings() {
        String tableId = table("W8 split");
        tab(tableId, List.of(line("Steak", 1, 35000)));
        List<BigDecimal> totals = splitAndSettle(tableId, 3, new BigDecimal("35000"));
        assertThat(totals).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("11667"), new BigDecimal("11667"), new BigDecimal("11666"));
        assertThat(ok(200, "GET", "/pos/tables/" + tableId, null).get("status").asString()).isEqualTo("available");
    }

    @Test
    @DisplayName("W8: several lines and quantities split 3 and 7 ways stay whole and add up exactly")
    void manyLinesStayWhole() {
        String a = table("W8 split many");
        tab(a, List.of(line("Soup", 1, 12000), line("Juice", 2, 5000), line("Bread", 1, 3333)));
        splitAndSettle(a, 3, new BigDecimal("25333"));
        String b = table("W8 split seven");
        tab(b, List.of(line("Platter", 1, 100000), line("Water", 3, 1500)));
        splitAndSettle(b, 7, new BigDecimal("104500"));
    }

    @Test
    @DisplayName("W8: whole-item splits are unchanged (a whole line keeps its price)")
    void wholeItemSplitUnchanged() {
        String tableId = table("W8 items");
        tab(tableId, List.of(line("Steak", 2, 35000)));
        splitAndSettle(tableId, 2, new BigDecimal("70000"));
        List<BigDecimal> prices = jdbc.sql("SELECT il.\"unitPrice\" FROM \"InvoiceItem\" il JOIN \"Invoice\" i ON i.id ="
                + " il.\"invoiceId\" JOIN \"Order\" o ON o.id = i.\"orderId\" WHERE o.\"tableId\" = ?").param(tableId)
                .query(BigDecimal.class).list();
        assertThat(prices).hasSize(2).allMatch(p -> p.compareTo(new BigDecimal("35000")) == 0);
    }

    @Test
    @DisplayName("W8: a split waits for a settle holding the order, then refuses — never a split on a billed tab")
    void splitWaitsForTheOrderLock() throws Exception {
        String tableId = table("W8 race");
        String orderId = tab(tableId, List.of(line("Soup", 2, 5000)));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // Stands in for the settle's invoice transaction: holds the Order row, then bills the order and commits.
            CompletableFuture<Void> settle = CompletableFuture.runAsync(() -> TenantContext.run(
                    TenantStore.organization(demoOrg), () -> new TransactionTemplate(txm).executeWithoutResult(st -> {
                        jdbc.sql("SELECT id FROM \"Order\" WHERE id = ? FOR UPDATE").param(orderId).query().listOfRows();
                        locked.countDown();
                        try {
                            release.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        jdbc.sql("UPDATE \"Order\" SET status = 'closed', version = version + 1 WHERE id = ?")
                                .param(orderId).update();
                    })), pool);
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Res> split = CompletableFuture.supplyAsync(
                    () -> as("POST", "/pos/tabs/" + tableId + "/split/equal", Map.of("count", 2)), pool);
            Thread.sleep(1500);
            assertThat(split.isDone()).as("the split waits for the order lock: "
                    + (split.isDone() ? split.join().raw().body() : "")).isFalse();
            release.countDown();
            settle.get(20, TimeUnit.SECONDS);
            Res res = split.get(20, TimeUnit.SECONDS);
            assertThat(res.status()).as(res.raw().body()).isBetween(400, 499);
            assertThat(jdbc.sql("SELECT count(*) FROM \"SplitBill\" WHERE \"sourceOrderId\" = ?").param(orderId)
                    .query(Long.class).single()).as("no split on a billed tab").isZero();
        } finally {
            release.countDown();
            pool.shutdown();
        }
    }

    @Test
    @DisplayName("W8: a table order's kitchen tickets name the table (the waiter's 'Ready: T…' badge)")
    void ticketsNameTheTable() {
        String tableId = table("W8 Ready");
        String tableName = ok(200, "GET", "/pos/tables/" + tableId, null).get("name").asString();
        String orderId = tab(tableId, List.of(line("Soup", 1, 5000)));
        String orderNumber = jdbc.sql("SELECT \"orderNumber\" FROM \"Order\" WHERE id = ?").param(orderId)
                .query(String.class).single();
        Res fired = as("POST", "/pos/tabs/" + tableId + "/fire-kitchen", Map.of());
        assertThat(fired.status()).as(fired.raw().body()).isBetween(200, 201);
        List<String> labels = jdbc.sql("SELECT label FROM \"KitchenTicket\" WHERE \"orderId\" = ?").param(orderId)
                .query(String.class).list();
        assertThat(labels).isNotEmpty().allMatch(l -> l.equals(tableName + " · " + orderNumber));
    }
}
