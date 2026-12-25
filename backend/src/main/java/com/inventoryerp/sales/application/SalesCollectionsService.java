package com.inventoryerp.sales.application;

import com.inventoryerp.invoicing.application.SourceRef;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.credit.application.CreditService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.InvoiceService;
import com.inventoryerp.invoicing.application.InvoiceService.InvoiceInput;
import com.inventoryerp.invoicing.application.StatementService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import com.inventoryerp.kernel.common.BusinessZone;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Collections (ADR-S011 phase S8; roadmap 1.6): dunning levels and runs, promises to pay, the collections worklist and
 * statement runs.
 *
 * <p>A dunning run takes, per customer, the oldest overdue posted invoice, picks the highest active level whose
 * {@code daysOverdue} it reaches, and — unless an open promise to pay covers today, or that level was already sent
 * since the customer last reached it — records an entry, e-mails the reminder with the statement PDF (or marks a letter
 * to print), raises a draft late-fee invoice when the level has a fee, and puts the customer on credit hold when the
 * level says so.
 *
 * <p>Old debts wait while the company is still moving from its old books (ADR-S108, {@link OpeningDocument#waits}): no
 * reminder, fee or hold looks at them, they are not on the worklist, and no statement run writes to such a customer. The
 * follow-up card shows them, and says that they wait.
 */
@Service
public class SalesCollectionsService {

    private final SalesDb db;
    private final StatementService statements;
    private final NotificationsService notifications;
    private final InvoiceService invoices;
    private final AccountResolverService accounts;
    private final CreditService credit;
    private final AuditService audit;

    private SalesAccess access;

    @org.springframework.beans.factory.annotation.Autowired
    void setAccess(SalesAccess access) {
        this.access = access;
    }

    public SalesCollectionsService(SalesDb db, StatementService statements, NotificationsService notifications,
            InvoiceService invoices, AccountResolverService accounts, CreditService credit, AuditService audit) {
        this.db = db;
        this.statements = statements;
        this.notifications = notifications;
        this.invoices = invoices;
        this.accounts = accounts;
        this.credit = credit;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ levels

    @Transactional(readOnly = true)
    public List<Map<String, Object>> levels() {
        return db.rows("SELECT * FROM \"DunningLevel\" WHERE \"organizationId\" = ? ORDER BY sequence", org());
    }

    @Transactional
    public Map<String, Object> saveLevel(String id, Map<String, Object> in) {
        Map<String, Object> d = new LinkedHashMap<>();
        if (id == null || in.containsKey("sequence")) {
            int seq = in.get("sequence") instanceof Number n ? n.intValue() : 0;
            if (seq <= 0) {
                throw ApiException.badRequest("sequence must be positive");
            }
            d.put("sequence", seq);
        }
        if (id == null || in.containsKey("daysOverdue")) {
            int days = in.get("daysOverdue") instanceof Number n ? n.intValue() : -1;
            if (days < 0) {
                throw ApiException.badRequest("daysOverdue must not be less than 0");
            }
            d.put("daysOverdue", days);
        }
        for (String k : List.of("name", "subject", "body")) {
            if (id == null || in.containsKey(k)) {
                if (blank(str(in.get(k)))) {
                    throw ApiException.badRequest(k + " should not be empty");
                }
                d.put(k, str(in.get(k)));
            }
        }
        if (in.containsKey("channel")) {
            String c = str(in.get("channel"));
            if (!Set.of("email", "letter", "none").contains(c)) {
                throw ApiException.badRequest("channel must be one of: email, letter, none");
            }
            d.put("channel", c);
        }
        if (in.containsKey("feeAmount")) {
            BigDecimal f = dec(in.get("feeAmount"));
            if (f.signum() < 0) {
                throw ApiException.badRequest("feeAmount must not be less than 0");
            }
            d.put("feeAmount", f);
        }
        for (String k : List.of("setCreditHold", "isActive")) {
            if (in.containsKey(k)) {
                d.put(k, Boolean.TRUE.equals(in.get(k)));
            }
        }
        Map<String, Object> row;
        try {
            if (id == null) {
                row = db.insert("DunningLevel", d);
            } else {
                db.require("DunningLevel", id, "Dunning level not found");
                row = db.patch("DunningLevel", id, d, true);
            }
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw ApiException.conflict("A dunning level with this sequence already exists");
        }
        audit.recordWithCommand(AuditInput.of("DunningLevel", str(row.get("id")), id == null ? "create" : "update", null, in));
        return row;
    }

    // ------------------------------------------------------------------ run

    /** Run dunning as of {@code asOf} (default today). */
    @Transactional
    public Map<String, Object> run(LocalDate asOfIn, String trigger) {
        access.assertAllBranches();
        LocalDate asOf = asOfIn == null ? BusinessZone.today() : asOfIn;
        List<Map<String, Object>> levels = db.rows("SELECT * FROM \"DunningLevel\" WHERE \"organizationId\" = ? AND"
                + " \"isActive\" ORDER BY \"daysOverdue\" DESC, sequence DESC", org());
        if (levels.isEmpty()) {
            throw ApiException.badRequest("Configure at least one active dunning level first");
        }
        // SF-35: a manual run during the scheduled one (or a double click) charged fees and sent reminders twice; runs of
        // one organization queue here and the second sees the first one's entries.
        db.jdbc().sql("SELECT pg_advisory_xact_lock(hashtext('sales-dunning:' || ?))").param(org()).query().singleRow();
        expirePromises(asOf);
        String runId = SalesDb.newId();
        db.update("INSERT INTO \"DunningRun\" (id, \"organizationId\", \"runDate\", trigger, \"createdById\") VALUES (?, ?, ?,"
                + " ?, ?)", runId, org(), asOf, trigger, user());
        int entries = 0;
        int skipped = 0;
        // A customer overdue in two currencies gets one entry (and one reminder) per currency, but one fee and hold.
        Set<String> charged = new java.util.HashSet<>();
        for (Map<String, Object> c : overdueCustomers(asOf)) {
            String partnerId = str(c.get("partnerId"));
            int days = ((Number) c.get("maxDays")).intValue();
            Map<String, Object> level = levels.stream().filter(l -> ((Number) l.get("daysOverdue")).intValue() <= days)
                    .findFirst().orElse(null);
            if (level == null) {
                continue;
            }
            if (db.count("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"followupExcluded\"", List.of(partnerId)) > 0) {
                skipped++;
                continue;
            }
            if (db.count("SELECT count(*) FROM \"PromiseToPay\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND"
                    + " status = 'open' AND \"promisedDate\" >= ?", List.of(org(), partnerId, asOf)) > 0) {
                skipped++;
                continue;
            }
            // only reminders sent since the oldest invoice now overdue fell due count (a settled customer restarts at 1)
            Map<String, Object> last = db.row("SELECT \"levelSequence\", \"createdAt\" FROM \"DunningEntry\" WHERE"
                    + " \"organizationId\" = ? AND \"partnerId\" = ? AND \"createdAt\" >= ? AND (\"currencyCode\" IS NULL OR"
                    + " \"currencyCode\" = ?) ORDER BY \"createdAt\" DESC LIMIT 1", org(), partnerId, c.get("oldestDue"),
                    c.get("currencyCode"));
            int seq = ((Number) level.get("sequence")).intValue();
            if (last != null && ((Number) last.get("levelSequence")).intValue() >= seq) {
                skipped++;
                continue;
            }
            entries++;
            entry(runId, c, level, asOf, charged.add(partnerId));
        }
        db.update("UPDATE \"DunningRun\" SET entries = ?, skipped = ? WHERE id = ?"
                + " AND \"organizationId\" = ?", entries, skipped, runId, org());
        audit.recordWithCommand(AuditInput.of("DunningRun", runId, "create", null, Obj.of("entries", entries, "skipped", skipped)));
        return run(runId);
    }

    /**
     * Overdue customers per currency (sales readiness INV-12): residuals of one currency only, net of the customer's
     * open credit in that currency (posted credit notes not yet used, receipts not yet allocated). A customer whose
     * credit covers what is overdue is not chased. A document without a currency is in the organisation's base currency,
     * and the entry always carries the code (a base-currency entry must not read as a pre-V679 all-currency one). Old
     * debts that wait are left out.
     */
    private List<Map<String, Object>> overdueCustomers(LocalDate asOf) {
        return db.rows("""
                WITH od AS (
                SELECT d."partnerId", upper(COALESCE(NULLIF(d."currencyId", ''), g."currencyCode")) AS cur, p.name, p.email,
                       COALESCE(sum(d."amountResidual"), 0) AS gross,
                       max((?::date - company_day(d."dueDate"))) AS "maxDays",
                       min(d."dueDate") AS "oldestDue",
                       jsonb_agg(jsonb_build_object('id', d.id, 'number', d."documentNumber", 'dueDate', company_day(d."dueDate"),
                           'residual', d."amountResidual", 'currency', d."currencyId") ORDER BY d."dueDate") AS invoices
                  FROM "Document" d JOIN "Partner" p ON p.id = d."partnerId"
                  JOIN "Organization" g ON g.id = d."organizationId"
                 WHERE d."organizationId" = ? AND d."documentType"::text IN ('sales_invoice', 'debit_note')
                   AND d.status::text = 'posted' AND d."amountResidual" > 0 AND company_day(d."dueDate") < ?::date
                   AND NOT {waits}
                 GROUP BY d."partnerId", upper(COALESCE(NULLIF(d."currencyId", ''), g."currencyCode")), p.name, p.email)
                SELECT od."partnerId", od.cur AS "currencyCode", od.name, od.email, od."maxDays", od."oldestDue",
                       od.invoices,
                       od.gross - COALESCE((SELECT sum(c."amountResidual") FROM "Document" c WHERE c."organizationId" = ?
                           AND c."partnerId" = od."partnerId" AND c."documentType"::text = 'credit_note'
                           AND c.status::text = 'posted' AND c."amountResidual" > 0
                           AND upper(COALESCE(NULLIF(c."currencyId", ''), (SELECT g."currencyCode" FROM "Organization" g
                               WHERE g.id = c."organizationId"))) = od.cur), 0)
                                - COALESCE((SELECT sum(y."unallocatedAmount") FROM "Payment" y WHERE y."organizationId" = ?
                           AND y."partnerId" = od."partnerId" AND y.direction::text = 'inbound'
                           AND y.status::text = 'posted' AND y."unallocatedAmount" > 0
                           AND upper(COALESCE(NULLIF(y."currencyId", ''), (SELECT g."currencyCode" FROM "Organization" g
                               WHERE g.id = y."organizationId"))) = od.cur), 0) AS overdue
                  FROM od""".replace("{waits}", OpeningDocument.waits("d")), asOf, org(), asOf, org(), org()).stream()
                .filter(c -> dec(c.get("overdue")).signum() > 0).toList();
    }

    private void entry(String runId, Map<String, Object> c, Map<String, Object> level, LocalDate asOf,
            boolean firstForCustomer) {
        String partnerId = str(c.get("partnerId"));
        String entryId = SalesDb.newId();
        String channel = str(level.get("channel"));
        String delivery = "none";
        String recipient = null;
        String error = null;
        String body = render(str(level.get("body")), c);
        String subject = render(str(level.get("subject")), c);
        if ("email".equals(channel)) {
            recipient = str(c.get("email"));
            if (blank(recipient)) {
                delivery = "letter";
                error = "No e-mail on file — print the letter";
            } else {
                // INV-12: the statement is rendered now (same data as the entry) but the e-mail leaves only after the
                // run commits; its outcome is written back to the entry then. A statement would ask for the old debts
                // that wait too, so such a customer gets the reminder without it.
                delivery = "queued";
                sendAfterCommit(entryId, recipient, subject, body, hasOldDebtsThatWait(partnerId) ? null
                        : statements.pdf("ar", partnerId, null, asOf.toString()));
            }
        } else if ("letter".equals(channel)) {
            delivery = "letter";
        }
        String feeInvoiceId = null;
        BigDecimal fee = dec(level.get("feeAmount"));
        if (fee.signum() > 0 && firstForCustomer) {
            String feeAccount = accounts.ensureByCode("4290", "Late Payment Fees", "other_income", "dunning_fee_income");
            Map<String, Object> inv = invoices.create(new InvoiceInput(partnerId, asOf.toString(), null, null, null, null,
                    null, null, null, null, null, null, "Dunning " + level.get("name"), null, null, null,
                    "Late payment fee — " + level.get("name"), List.of(LineInput.of(null, feeAccount, "Late payment fee ("
                            + level.get("name") + ")", BigDecimal.ONE, fee, null, null, null))), new SourceRef.CollectionsFee(entryId));
            feeInvoiceId = str(inv.get("id"));
        }
        boolean hold = firstForCustomer && Boolean.TRUE.equals(level.get("setCreditHold"));
        if (hold) {
            credit.setHold(partnerId, true, "Dunning level " + level.get("sequence") + " (" + level.get("name") + ")");
        }
        db.update("INSERT INTO \"DunningEntry\" (id, \"organizationId\", \"runId\", \"partnerId\", \"levelId\","
                + " \"levelSequence\", \"overdueAmount\", \"maxDaysOverdue\", invoices, channel, delivery, recipient,"
                + " \"feeInvoiceId\", \"creditHoldSet\", error, \"currencyCode\") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?,"
                + " ?, ?, ?, ?, ?)", entryId, org(), runId, partnerId, level.get("id"), level.get("sequence"),
                dec(c.get("overdue")), ((Number) c.get("maxDays")).intValue(), str(c.get("invoices")), channel, delivery,
                recipient, feeInvoiceId, hold, error, c.get("currencyCode"));
    }

    private boolean hasOldDebtsThatWait(String partnerId) {
        return db.count("SELECT count(*) FROM \"Document\" d WHERE d.\"organizationId\" = ? AND d.\"partnerId\" = ? AND"
                + " d.status::text = 'posted' AND d.\"amountResidual\" > 0 AND " + OpeningDocument.waits("d"),
                List.of(org(), partnerId)) > 0;
    }

    /**
     * Send a reminder once the run committed, then record sent / logged / failed on its entry (own transaction).
     *
     * @param pdf the statement to attach, or null
     */
    private void sendAfterCommit(String entryId, String to, String subject, String body, byte[] pdf) {
        String orgId = org();
        Runnable send = () -> {
            String delivery;
            String error = null;
            try {
                delivery = notifications.sendExternalEmail(to, subject, body, pdf == null ? null
                        : new NotificationsService.Attachment("statement.pdf", "application/pdf", pdf)) ? "sent"
                                : "logged";
            } catch (RuntimeException e) {
                delivery = "failed";
                error = e.getMessage();
            }
            String d = delivery;
            String err = error;
            afterCommitTx.executeWithoutResult(st -> db.jdbc().sql("UPDATE \"DunningEntry\" SET delivery = ?, error = ?"
                    + " WHERE id = ? AND \"organizationId\" = ?").params(d, err, entryId, orgId).update());
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            send.run();
                        }
                    });
        } else {
            send.run();
        }
    }

    private org.springframework.transaction.support.TransactionTemplate afterCommitTx;

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactions(org.springframework.transaction.PlatformTransactionManager txm) {
        this.afterCommitTx = new org.springframework.transaction.support.TransactionTemplate(txm);
        this.afterCommitTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static String render(String template, Map<String, Object> c) {
        String cur = blank(str(c.get("currencyCode"))) ? "" : str(c.get("currencyCode")) + " ";
        return template.replace("{{customer}}", str(c.get("name"))).replace("{{amount}}", cur + dec(c.get("overdue"))
                .stripTrailingZeros().toPlainString()).replace("{{days}}", String.valueOf(c.get("maxDays")));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> run(String runId) {
        Map<String, Object> r = db.row("SELECT * FROM \"DunningRun\" WHERE id = ?"
                + " AND \"organizationId\" = ?", runId, org());
        if (r == null) {
            throw ApiException.notFound("Dunning run not found");
        }
        r.put("entries", db.rows("SELECT e.*, p.name AS \"partnerName\", l.name AS \"levelName\" FROM \"DunningEntry\" e"
                + " JOIN \"Partner\" p ON p.id = e.\"partnerId\" JOIN \"DunningLevel\" l ON l.id = e.\"levelId\" WHERE"
                + " e.\"runId\" = ? ORDER BY e.\"overdueAmount\" DESC", runId));
        return r;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> runs() {
        return db.rows("SELECT * FROM \"DunningRun\" WHERE \"organizationId\" = ? ORDER BY \"createdAt\" DESC LIMIT 100",
                org());
    }

    // ------------------------------------------------------------------ promises to pay

    @Transactional
    public Map<String, Object> promise(Map<String, Object> in) {
        String partnerId = str(in.get("partnerId"));
        if (partnerId == null || !db.exists("Partner", partnerId)) {
            throw ApiException.notFound("Partner not found");
        }
        BigDecimal amount = dec(in.get("amount"));
        if (amount.signum() <= 0) {
            throw ApiException.badRequest("amount must be greater than 0");
        }
        LocalDate date = SalesDb.date(str(in.get("promisedDate")));
        if (date == null || date.isBefore(BusinessZone.today())) {
            throw ApiException.badRequest("promisedDate must be today or later");
        }
        String id = SalesDb.newId();
        db.update("INSERT INTO \"PromiseToPay\" (id, \"organizationId\", \"partnerId\", amount, \"promisedDate\", notes,"
                + " \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?)", id, org(), partnerId, amount, date, str(in.get("notes")),
                user());
        audit.recordWithCommand(AuditInput.of("PromiseToPay", id, "create", null, in));
        return db.row("SELECT * FROM \"PromiseToPay\" WHERE id = ? AND \"organizationId\" = ?", id, org());
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> promises(String partnerId) {
        return db.rows("SELECT t.*, p.name AS \"partnerName\" FROM \"PromiseToPay\" t JOIN \"Partner\" p ON p.id ="
                + " t.\"partnerId\" WHERE t.\"organizationId\" = ? AND (?::text IS NULL OR t.\"partnerId\" = ?) ORDER BY"
                + " t.\"promisedDate\" DESC", org(), partnerId, partnerId);
    }

    @Transactional
    public Map<String, Object> cancelPromise(String id) {
        db.require("PromiseToPay", id, "Promise not found");
        db.update("UPDATE \"PromiseToPay\" SET status = 'cancelled', \"resolvedAt\" = now() WHERE id = ? AND status ="
                + " 'open'", id);
        return db.row("SELECT * FROM \"PromiseToPay\" WHERE id = ? AND \"organizationId\" = ?", id, org());
    }

    /** Promises past their date: kept when the customer's receipts since the promise reach the amount, else broken. */
    @Transactional
    public int expirePromises(LocalDate asOf) {
        int n = 0;
        for (Map<String, Object> t : db.rows("SELECT * FROM \"PromiseToPay\" WHERE \"organizationId\" = ? AND status = 'open'"
                + " AND \"promisedDate\" < ?", org(), asOf)) {
            BigDecimal paid = dec(db.row("SELECT COALESCE(sum(amount), 0) AS paid FROM \"Payment\" WHERE \"organizationId\" ="
                    + " ? AND \"partnerId\" = ? AND direction::text = 'inbound' AND status::text = 'posted' AND"
                    + " \"createdAt\" >= ? AND \"paymentMethod\" <> 'customer_deposit'", org(), t.get("partnerId"),
                    t.get("paidSince")).get("paid"));
            db.update("UPDATE \"PromiseToPay\" SET status = ?, \"resolvedAt\" = now() WHERE id = ?"
                    + " AND \"organizationId\" = ?", paid.compareTo(dec(t.get(
                    "amount"))) >= 0 ? "kept" : "broken", t.get("id"), org());
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ worklist / statements

    /**
     * Customers with open receivables by aging bucket, salesperson, last dunning level, open promise, hold. SF-14: in the
     * company currency (each invoice at its own rate), so foreign and local invoices add up. Old debts that wait are not
     * for collecting yet, so they are left out.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> worklist(Map<String, String> p) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String extra = "";
        if (!blank(p.get("salespersonId"))) {
            extra += " AND pa.\"salespersonId\" = ?";
            params.add(p.get("salespersonId"));
        }
        if (!blank(p.get("branchId"))) {
            extra += " AND d.\"branchId\" = ?";
            params.add(p.get("branchId"));
        }
        extra += access.branchClause("d.\"branchId\"", params);
        List<Map<String, Object>> rows = db.rows("""
                SELECT d."partnerId", pa.name AS "partnerName", pa."creditHold", pa."salespersonId",
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)), 0) AS open,
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)) FILTER (WHERE d."dueDate" IS NULL OR company_day(d."dueDate") >= company_today()), 0) AS "current",
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)) FILTER (WHERE company_today() - company_day(d."dueDate") BETWEEN 1 AND 30), 0) AS d30,
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)) FILTER (WHERE company_today() - company_day(d."dueDate") BETWEEN 31 AND 60), 0) AS d60,
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)) FILTER (WHERE company_today() - company_day(d."dueDate") BETWEEN 61 AND 90), 0) AS d90,
                       COALESCE(sum(d."amountResidual" * COALESCE(NULLIF(d."exchangeRate", 0), 1)) FILTER (WHERE company_today() - company_day(d."dueDate") > 90), 0) AS over90,
                       (SELECT e."levelSequence" FROM "DunningEntry" e WHERE e."partnerId" = d."partnerId"
                          ORDER BY e."createdAt" DESC LIMIT 1) AS "lastLevel",
                       (SELECT max(e."createdAt") FROM "DunningEntry" e WHERE e."partnerId" = d."partnerId") AS "lastDunnedAt",
                       (SELECT t."promisedDate" FROM "PromiseToPay" t WHERE t."partnerId" = d."partnerId" AND t.status = 'open'
                          ORDER BY t."promisedDate" LIMIT 1) AS "promisedDate"
                  FROM "Document" d JOIN "Partner" pa ON pa.id = d."partnerId"
                 WHERE d."organizationId" = ? AND d."documentType"::text IN ('sales_invoice', 'debit_note')
                   AND d.status::text = 'posted' AND d."amountResidual" > 0 AND NOT\s""" + OpeningDocument.waits("d")
                + extra + " " + """
                 GROUP BY d."partnerId", pa.name, pa."creditHold", pa."salespersonId"
                 ORDER BY over90 DESC, d90 DESC, d60 DESC, open DESC""", params);
        String bucket = p.get("bucket");
        if (!blank(bucket)) {
            rows.removeIf(r -> dec(r.get(bucket)).signum() <= 0);
        }
        return rows;
    }

    // ------------------------------------------------------------------ per-customer follow-up (customer page)

    private static final Set<String> FOLLOWUP_KEYS = Set.of("followupLevelId", "followupNextReminder",
            "followupResponsibleId", "followupExcluded", "followupNote", "promisedDate", "promiseNote");

    /**
     * The customer's follow-up card: status, plan level (stated or suggested by days overdue), next reminder,
     * responsible, amounts due / overdue, the open promise to pay, exclusion flag and the open receivable lines. Old debts
     * that wait are in the amounts and marked in the lines ({@code oldDebts}, only when there are any), but ask for no
     * action and suggest no level.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> followup(String partnerId) {
        Map<String, Object> p = db.row("SELECT id, name, \"followupLevelId\", \"followupNextReminder\","
                + " \"followupResponsibleId\", \"followupExcluded\", \"followupNote\" FROM \"Partner\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", partnerId, org());
        if (p == null) {
            throw ApiException.notFound("Partner not found");
        }
        List<Object> lineParams = new ArrayList<>(List.of(org(), partnerId));
        String lineScope = access.branchClause("d.\"branchId\"", lineParams);
        List<Map<String, Object>> lines = db.rows("""
                SELECT d.id, d."documentNumber", d."documentType"::text AS "documentType", d."issueDate", d."dueDate",
                       CASE WHEN d."documentType"::text = 'credit_note' THEN -d."amountResidual" ELSE d."amountResidual" END
                           AS balance,
                       COALESCE(b.name, o.name) AS company, {waits} AS "oldDebt"
                  FROM "Document" d
                  LEFT JOIN "Branch" b ON b.id = d."branchId"
                  LEFT JOIN "Organization" o ON o.id = d."organizationId"
                 WHERE d."organizationId" = ? AND d."partnerId" = ? AND d.status::text = 'posted'
                   AND d."documentType"::text IN ('sales_invoice', 'debit_note', 'credit_note')
                   AND d."amountResidual" <> 0""".replace("{waits}", OpeningDocument.waits("d")) + lineScope + " " + """
                 ORDER BY d."issueDate" DESC, d."documentNumber" DESC""", lineParams);
        LocalDate today = BusinessZone.today();
        BigDecimal due = BigDecimal.ZERO;
        BigDecimal overdue = BigDecimal.ZERO;
        LocalDate oldest = null;
        BigDecimal oldDebts = BigDecimal.ZERO;
        // the same without the old debts that wait: what the customer is reminded of
        BigDecimal chased = BigDecimal.ZERO;
        LocalDate chasedSince = null;
        for (Map<String, Object> l : lines) {
            BigDecimal bal = dec(l.get("balance"));
            boolean waits = Boolean.TRUE.equals(l.get("oldDebt"));
            due = due.add(bal);
            if (waits) {
                oldDebts = oldDebts.add(bal);
            } else {
                l.remove("oldDebt");
            }
            LocalDate dd = toDate(l.get("dueDate"));
            if (bal.signum() > 0 && dd != null && dd.isBefore(today)) {
                overdue = overdue.add(bal);
                oldest = oldest == null || dd.isBefore(oldest) ? dd : oldest;
                if (!waits) {
                    chased = chased.add(bal);
                    chasedSince = chasedSince == null || dd.isBefore(chasedSince) ? dd : chasedSince;
                }
            }
        }
        overdue = overdue.min(due.max(BigDecimal.ZERO));
        chased = chased.min(due.subtract(oldDebts).max(BigDecimal.ZERO));
        int daysOverdue = oldest == null ? 0 : (int) ChronoUnit.DAYS.between(oldest, today);
        int daysChased = chasedSince == null ? 0 : (int) ChronoUnit.DAYS.between(chasedSince, today);
        List<Map<String, Object>> levels = levels();
        String levelId = str(p.get("followupLevelId"));
        Map<String, Object> level = levelId == null ? null
                : levels.stream().filter(l -> levelId.equals(l.get("id"))).findFirst().orElse(null);
        Map<String, Object> suggested = chasedSince == null ? null : levels.stream()
                .filter(l -> Boolean.TRUE.equals(l.get("isActive"))
                        && ((Number) l.get("daysOverdue")).intValue() <= daysChased)
                .max(Comparator.comparingInt(l -> ((Number) l.get("daysOverdue")).intValue()))
                .orElse(null);
        LocalDate next = toDate(p.get("followupNextReminder"));
        boolean excluded = Boolean.TRUE.equals(p.get("followupExcluded"));
        String status;
        if (chased.signum() <= 0) {
            status = "no_action_needed";
        } else if (!excluded && (next == null || !next.isAfter(today))) {
            status = "in_need_of_action";
        } else {
            status = "with_overdue_invoices";
        }
        Map<String, Object> promise = db.row("SELECT id, amount, \"promisedDate\", notes, status FROM \"PromiseToPay\""
                + " WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND status = 'open' ORDER BY \"createdAt\" DESC"
                + " LIMIT 1", org(), partnerId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("partnerId", partnerId);
        out.put("status", status);
        out.put("followupLevelId", levelId);
        out.put("level", level == null ? suggested : level);
        out.put("suggestedLevel", suggested);
        out.put("followupNextReminder", next);
        out.put("followupResponsibleId", p.get("followupResponsibleId"));
        out.put("followupExcluded", excluded);
        out.put("followupNote", p.get("followupNote"));
        out.put("amountDue", due);
        out.put("amountOverdue", overdue);
        out.put("oldestDueDate", oldest);
        out.put("daysOverdue", daysOverdue);
        if (oldDebts.signum() > 0) {
            out.put("oldDebts", oldDebts);
        }
        out.put("promise", promise);
        out.put("lines", lines);
        return out;
    }

    /**
     * Save the follow-up card (only keys present are written). A changed {@code promisedDate} / {@code promiseNote}
     * replaces the open promise to pay (for the amount due, without old debts that wait unless there is nothing else);
     * an empty date cancels it.
     */
    @Transactional
    public Map<String, Object> saveFollowup(String partnerId, Map<String, Object> in) {
        Map<String, Object> before = followup(partnerId);
        for (String k : in.keySet()) {
            if (!FOLLOWUP_KEYS.contains(k)) {
                throw ApiException.badRequest("property " + k + " should not exist");
            }
        }
        List<String> sets = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (in.containsKey("followupLevelId")) {
            String id = str(in.get("followupLevelId"));
            if (!blank(id) && !db.exists("DunningLevel", id)) {
                throw ApiException.badRequest("Follow-up level not found");
            }
            sets.add("\"followupLevelId\" = ?");
            params.add(blank(id) ? null : id);
        }
        if (in.containsKey("followupNextReminder")) {
            sets.add("\"followupNextReminder\" = ?");
            params.add(SalesDb.date(str(in.get("followupNextReminder"))));
        }
        if (in.containsKey("followupResponsibleId")) {
            String id = str(in.get("followupResponsibleId"));
            sets.add("\"followupResponsibleId\" = ?");
            params.add(blank(id) ? null : id);
        }
        if (in.containsKey("followupExcluded")) {
            sets.add("\"followupExcluded\" = ?");
            params.add(Boolean.TRUE.equals(in.get("followupExcluded")));
        }
        if (in.containsKey("followupNote")) {
            String note = str(in.get("followupNote"));
            sets.add("\"followupNote\" = ?");
            params.add(blank(note) ? null : note);
        }
        if (!sets.isEmpty()) {
            params.add(partnerId);
            params.add(org());
            db.update("UPDATE \"Partner\" SET " + String.join(", ", sets) + ", \"updatedAt\" = now() WHERE id = ? AND"
                    + " \"organizationId\" = ?", params.toArray());
        }
        if (in.containsKey("promisedDate") || in.containsKey("promiseNote")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> open = (Map<String, Object>) before.get("promise");
            String oldDate = open == null ? null : day(open.get("promisedDate"));
            String oldNote = open == null ? null : nullIfBlank(str(open.get("notes")));
            String newDate = in.containsKey("promisedDate") ? day(in.get("promisedDate")) : oldDate;
            String newNote = in.containsKey("promiseNote") ? nullIfBlank(str(in.get("promiseNote"))) : oldNote;
            if (!Objects.equals(newDate, oldDate) || !Objects.equals(newNote, oldNote)) {
                if (open != null) {
                    cancelPromise(str(open.get("id")));
                }
                if (newDate != null) {
                    BigDecimal due = dec(before.get("amountDue"));
                    BigDecimal asked = due.subtract(dec(before.get("oldDebts")));
                    BigDecimal amount = asked.signum() > 0 ? asked : due;
                    if (amount.signum() <= 0) {
                        throw ApiException.badRequest("No amount due to promise");
                    }
                    Map<String, Object> pr = new LinkedHashMap<>();
                    pr.put("partnerId", partnerId);
                    pr.put("amount", amount);
                    pr.put("promisedDate", newDate);
                    pr.put("notes", newNote);
                    promise(pr);
                }
            }
        }
        audit.recordWithCommand(AuditInput.of("Partner", partnerId, "update", null, in));
        return followup(partnerId);
    }

    private static String nullIfBlank(String s) {
        return blank(s) ? null : s;
    }

    private static String day(Object v) {
        LocalDate d = toDate(v);
        return d == null ? null : d.toString();
    }

    private static LocalDate toDate(Object v) {
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (v instanceof java.sql.Timestamp t) {
            return BusinessZone.day(t.toLocalDateTime().toInstant(ZoneOffset.UTC));
        }
        if (v instanceof LocalDateTime t) {
            return BusinessZone.day(t.toInstant(ZoneOffset.UTC));
        }
        if (v instanceof Instant i) {
            return BusinessZone.day(i);
        }
        return BusinessZone.date(v.toString());
    }

    /**
     * E-mail statements to customers with an open balance (and an e-mail). Returns counts. Customers with old debts that
     * wait are skipped: nobody has compared their balance with the old books yet ({@code oldDebts}, how many).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> statementRun(LocalDate asOfIn) {
        access.assertAllBranches();
        LocalDate asOf = asOfIn == null ? BusinessZone.today() : asOfIn;
        int sent = 0;
        int skipped = 0;
        int oldDebts = 0;
        for (Map<String, Object> c : db.rows("SELECT d.\"partnerId\", p.email, bool_or(" + OpeningDocument.waits("d")
                + ") AS waits FROM \"Document\" d JOIN \"Partner\" p"
                + " ON p.id = d.\"partnerId\" WHERE d.\"organizationId\" = ? AND d.\"documentType\"::text = 'sales_invoice' AND"
                + " d.status::text = 'posted' AND d.\"amountResidual\" > 0 GROUP BY d.\"partnerId\", p.email", org())) {
            if (Boolean.TRUE.equals(c.get("waits"))) {
                oldDebts++;
                skipped++;
                continue;
            }
            if (blank(str(c.get("email")))) {
                skipped++;
                continue;
            }
            try {
                statements.email("ar", str(c.get("partnerId")), asOf.withDayOfMonth(1).minusMonths(1).toString(),
                        asOf.toString(), null, "Monthly statement");
                sent++;
            } catch (RuntimeException e) {
                skipped++;
            }
        }
        Map<String, Object> out = Obj.of("sent", sent, "skipped", skipped, "asOf", asOf);
        if (oldDebts > 0) {
            out.put("oldDebts", oldDebts);
        }
        return out;
    }

}
