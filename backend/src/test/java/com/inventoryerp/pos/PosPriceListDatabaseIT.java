package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-S113, the rules V887.10 puts in the database itself: no list is offered at a till until somebody ticks it, and an
 * approval of a till sale is written once, names who gave it, and says whether the server checked it or a till reported
 * it. They hold whatever a program above them does.
 */
class PosPriceListDatabaseIT extends ApiTestSupport {

    static final String CHECKED = "server_checked";
    static final String REPORTED = "till_reported";

    <T> T asTenant(String org, Supplier<T> body) {
        return TenantContext.run(TenantStore.user(org, null),
                () -> new TransactionTemplate(txm).execute(s -> body.get()));
    }

    /** A complete approval of the given source; {@code change} replaces single values (null clears one). */
    Map<String, Object> approval(String source, Map<String, Object> change) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("org", demoOrg);
        row.put("order", "order-" + UUID.randomUUID());
        row.put("kinds", new String[] {"price_list"});
        row.put("source", source);
        row.put("rights", true);
        row.put("approver", "manager-1");
        row.put("fingerprint", CHECKED.equals(source) ? "f".repeat(64) : null);
        row.put("device", REPORTED.equals(source) ? "device-1" : null);
        row.put("op", null);
        row.put("carried", null);
        row.putAll(change);
        return row;
    }

    int add(Map<String, Object> r) {
        return jdbc.sql("INSERT INTO \"PosSaleApproval\" (id, \"organizationId\", \"orderId\", kinds, source,"
                + " \"rightsHeld\", \"approvedById\", fingerprint, \"deviceId\", \"opId\", \"carriedFromId\","
                + " \"approvedAt\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())")
                .params(r.get("id"), r.get("org"), r.get("order"), r.get("kinds"), r.get("source"), r.get("rights"),
                        r.get("approver"), r.get("fingerprint"), r.get("device"), r.get("op"), r.get("carried"))
                .update();
    }

    static Map<String, Object> with(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    @Test
    @DisplayName("a new list is not offered at the tills until it is ticked")
    void notOfferedByDefault() {
        String code = "DBL-" + UUID.randomUUID().toString().substring(0, 8);
        String id = ok(201, "POST", "/sales/pricelists", Map.of("code", code, "name", code)).get("id").asString();
        assertThat(jdbc.sql("SELECT \"tillSelectable\" FROM \"Pricelist\" WHERE id = ?").param(id)
                .query(Boolean.class).single()).isFalse();
        ok(200, "DELETE", "/sales/pricelists/" + id, null);
    }

    @Test
    @DisplayName("an approval is written once: it is never changed and never deleted")
    void approvalsAreEvidence() {
        Map<String, Object> row = approval(CHECKED, Map.of());
        assertThat(add(row)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.sql("UPDATE \"PosSaleApproval\" SET \"approvedById\" = 'somebody-else'"
                + " WHERE id = ?").param(row.get("id")).update()).rootCause().hasMessageContaining("cannot be update");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM \"PosSaleApproval\" WHERE id = ?").param(row.get("id"))
                .update()).rootCause().hasMessageContaining("cannot be delete");
        assertThat(jdbc.sql("SELECT \"approvedById\" FROM \"PosSaleApproval\" WHERE id = ?").param(row.get("id"))
                .query(String.class).single()).isEqualTo("manager-1");
    }

    @Test
    @DisplayName("\"checked by the server\" needs a manager who held the rights and what was approved;"
            + " a report names its till")
    void whatARowMustSay() {
        for (Map<String, Object> incomplete : List.of(
                approval(CHECKED, with("approver", null)),
                approval(CHECKED, with("fingerprint", null)),
                approval(CHECKED, with("rights", false)),
                approval(REPORTED, with("device", null)),
                approval(CHECKED, with("kinds", new String[0])),
                approval("somehow", Map.of()))) {
            assertThatThrownBy(() -> add(incomplete)).rootCause().hasMessageContaining("violates check constraint");
        }
        // What a till reports is kept also when the named manager is unknown or may not approve: that is worth knowing.
        assertThat(add(approval(REPORTED, with("approver", null)))).isEqualTo(1);
        assertThat(add(approval(REPORTED, with("rights", false)))).isEqualTo(1);
    }

    @Test
    @DisplayName("a sale sent twice by a till leaves one row; the same operation number in another company is another"
            + " sale")
    void oneRowPerOperation() {
        String op = "op-" + UUID.randomUUID();
        assertThat(add(approval(REPORTED, with("op", op)))).isEqualTo(1);
        assertThatThrownBy(() -> add(approval(REPORTED, with("op", op)))).rootCause()
                .hasMessageContaining("PosSaleApproval_org_op_key");
        Map<String, Object> other = approval(REPORTED, with("op", op));
        other.put("org", otherOrg);
        assertThat(add(other)).isEqualTo(1);
    }

    @Test
    @DisplayName("the approval of a saved sale goes to one sale that takes its place, never to a second one")
    void oneSalePerApproval() {
        Map<String, Object> row = approval(CHECKED, Map.of());
        assertThat(add(row)).isEqualTo(1);
        assertThat(add(approval(CHECKED, with("carried", row.get("id"))))).isEqualTo(1);
        assertThatThrownBy(() -> add(approval(CHECKED, with("carried", row.get("id"))))).rootCause()
                .hasMessageContaining("PosSaleApproval_org_carried_key");
        assertThat(add(approval(CHECKED, Map.of()))).as("others take nobody's place").isEqualTo(1);
        assertThat(add(approval(CHECKED, Map.of()))).isEqualTo(1);
    }

    @Test
    @DisplayName("a company neither sees nor writes the approvals of another one")
    void tenantIsolation() {
        Map<String, Object> row = approval(CHECKED, Map.of());
        add(row);
        String count = "SELECT count(*) FROM \"PosSaleApproval\" WHERE id = ?";
        long own = asTenant(demoOrg, () -> jdbc.sql(count).param(row.get("id")).query(Long.class).single());
        long foreign = asTenant(otherOrg, () -> jdbc.sql(count).param(row.get("id")).query(Long.class).single());
        assertThat(own).isEqualTo(1);
        assertThat(foreign).isZero();
        assertThatThrownBy(() -> asTenant(otherOrg, () -> add(approval(CHECKED, Map.of())))).rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    @DisplayName("the offline sales review takes a missing till approval, and still no kind it does not know")
    void reviewKind() {
        String insert = "INSERT INTO \"SyncReviewItem\" (id, \"organizationId\", kind, \"documentType\", reason,"
                + " status) VALUES (?, ?, ?, 'invoice', 'test', 'resolved')";
        for (String kind : List.of("till_approval", "price_variance", "confirm_refused", "offline_cap",
                "payment_allocation")) {
            assertThat(jdbc.sql(insert).params(UUID.randomUUID().toString(), otherOrg, kind).update()).as(kind)
                    .isEqualTo(1);
        }
        assertThatThrownBy(() -> jdbc.sql(insert).params(UUID.randomUUID().toString(), otherOrg, "something_else")
                .update()).rootCause().hasMessageContaining("SyncReviewItem_kind_check");
    }
}
