package com.inventoryerp.expenses;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * EXP-R3 (expenses readiness audit 2026-12-03): the daily run refuses a future date and needs an idempotency key;
 * overlapping runs raise a recurring occurrence once and release a prepaid month once.
 */
class ExpenseScheduleReadinessIT extends ApiTestSupport {

    String category;
    String bank;

    @BeforeAll
    void fixtures() {
        String expenseAcc = jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = '5200'")
                .param(demoOrg).query(String.class).single();
        bank = jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND code = '1200'").param(demoOrg)
                .query(String.class).single();
        category = ok(201, "POST", "/expense-categories", Map.of("name", "Schedules " + sfx(), "ledgerAccountId",
                expenseAcc)).get("id").asString();
    }

    static String sfx() {
        return UUID.randomUUID().toString().substring(0, 6);
    }

    Res run(Object body) {
        return call("POST", "/expense-schedules/run", body, Map.of("Authorization", "Bearer " + adminToken,
                "Idempotency-Key", UUID.randomUUID().toString()));
    }

    @Test
    @DisplayName("the run refuses a future asOf and a call without an idempotency key")
    void runGuards() {
        Res future = run(Map.of("asOf", LocalDate.now().plusDays(3).toString()));
        assertThat(future.status()).as(future.raw().body()).isEqualTo(400);
        assertThat(future.raw().body()).contains("asOf cannot be after today");
        Res noKey = as("POST", "/expense-schedules/run", Map.of());
        assertThat(noKey.status()).as(noKey.raw().body()).isGreaterThanOrEqualTo(400).isLessThan(500);
        Res recNoKey = as("POST", "/expense-recurrences/" + UUID.randomUUID() + "/run", Map.of());
        assertThat(recNoKey.status()).isGreaterThanOrEqualTo(400).isLessThan(500);
    }

    @Test
    @DisplayName("an expense number carries the year of the expense: the counter restarts, the numbers do not repeat")
    void numbersCarryTheirYear() {
        int year = LocalDate.now().getYear();
        for (int y : new int[] {year, year - 1, year}) {
            Res r = call("POST", "/expenses", Map.of("title", "Numbered " + sfx(), "amount", 10, "expenseDate",
                    y + "-01-01", "paymentType", "CREDIT", "categoryId", category),
                    Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
            assertThat(r.body().get("expenseCode").asString()).matches("EXP-" + y + "-\\d{5}");
        }
    }

    @Test
    @DisplayName("two overlapping runs raise a due recurring occurrence once")
    void overlappingRunsRaiseOnce() {
        String id = ok(201, "POST", "/expense-recurrences", Map.of("name", "Lease " + sfx(), "title", "Yard lease",
                "amount", 700, "categoryId", category, "frequency", "monthly", "nextRunDate",
                LocalDate.now().minusDays(1).toString())).get("id").asString();
        String today = LocalDate.now().toString();
        int[] s = race(() -> run(Map.of("asOf", today)), () -> run(Map.of("asOf", today)));
        assertThat(s[0] < 300 && s[1] < 300).as("%d %d", s[0], s[1]).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM \"Expense\" WHERE \"recurrenceId\" = ? AND \"deletedAt\" IS NULL")
                .param(id).query(Long.class).single()).isEqualTo(1L);
        assertThat(ok(200, "GET", "/expense-recurrences/" + id, null).get("runCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("two overlapping runs release each prepaid month once")
    void overlappingRunsReleaseOnce() {
        YearMonth start = YearMonth.now().minusMonths(1);
        JsonNode exp = call("POST", "/expenses", Map.of("title", "Cover " + sfx(), "amount", 300, "expenseDate",
                LocalDate.now().toString(), "paymentType", "CASH", "paymentMethod", "BANK_TRANSFER", "accountId", bank,
                "categoryId", category, "prepaidMonths", 3, "prepaidStart", start.atDay(1).toString()),
                Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", UUID.randomUUID().toString()))
                .body();
        String expenseId = exp.get("id").asString();
        String today = LocalDate.now().toString();
        race(() -> run(Map.of("asOf", today)), () -> run(Map.of("asOf", today)));
        Map<String, Object> p = jdbc.sql("SELECT id, \"releasedAmount\" FROM \"ExpensePrepayment\" WHERE \"expenseId\" = ?")
                .param(expenseId).query().singleRow();
        assertThat((BigDecimal) p.get("releasedAmount")).isEqualByComparingTo("200");
        assertThat(jdbc.sql("SELECT count(*) FROM \"ExpensePrepaymentRelease\" WHERE \"prepaymentId\" = ?")
                .param(p.get("id")).query(Long.class).single()).isEqualTo(2L);
    }

    int[] race(Supplier<Res> a, Supplier<Res> b) {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<Res> fa = CompletableFuture.supplyAsync(() -> {
            await(go);
            return a.get();
        });
        CompletableFuture<Res> fb = CompletableFuture.supplyAsync(() -> {
            await(go);
            return b.get();
        });
        go.countDown();
        return new int[] {fa.join().status(), fb.join().status()};
    }

    static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
