package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * V851 (owner request 2026-12-13): one standard payment-term list without duplicates, and UGX shown as "UGX". The
 * migration is re-run here against an organisation holding the duplicates the owner saw.
 */
class StandardPaymentTermsMigrationIT extends AccountingFixtures {

    private static final String V851 = "db/migration/V851__standard_payment_terms_ugx_symbol.sql";

    private String term(String org, String code, String name, String method, int days, String createdAt) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"PaymentTerm\" (id, \"organizationId\", code, name, method, \"netDays\", \"createdAt\","
                        + " \"updatedAt\") VALUES (?, ?, ?, ?, CAST(? AS \"PaymentTermMethod\"), ?, CAST(? AS timestamp), now())")
                .params(id, org, code, name, method, days, createdAt).update();
        return id;
    }

    private List<String> liveNames(String org) {
        return jdbc.sql("SELECT name FROM \"PaymentTerm\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " ORDER BY name").param(org).query(String.class).list();
    }

    @Test
    @DisplayName("case variants merge into the standard term, documents follow the kept term, CBD keeps its own term,"
            + " missing standard terms are added and a same-name term with another calculation is left alone")
    void standardisesTerms() throws Exception {
        Books b = freshBooks();
        String org = b.org();
        jdbc.sql("DELETE FROM \"PaymentTerm\" WHERE \"organizationId\" = ?").param(org).update();
        String immediate = term(org, "immediate", "Immediate Payment", "immediate", 0, "2026-01-01");
        String net30 = term(org, "net-30", "30 Days", "net_days", 30, "2026-01-01");
        String dup30 = term(org, "x30", "30 days", "net_days", 30, "2026-02-01");
        String lower7 = term(org, "x7", "7 days", "net_days", 7, "2026-01-01");
        String upper7 = term(org, "net-7", "7 Days", "net_days", 7, "2026-03-01");
        String cbd = term(org, "x-cbd", "Cash before delivery", "immediate", 0, "2026-01-01");
        String odd45 = term(org, "x45", "45 days", "net_days", 50, "2026-01-01");

        Res partner = call("POST", "/partners", Map.of("code", "PT-" + b.code(), "name", "Terms customer",
                "isCustomer", true, "paymentTermId", dup30), b.token());
        assertThat(partner.status()).as(partner.raw().body()).isEqualTo(201);
        String partnerId = partner.body().get("id").asString();
        jdbc.sql("UPDATE \"Currency\" SET symbol = 'USh' WHERE code = 'UGX'").update();

        jdbc.sql(new String(new ClassPathResource(V851).getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .update();

        assertThat(liveNames(org)).containsExactlyInAnyOrder("Immediate Payment", "Cash Before Delivery (CBD)",
                "Cash on Delivery (COD)", "7 Days", "30 Days", "45 days", "60 Days", "90 Days");
        assertThat(jdbc.sql("SELECT \"paymentTermId\" FROM \"Partner\" WHERE id = ?").param(partnerId)
                .query(String.class).single()).isEqualTo(net30);
        // the standard code wins over the older custom row
        assertThat(jdbc.sql("SELECT id FROM \"PaymentTerm\" WHERE \"organizationId\" = ? AND name = '7 Days'"
                + " AND \"deletedAt\" IS NULL").param(org).query(String.class).single()).isEqualTo(upper7);
        assertThat(jdbc.sql("SELECT count(*) FROM \"PaymentTerm\" WHERE id IN (?, ?) AND \"deletedAt\" IS NOT NULL")
                .params(dup30, lower7).query(Long.class).single()).isEqualTo(2L);
        for (String kept : List.of(immediate, net30, cbd, odd45)) {
            assertThat(jdbc.sql("SELECT \"deletedAt\" IS NULL FROM \"PaymentTerm\" WHERE id = ?").param(kept)
                    .query(Boolean.class).single()).as(kept).isTrue();
        }
        assertThat(jdbc.sql("SELECT symbol FROM \"Currency\" WHERE code = 'UGX'").query(String.class).single())
                .isEqualTo("UGX");
    }
}
