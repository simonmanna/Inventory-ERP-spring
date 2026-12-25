package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.domain.Account;
import com.inventoryerp.accounting.domain.Journal;
import com.inventoryerp.accounting.domain.JournalEntry;
import com.inventoryerp.accounting.domain.JournalLine;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.shared.web.EntityJson;
import com.inventoryerp.shared.web.PageResult;
import com.inventoryerp.accounting.domain.JournalEntryStatus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manual journal entries (port of {@code journal-entry.service.ts}): list, detail, maker-checker, reverse, and the
 * control-account adjustment variant of a manual entry (V518).
 */
@Service
public class JournalEntryService {

    private final EntityManager em;
    private final PostingService posting;
    private final JdbcClient jdbc;
    private final SubledgerSources subledger;
    private final com.inventoryerp.kernel.audit.AuditService audit;

    public JournalEntryService(EntityManager em, PostingService posting, JdbcClient jdbc, SubledgerSources subledger,
            com.inventoryerp.kernel.audit.AuditService audit) {
        this.audit = audit;
        this.em = em;
        this.posting = posting;
        this.jdbc = jdbc;
        this.subledger = subledger;
    }

    /** Newest first, with {@code journal} and {@code _count.lines}; pageSize capped at 200. */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(Integer page, Integer pageSize, String search) {
        return list(page, pageSize, search, null, null, null, null);
    }

    /**
     * As {@link #list(Integer, Integer, String)}, filtered in the query by journal, status and an inclusive org-local
     * date range, so paging and the total cover every match (review 2026-11-15: the web filtered one page).
     */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(Integer page, Integer pageSize, String search, String journalId,
            String status, String from, String to) {
        int p = Math.max(1, page == null || page == 0 ? 1 : page);
        int ps = Math.min(200, Math.max(1, pageSize == null || pageSize == 0 ? 25 : pageSize));
        List<String> conditions = new ArrayList<>(List.of("e.organizationId = :org"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("org", TenantContext.organizationId());
        if (search != null && !search.isEmpty()) {
            conditions.add("(lower(e.entryNumber) like :q escape '\\' or lower(e.description) like :q escape '\\')");
            params.put("q", "%" + BaseCrudService.escapeLike(search.toLowerCase()) + "%");
        }
        if (journalId != null && !journalId.isBlank()) {
            conditions.add("e.journalId = :journal");
            params.put("journal", journalId);
        }
        if (status != null && !status.isBlank()) {
            JournalEntryStatus s;
            try {
                s = JournalEntryStatus.fromValue(status);
            } catch (RuntimeException ex) {
                s = null;
            }
            if (s == null) {
                throw ApiException.badRequest("status must be one of the following values: draft, posted, reversed");
            }
            conditions.add("e.status = :status");
            params.put("status", s);
        }
        ZoneId zone = (from != null && !from.isBlank()) || (to != null && !to.isBlank()) ? AccountingDay.zone(jdbc) : null;
        try {
            Instant f = LedgerQueries.date(from, zone);
            Instant t = LedgerQueries.dateEnd(to, zone);
            if (f != null) {
                conditions.add("e.postingDate >= :from");
                params.put("from", f);
            }
            if (t != null) {
                conditions.add("e.postingDate <= :to");
                params.put("to", t);
            }
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("from and to must be ISO 8601 dates");
        }
        String where = " where " + String.join(" and ", conditions);
        var q = em.createQuery("select e from JournalEntry e" + where + " order by e.postingDate desc", JournalEntry.class);
        var c = em.createQuery("select count(e) from JournalEntry e" + where, Long.class);
        params.forEach((k, v) -> {
            q.setParameter(k, v);
            c.setParameter(k, v);
        });
        List<JournalEntry> rows = q.setFirstResult((p - 1) * ps).setMaxResults(ps).getResultList();
        Map<Object, Long> counts = BaseCrudService.countBy(em, "JournalLine", "journalEntryId", BaseCrudService.ids(rows));
        List<Map<String, Object>> data = rows.stream().map(e -> {
            Map<String, Object> m = PostingService.json(e);
            m.put("journal", EntityJson.of(em.find(Journal.class, e.getJournalId())));
            m.put("_count", Map.of("lines", counts.getOrDefault(e.getId(), 0L)));
            return m;
        }).toList();
        return PageResult.of(data, p, ps, c.getSingleResult());
    }

    /** Entry with {@code journal} and {@code lines[].account}; {@code null} when not found. */
    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        JournalEntry e = em.createQuery("select e from JournalEntry e where e.id = :id and e.organizationId = :org",
                        JournalEntry.class)
                .setParameter("id", id).setParameter("org", TenantContext.organizationId())
                .getResultList().stream().findFirst().orElse(null);
        if (e == null) {
            return null;
        }
        Map<String, Object> m = PostingService.json(e);
        m.put("journal", EntityJson.of(em.find(Journal.class, e.getJournalId())));
        List<JournalLine> lines = em.createQuery("select l from JournalLine l where l.journalEntryId = :id"
                + " order by l.lineNumber asc", JournalLine.class).setParameter("id", id).getResultList();
        Map<String, Map<String, Object>> partners = partners(lines);
        m.put("lines", lines.stream().map(l -> {
            Map<String, Object> lm = EntityJson.of(l);
            lm.put("account", EntityJson.of(em.find(Account.class, l.getAccountId())));
            if (l.getPartnerId() != null) {
                // Additive (control-account policy): who a control-account line belongs to.
                lm.put("partner", partners.get(l.getPartnerId()));
            }
            return lm;
        }).toList());
        // Additive (document reversals, owner decision 2026-11-17; every refused source since finance readiness audit
        // A2): the document or process an entry belongs to, so the web hides the generic Reverse and names the action.
        SubledgerSources.SourceDocument source = subledger.resolve(id);
        if (source != null) {
            m.put("sourceDocument", source.toMap());
        }
        return m;
    }

    /** {@code id, code, name} of the partners the lines name, by id (this organization only). */
    private Map<String, Map<String, Object>> partners(List<JournalLine> lines) {
        List<String> ids = lines.stream().map(JournalLine::getPartnerId).filter(java.util.Objects::nonNull).distinct()
                .toList();
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT id, code, name FROM \"Partner\" WHERE \"organizationId\" = ? AND id = ANY(?::text[])")
                .params(TenantContext.organizationId(), ids.toArray(String[]::new))
                .query((rs, n) -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("id", rs.getString("id"));
                    p.put("code", rs.getString("code"));
                    p.put("name", rs.getString("name"));
                    out.put(rs.getString("id"), p);
                    return p;
                }).list();
        return out;
    }

    /** Maker: stage a manual entry as a draft. */
    public Map<String, Object> createManual(String journalCode, Instant date, String description, String branchId,
            String costCenterId, List<PostingRequest.Line> lines) {
        return createManual(journalCode, date, description, branchId, costCenterId, lines, null, null);
    }

    /**
     * Maker: stage a manual entry as a draft; {@code controlAdjustment = true} stages a control-account adjustment
     * (owner decision, control-account policy) with its mandatory {@code controlAdjustmentReason}, see
     * {@link PostingService#stageDraft(PostingRequest, String)}. A reason without the flag is refused.
     */
    public Map<String, Object> createManual(String journalCode, Instant date, String description, String branchId,
            String costCenterId, List<PostingRequest.Line> lines, Boolean controlAdjustment,
            String controlAdjustmentReason) {
        boolean adjustment = Boolean.TRUE.equals(controlAdjustment);
        String reason = controlAdjustmentReason == null ? null : controlAdjustmentReason.strip();
        if (adjustment && (reason == null || reason.isEmpty())) {
            throw ApiException.badRequest("A control-account adjustment requires a reason (controlAdjustmentReason)");
        }
        if (!adjustment && reason != null && !reason.isEmpty()) {
            throw ApiException.badRequest("controlAdjustmentReason is only allowed with controlAdjustment = true");
        }
        return posting.stageDraft(new PostingRequest(journalCode, date, description, null, null, null, null, null, null,
                branchId, costCenterId, null, lines), adjustment ? reason : null);
    }

    /**
     * Posts a manual draft. Wave D (D5): one transaction with its audit row (Wave C, C5). Before, the draft was posted
     * and committed first and the audit row was written afterwards on its own, where a failure was only logged.
     */
    @Transactional
    public Map<String, Object> post(String id) {
        Map<String, Object> out = posting.postDraft(id);
        audit.recordInTx(com.inventoryerp.kernel.audit.AuditService.AuditInput.of("JournalEntry", id, "post",
                null, com.inventoryerp.kernel.common.Obj.of("entryNumber", out.get("entryNumber"))));
        return out;
    }

    /**
     * Discards a draft (finance readiness audit B5): only its author, or a user who may post journal entries (the
     * checker), may discard it, and the discard is audited with what the draft held.
     */
    @org.springframework.transaction.annotation.Transactional
    public void discard(String id) {
        Map<String, Object> draft = jdbc.sql("SELECT e.\"entryNumber\", e.description, e.\"postingDate\","
                        + " e.status::text AS status, e.\"createdBy\", (SELECT sum(l.\"baseDebit\") FROM \"JournalLine\" l"
                        + " WHERE l.\"journalEntryId\" = e.id) AS total FROM \"JournalEntry\" e WHERE e.id = ? AND"
                        + " e.\"organizationId\" = ? FOR UPDATE OF e").params(id, TenantContext.organizationId())
                .query().listOfRows().stream().findFirst().orElse(null);
        if (draft != null && "draft".equals(draft.get("status"))) {
            String author = (String) draft.get("createdBy");
            String me = TenantContext.userId();
            // Wave C (C8): a draft with no author (made by the system) is discarded only by someone who can post
            boolean own = author != null && author.equals(me);
            if (!own && !TenantContext.has(com.inventoryerp.kernel.security.Permissions.JOURNAL_ENTRY__POST)) {
                throw ApiException.forbidden("Only the author of draft " + (draft.get("entryNumber") != null
                        ? draft.get("entryNumber") : id) + ", or a user who can post journal entries, may discard it");
            }
        }
        posting.discardDraft(id);
        Map<String, Object> old = new java.util.LinkedHashMap<>(draft);
        old.remove("status");
        audit.recordInTx(com.inventoryerp.kernel.audit.AuditService.AuditInput.of("JournalEntry", id, "delete", old,
                null));
    }

    /**
     * The generic reversal ({@code POST /journal-entries/{id}/reverse}). It accepts manual entries and allow-listed
     * sources only (finance readiness audit A2, {@link SubledgerSources}): an entry posted by a sub-ledger document,
     * a period close, a VAT settlement, an FX revaluation or any other process — or the reversal of one — is refused
     * with the action that reverses it; those workflows reverse their own entries through {@link PostingService#reverse}
     * directly. Reversing a control-account adjustment needs {@code journal_entry:control_adjust}.
     */
    @Transactional
    public Map<String, Object> reverse(String id, Instant date, String description) {
        subledger.assertGenericReversible(id);
        if (sod != null) {
            java.util.List<String> makers = new java.util.ArrayList<>();
            jdbc.sql("SELECT \"createdBy\", \"postedBy\" FROM \"JournalEntry\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(id, TenantContext.organizationId()).query().listOfRows().forEach(r -> {
                        makers.add((String) r.get("createdBy"));
                        makers.add((String) r.get("postedBy"));
                    });
            sod.assertSeparated(com.inventoryerp.kernel.approvals.SegregationOfDutiesService.JOURNAL_REVERSAL,
                    "JournalEntry", id, makers);
        }
        Map<String, Object> out = posting.reverse(id, date, description);
        // Wave C (C5): a manual reversal is audited (only control-account adjustments were)
        audit.recordWithCommand(com.inventoryerp.kernel.audit.AuditService.AuditInput.of("JournalEntry", id, "cancel",
                null, com.inventoryerp.kernel.common.Obj.of("action", "reverse", "reversalId", out.get("id"), "date",
                        date, "description", description)));
        return out;
    }
    /** Wave C (C5): separation of duties (optional, so unit tests may build the service without it). */
    private com.inventoryerp.kernel.approvals.SegregationOfDutiesService sod;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSod(com.inventoryerp.kernel.approvals.SegregationOfDutiesService sod) {
        this.sod = sod;
    }

}
