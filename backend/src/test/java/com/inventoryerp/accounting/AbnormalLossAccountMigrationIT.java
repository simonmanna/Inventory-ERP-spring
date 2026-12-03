package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.support.AccountingFixtures;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * V828: abnormal process loss leaves account 5970 (unabsorbed overhead). The migration is re-run here against two
 * organisations set up the way the clash left them.
 */
class AbnormalLossAccountMigrationIT extends AccountingFixtures {

    private static final String V828 = "db/migration/V828__abnormal_process_loss_own_account.sql";

    private String account(String org, String code, String name) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Account\" (id, \"organizationId\", code, name, \"categoryId\", \"normalBalance\","
                        + " \"isSystem\", \"isProtected\", \"updatedAt\") SELECT ?, ?, ?, ?, c.id, 'debit', true, true, now()"
                        + " FROM \"AccountCategory\" c WHERE c.key = 'cost_of_goods_sold'")
                .params(id, org, code, name).update();
        return id;
    }

    private void map(String org, String key, String accountId) {
        jdbc.sql("INSERT INTO \"AccountMapping\" (id, \"organizationId\", key, \"accountId\", \"updatedAt\")"
                + " VALUES (gen_random_uuid()::text, ?, ?, ?, now())").params(org, key, accountId).update();
    }

    private Map<String, Object> mappedAccount(String org, String key) {
        return jdbc.sql("SELECT a.id, a.code, a.name FROM \"AccountMapping\" m JOIN \"Account\" a ON a.id = m.\"accountId\""
                + " WHERE m.\"organizationId\" = ? AND m.key = ?").params(org, key).query().singleRow();
    }

    @Test
    @DisplayName("a shared 5970 keeps unabsorbed overhead; abnormal process loss gets a new 5971; a process-loss-only"
            + " 5970 is recoded 5971")
    void splitsTheAccount() throws Exception {
        Books shared = freshBooks();
        String both = account(shared.org(), "5970", "Unabsorbed Production Overhead");
        map(shared.org(), "unabsorbed_overhead", both);
        map(shared.org(), "abnormal_process_loss", both);

        Books processOnly = freshBooks();
        String loss = account(processOnly.org(), "5970", "Abnormal Process Loss");
        map(processOnly.org(), "abnormal_process_loss", loss);

        jdbc.sql(new String(new ClassPathResource(V828).getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .update();

        assertThat(mappedAccount(shared.org(), "unabsorbed_overhead").get("id")).isEqualTo(both);
        Map<String, Object> moved = mappedAccount(shared.org(), "abnormal_process_loss");
        assertThat(moved.get("id")).isNotEqualTo(both);
        assertThat(moved.get("code")).isEqualTo("5971");
        assertThat(moved.get("name")).isEqualTo("Abnormal Process Loss");

        Map<String, Object> recoded = mappedAccount(processOnly.org(), "abnormal_process_loss");
        assertThat(recoded.get("id")).isEqualTo(loss);
        assertThat(recoded.get("code")).isEqualTo("5971");
        assertThat(jdbc.sql("SELECT count(*) FROM \"Account\" WHERE \"organizationId\" = ? AND code = '5970'")
                .param(processOnly.org()).query(Long.class).single()).isZero();
    }
}
