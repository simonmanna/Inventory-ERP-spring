package com.inventoryerp.accounting.opening;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.OpeningMigrationSwitches;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** ADR-S108: the cases while another company is moving its old books, with one entry posted and one waiting. */
class OpeningRegressionNeighbourIT extends OpeningRegressionCases {

    @Autowired
    OpeningMigrationSwitches switches;

    private Books neighbour;

    @Override
    protected void situation() {
        switches.set(true, true, true);
        neighbour = freshBooks();
        String customer = okAs(neighbour, 201, "POST", "/partners", Map.of("code", "OLD", "name", "Old customer",
                "isCustomer", true)).get("id").asString();
        Res set = moneyAs(neighbour, "PUT", "/opening-balances/migration", Map.of("cutOffDate", LocalDate.now()
                .withDayOfMonth(1).toString()));
        assertThat(set.status()).as(set.raw().body()).isEqualTo(200);
        String first = enter(customer, "OLD-1").get("id").asString();
        Res posted = moneyAs(neighbour, "POST", "/opening-balances/entries/" + first + "/approve", Map.of("version",
                1));
        assertThat(posted.status()).as(posted.raw().body()).isEqualTo(200);
        assertThat(posted.body().get("status").asString()).isEqualTo("posted");
        enter(customer, "OLD-2");
    }

    private JsonNode enter(String customer, String reference) {
        Res r = moneyAs(neighbour, "POST", "/opening-balances/entries", Map.of("lines", List.of(Map.of("area",
                "customer_debt", "partnerId", customer, "amount", 1_000, "reference", reference))));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
        return r.body();
    }

    @AfterAll
    void migrationIsStillOpen() {
        try {
            JsonNode view = okAs(neighbour, 200, "GET", "/opening-balances/migration", null);
            assertThat(view.get("status").asString()).isEqualTo("open");
            assertThat(view.get("postedEntries").asInt()).isEqualTo(1);
        } finally {
            switches.set(false, false, false);
        }
    }
}
