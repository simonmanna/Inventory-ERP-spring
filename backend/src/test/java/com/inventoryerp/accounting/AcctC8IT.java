package com.inventoryerp.accounting;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.support.AccountingFixtures;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Accounting readiness Wave C, step C8 (hygiene): an approved foreign-currency draft and a reversal carry a rate
 * snapshot; a draft with no author is discarded only by someone who can post.
 */
class AcctC8IT extends AccountingFixtures {

    @Autowired
    PostingService engine;

    private String stageForeign(Books b, String currency, String maker) {
        String revenue = account(b.org(), accountCodeOfSection(b.org(), "revenue"));
        // not cash: a fresh organisation's 1100 may be held in another currency
        String other = account(b.org(), accountCodeOfCategory(b.org(), "current_liability"));
        List<PostingRequest.Line> lines = List.of(
                new PostingRequest.Line(other, new BigDecimal("10"), null, null, "C8", null, null, null),
                new PostingRequest.Line(revenue, null, new BigDecimal("10"), null, "C8", null, null, null));
        Map<String, Object> draft = inTenant(b.org(), maker, () -> engine.stageDraft(new PostingRequest("GEN",
                Instant.parse(today() + "T10:00:00Z"), "C8 foreign draft", currency, null, null, null, null, null,
                null, null, null, lines)));
        return (String) draft.get("id");
    }

    private long snapshots(String entryId) {
        return jdbc.sql("SELECT count(*) FROM \"JournalEntryFxRate\" WHERE \"journalEntryId\" = ?").param(entryId)
                .query(Long.class).single();
    }

    @Test
    @DisplayName("an approved foreign draft records its rate (source document); its reversal copies the snapshot")
    void draftAndReversalSnapshots() {
        Books b = freshBooks();
        String ccy = testCurrency();
        assertThat(rate(b, ccy, baseCurrency(b.org()), today(), "2.5").status()).isBetween(200, 201);
        String maker = UUID.randomUUID().toString();
        String draft = stageForeign(b, ccy, maker);
        assertThat(snapshots(draft)).isZero();
        Res posted = moneyAs(b, "POST", "/journal-entries/" + draft + "/post", null);
        assertThat(posted.status()).as(posted.raw().body()).isBetween(200, 201);
        Map<String, Object> snap = jdbc.sql("SELECT \"fromCode\", \"toCode\", rate, source FROM \"JournalEntryFxRate\""
                + " WHERE \"journalEntryId\" = ?").param(draft).query().singleRow();
        assertThat(snap.get("fromCode")).isEqualTo(ccy);
        assertThat(snap.get("toCode")).isEqualTo(baseCurrency(b.org()));
        assertThat((BigDecimal) snap.get("rate")).isEqualByComparingTo("2.5");
        assertThat(snap.get("source")).isEqualTo("document");

        Res reversed = moneyAs(b, "POST", "/journal-entries/" + draft + "/reverse", null);
        assertThat(reversed.status()).as(reversed.raw().body()).isEqualTo(200);
        assertThat(snapshots(reversed.body().get("id").asString())).isEqualTo(1);
    }

    @Test
    @DisplayName("a draft with no author is discarded only by a user who can post journal entries")
    void authorlessDraftDiscard() {
        Books b = freshBooks();
        String draft = stageForeign(b, null, null);
        assertThat(jdbc.sql("SELECT \"createdBy\" FROM \"JournalEntry\" WHERE id = ?").param(draft).query()
                .singleRow().get("createdBy")).isNull();
        String role = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, \"isSystem\", permissions, \"updatedAt\")"
                + " VALUES (?, ?, ?, false, ?, now())").params(role, b.org(), "C8 " + role,
                new String[] {"journal_entry:read", "journal_entry:create"}).update();
        String email = "c8-" + role.substring(0, 8) + "@" + b.code() + ".test";
        createUser(b.org(), email, "C8user@12345", role);
        String clerk = login(b.code(), email, "C8user@12345");
        Res refused = call("DELETE", "/journal-entries/" + draft, null, clerk);
        assertThat(refused.status()).as(refused.raw().body()).isEqualTo(403);
        Res allowed = as(b, "DELETE", "/journal-entries/" + draft, null);
        assertThat(allowed.status()).as(allowed.raw().body()).isBetween(200, 204);
    }
}
