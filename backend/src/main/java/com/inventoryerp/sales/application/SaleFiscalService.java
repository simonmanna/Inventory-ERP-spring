package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.NOW;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.Savepoints;
import com.inventoryerp.kernel.idempotency.BusinessOutcome;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fiscal registration of the invoices and credit notes of a Sale (ADR-S094 C4b, AD-5). Operations ({@code issue},
 * {@code cancel}, {@code credit_note}) are rows of {@code FiscalDocument} written in the business transaction (an
 * outbox, {@code ownerKind = document}, reference {@code doc:<documentId>:<operation>:<n>}) and sent to the
 * organization's {@link FiscalDocumentPort} afterwards — by {@link SaleFiscalJob}, by the retry route, or inline for a
 * local provider ({@code none}), which makes no external call. {@link SaleDocumentFiscalService} queues them.
 *
 * <p>ADR-S094 §5.5: an operation sent to an external provider goes {@code pending → sent → succeeded | failed |
 * unknown}. The claim ({@code sent}) commits before the call and the result in a transaction of its own after it. So
 * no row lock is held while the provider answers, two workers never send the same row, and a worker that dies after the
 * claim leaves evidence that the provider may have the request. An outcome that is unknown (a timeout, or a claim left
 * behind) is looked up first. It is sent again, with the same reference, only once the provider's settlement time has
 * passed since the last send. A provider that can neither be asked nor ignore a repeated reference never gets the
 * request again automatically: the row goes to {@code review} and a person reconciles it ({@link #resolve}).
 *
 * <p>A {@code credit_note} operation is sent only once the invoice it credits is registered, with that invoice's fiscal
 * number; until then it waits, and it fails if the invoice's registration failed. ADR-S095: cash sales and their
 * sale-owned and submission-owned operations are retired.
 */
@Service
public class SaleFiscalService implements com.inventoryerp.pos.application.PosFiscalPort {

    private static final Logger log = LoggerFactory.getLogger(SaleFiscalService.class);
    private static final tools.jackson.databind.json.JsonMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();
    static final int MAX_ATTEMPTS = 5;
    /** A claim older than this was left by a worker that stopped; the next attempt takes it over, lookup first. */
    static final Duration CLAIM_TIMEOUT = Duration.ofMinutes(2);
    /** An operation still not confirmed this long after it was asked for raises an alert, once. */
    static final Duration ALERT_AFTER = Duration.ofMinutes(30);
    /** Statuses an attempt may pick up ({@code sent} only once its claim has expired). */
    private static final String OPEN = "('pending', 'sent', 'unknown')";
    /** Statuses of an operation that is not finished (one per kind and owner). */
    private static final String LIVE = "('pending', 'sent', 'unknown', 'review')";

    private final SalesDb db;
    private final Map<String, FiscalDocumentPort> adapters = new LinkedHashMap<>();
    private final TransactionTemplate retrySafe;
    private final TransactionTemplate joined;
    private final TransactionTemplate readOnly;
    private final NotificationsService notifications;

    public SaleFiscalService(SalesDb db, List<FiscalDocumentPort> ports, PlatformTransactionManager txm,
            NotificationsService notifications) {
        this.db = db;
        this.notifications = notifications;
        ports.forEach(p -> adapters.put(p.provider(), p));
        // Outbox bookkeeping holds no money and is safe to repeat (stable references, conditional claims): it never keeps
        // the idempotency key of the request it runs under (BusinessOutcome.RETRY_SAFE_TX).
        this.retrySafe = new TransactionTemplate(txm);
        this.retrySafe.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.retrySafe.setName(BusinessOutcome.RETRY_SAFE_TX);
        this.joined = new TransactionTemplate(txm);
        this.joined.setName(BusinessOutcome.RETRY_SAFE_TX);
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
    }

    /** Provider keys the organization may choose ({@code SalesSettings.fiscalProvider}). */
    public List<String> providers() {
        return new ArrayList<>(adapters.keySet());
    }

    // ------------------------------------------------------------------ requests

    /**
     * ADR-S094 C4b (AD-5): queue {@code operation} for one invoice or credit note of a Sale ({@code documentId}) in the
     * current transaction, to {@code provider}. A local provider completes it at once.
     */
    Map<String, Object> requestForDocument(Map<String, Object> sale, String operation, String documentId,
            String provider, Map<String, Object> payload, String reason) {
        return enqueue(new Target(str(sale.get("id"))), provider, operation, documentId, payload, reason);
    }

    /** ADR-S095: the fiscal provider of the organization's sale documents ({@code SalesSettings}), else {@code none}. */
    String providerFor(Map<String, Object> sale) {
        Map<String, Object> settings = db.row("SELECT \"fiscalProvider\" FROM \"SalesSettings\" WHERE \"organizationId\" = ?",
                org());
        return settings == null || blank(str(settings.get("fiscalProvider"))) ? "none"
                : str(settings.get("fiscalProvider"));
    }

    /** True when {@code provider} answers locally, without an external call. */
    boolean localProvider(String provider) {
        FiscalDocumentPort port = adapters.get(provider);
        return port != null && port.local();
    }

    /** ADR-S094 C4b: the latest {@code issue} of a Sale document, or null. */
    Map<String, Object> latestIssue(String documentId) {
        return documentId == null ? null : db.row("SELECT * FROM \"FiscalDocument\" WHERE \"invoiceId\" = ? AND"
                + " \"organizationId\" = ? AND operation = 'issue' ORDER BY \"createdAt\" DESC, id DESC LIMIT 1",
                documentId, org());
    }

    private Map<String, Object> enqueue(Target t, String provider, String operation, String documentId,
            Map<String, Object> payload, String reason) {
        // R-series: a POS invoice's operation has no Sale (ownerKind pos, reference pos:<invoiceId>:<operation>:<n>)
        String kind = t.saleId() == null ? "pos" : "document";
        String prefix = t.saleId() == null ? "pos:" : "doc:";
        // operations are numbered per document and operation
        long n = db.count("SELECT count(*) FROM \"FiscalDocument\" WHERE \"invoiceId\" = ? AND operation = ? AND"
                + " \"ownerKind\" = ?", List.of(documentId, operation, kind));
        Map<String, Object> doc = db.insert("FiscalDocument", Obj.of("salesOrderId", t.saleId(), "ownerKind", kind,
                "invoiceId", documentId, "provider", provider, "operation", operation, "requestRef", prefix + documentId
                        + ":" + operation + ":" + (n + 1), "requestPayload", null, "reason", reason, "userId", user()));
        db.update("UPDATE \"FiscalDocument\" SET \"requestPayload\" = ?::jsonb WHERE id = ?"
                + " AND \"organizationId\" = ?", EntityJson.toJson(
                payload == null ? Map.of() : payload), doc.get("id"), org());
        FiscalDocumentPort port = adapters.get(provider);
        if (port != null && port.local()) {
            run(str(doc.get("id")));
        }
        return db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ?", doc.get("id"), org());
    }

    // ------------------------------------------------------------------ POS invoices (R-series)

    /**
     * R-series (docs/spec/pos-retail.md "EFRIS"): the fiscal provider POS invoices go to — the organization's
     * {@code SalesSettings.fiscalProvider}, else {@code none} (nothing is queued).
     */
    public String posProvider() {
        return providerFor(null);
    }

    /**
     * R-series: queue {@code operation} ({@code issue}, or {@code credit_note} with {@code originalInvoiceId}) for a POS
     * invoice in the current transaction. A local provider completes it at once; any other is sent by the fiscal job.
     * The invoice's {@code fiscalStatus} follows the issue: {@code pending}, then {@code signed} or {@code failed}.
     */
    @Override
    public Map<String, Object> requestForPosInvoice(String invoiceId, String operation, Map<String, Object> payload,
            String reason) {
        String provider = posProvider();
        if ("none".equals(provider)) {
            return null;
        }
        if ("issue".equals(operation)) {
            db.update("UPDATE \"Invoice\" SET \"fiscalStatus\" = 'pending', \"updatedAt\" = " + NOW + " WHERE id = ?"
                    + " AND \"organizationId\" = ?", invoiceId, org());
        }
        return enqueue(new Target(null), provider, operation, invoiceId, payload, reason);
    }

    /** R-series: every fiscal operation of a POS invoice, oldest first. */
    @Override
    public List<Map<String, Object>> posOperations(String invoiceId) {
        return db.rows("SELECT * FROM \"FiscalDocument\" WHERE \"invoiceId\" = ? AND \"organizationId\" = ? AND"
                + " \"ownerKind\" = 'pos' ORDER BY \"createdAt\", id", invoiceId, org());
    }

    /**
     * R-series: send a POS invoice's open operations again (each keeps its reference; an unknown outcome is looked up
     * first), and queue a failed issue / credit note once more under a new reference when nothing for it is live.
     */
    @Override
    public List<Map<String, Object>> posRetry(String invoiceId) {
        for (String operation : List.of("issue", "credit_note")) {
            retrySafe.executeWithoutResult(s -> {
                Map<String, Object> last = db.row("SELECT * FROM \"FiscalDocument\" WHERE \"invoiceId\" = ? AND"
                        + " \"organizationId\" = ? AND \"ownerKind\" = 'pos' AND operation = ? ORDER BY \"createdAt\" DESC,"
                        + " id DESC LIMIT 1", invoiceId, org(), operation);
                if (last != null && "failed".equals(str(last.get("status")))) {
                    enqueue(new Target(null), str(last.get("provider")), operation, invoiceId, payload(last),
                            "retry of " + last.get("requestRef"));
                    if ("issue".equals(operation)) {
                        db.update("UPDATE \"Invoice\" SET \"fiscalStatus\" = 'pending', \"updatedAt\" = " + NOW
                                + " WHERE id = ? AND \"organizationId\" = ?", invoiceId, org());
                    }
                }
            });
        }
        for (Map<String, Object> d : posOperations(invoiceId)) {
            if (Set.of("pending", "sent", "unknown").contains(str(d.get("status")))) {
                run(str(d.get("id")));
            }
        }
        return posOperations(invoiceId);
    }

    /** R-series: reconcile a POS operation whose outcome is unknown by hand (as {@link #resolve} for a Sale). */
    @Override
    public Map<String, Object> posResolve(String invoiceId, String fiscalId, Map<String, Object> in) {
        Map<String, Object> d = db.row("SELECT \"ownerKind\" FROM \"FiscalDocument\" WHERE id = ? AND \"invoiceId\" = ?"
                + " AND \"organizationId\" = ?", fiscalId, invoiceId, org());
        if (d == null || !"pos".equals(str(d.get("ownerKind")))) {
            throw ApiException.notFound("Fiscal operation not found");
        }
        return resolveOwned("invoiceId", invoiceId, fiscalId, in);
    }

    /** R-series: the organisation's POS fiscal operations that are not done ({@code open}), failed, or all (latest 200). */
    @Override
    public List<Map<String, Object>> posQueue(String status) {
        String filter = "failed".equals(status) ? " AND f.status = 'failed'" : "all".equals(status) ? ""
                : " AND f.status IN ('pending', 'sent', 'unknown', 'review')";
        return db.rows("SELECT f.id, f.\"invoiceId\", i.\"invoiceNumber\", f.operation, f.status, f.attempts,"
                + " f.\"lastError\", f.\"fiscalNumber\", f.\"createdAt\", f.\"updatedAt\" FROM \"FiscalDocument\" f"
                + " LEFT JOIN \"Invoice\" i ON i.id = f.\"invoiceId\" WHERE f.\"organizationId\" = ? AND f.\"ownerKind\" = 'pos'"
                + filter + " ORDER BY f.\"createdAt\" DESC LIMIT 200", org());
    }

    /** R-series: the latest POS fiscal issue of an invoice ({@code fdn}, {@code verificationCode}, {@code qrCode}), or null. */
    @Override
    public Map<String, Object> posFiscal(String invoiceId) {
        Map<String, Object> d = db.row("SELECT status, \"fiscalNumber\", \"responsePayload\" FROM \"FiscalDocument\""
                + " WHERE \"invoiceId\" = ? AND \"organizationId\" = ? AND \"ownerKind\" = 'pos' AND operation = 'issue'"
                + " ORDER BY \"createdAt\" DESC, id DESC LIMIT 1", invoiceId, org());
        if (d == null) {
            return null;
        }
        Map<String, Object> response = responseOf(d.get("responsePayload"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", d.get("status"));
        out.put("fdn", d.get("fiscalNumber"));
        out.put("verificationCode", response.get("verificationCode"));
        out.put("qrCode", response.get("qrCode"));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> responseOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        if (raw == null) {
            return Map.of();
        }
        try {
            Object parsed = JSON.readValue(raw.toString(), Map.class);
            return parsed instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** R-series: a POS issue's outcome on its invoice (FDN = fiscalCode, QR = fiscalQr). */
    private void posInvoiceOutcome(Object fiscalId) {
        Map<String, Object> d = db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ?",
                fiscalId, org());
        if (d == null || !"pos".equals(str(d.get("ownerKind"))) || !"issue".equals(str(d.get("operation")))) {
            return;
        }
        String status = str(d.get("status"));
        if ("succeeded".equals(status)) {
            Object qr = responseOf(d.get("responsePayload")).get("qrCode");
            db.update("UPDATE \"Invoice\" SET \"fiscalStatus\" = 'signed', \"fiscalCode\" = ?, \"fiscalQr\" = ?,"
                    + " \"fiscalizedAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?",
                    d.get("fiscalNumber"), qr == null ? null : qr.toString(), d.get("invoiceId"), org());
        } else if ("failed".equals(status)) {
            db.update("UPDATE \"Invoice\" SET \"fiscalStatus\" = 'failed', \"updatedAt\" = " + NOW + " WHERE id = ?"
                    + " AND \"organizationId\" = ?", d.get("invoiceId"), org());
        }
    }

    /** The Sale an operation belongs to (its document is {@code invoiceId}). */
    private record Target(String saleId) {}

    private static Target target(Map<String, Object> d) {
        return new Target(str(d.get("salesOrderId")));
    }

    // ------------------------------------------------------------------ processing

    /**
     * ADR-S094 C4b: send the open operations of one Sale again (retry route). Each keeps its request reference and
     * an unknown outcome is looked up first, so a retry never creates a second fiscal document.
     */
    public List<Map<String, Object>> retryForSale(String orderId) {
        for (String id : openOf("salesOrderId", orderId)) {
            run(id);
        }
        return forSale(orderId);
    }

    /** ADR-S094 C4b: the fiscal operations of a Sale's documents, oldest first. */
    public List<Map<String, Object>> forSale(String orderId) {
        return db.rows("SELECT * FROM \"FiscalDocument\" WHERE \"salesOrderId\" = ? AND \"organizationId\" = ? ORDER BY"
                + " \"createdAt\", id", orderId, org());
    }

    private List<String> openOf(String column, String ownerId) {
        return readOnly.execute(s -> db.rows("SELECT id FROM \"FiscalDocument\" WHERE \"" + column + "\" = ? AND"
                + " \"organizationId\" = ? AND status IN " + OPEN + " ORDER BY \"createdAt\"", ownerId, org())).stream()
                .map(r -> str(r.get("id"))).toList();
    }

    /** Open operations of the current organization (job), each attempt in transactions of its own. */
    public int processAll() {
        List<String> ids = readOnly.execute(s -> db.rows("SELECT id FROM \"FiscalDocument\" WHERE \"organizationId\" = ?"
                + " AND status IN " + OPEN + " ORDER BY \"createdAt\" LIMIT 200", org())).stream()
                .map(r -> str(r.get("id"))).toList();
        int n = 0;
        for (String id : ids) {
            try {
                run(id);
                n++;
            } catch (RuntimeException e) {
                log.warn("Fiscal operation {} failed: {}", id, e.toString());
            }
        }
        return n;
    }

    /**
     * One attempt of an open operation. A local adapter (no external call) completes in the caller's transaction. Any
     * other runs the outbox protocol (§5.5): claim, call the provider outside any transaction, record.
     */
    void run(String fiscalId) {
        Map<String, Object> d = db.row("SELECT provider FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ?",
                fiscalId, org());
        if (d == null) {
            return;
        }
        FiscalDocumentPort port = adapters.get(str(d.get("provider")));
        if (port == null || port.local()) {
            joined.executeWithoutResult(s -> runLocal(fiscalId, port));
            return;
        }
        Claim claim = retrySafe.execute(s -> claim(fiscalId, port));
        if (claim == null) {
            return;
        }
        Attempt attempt = call(claim);
        retrySafe.executeWithoutResult(s -> record(claim, attempt));
    }

    /** A local adapter answers at once and never times out. */
    private void runLocal(String fiscalId, FiscalDocumentPort port) {
        Map<String, Object> d = db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ? FOR"
                + " UPDATE", fiscalId, org());
        if (d == null || !List.of("pending", "unknown").contains(str(d.get("status")))) {
            return;
        }
        if (port == null) {
            fail(d, "Fiscal provider " + d.get("provider") + " is not available");
            return;
        }
        Prepared prepared = prepare(d);
        if (prepared.failure() != null) {
            fail(d, prepared.failure());
            return;
        }
        if (prepared.payload() == null) {
            return; // C4b: a credit note waits for the invoice it credits
        }
        db.update("UPDATE \"FiscalDocument\" SET attempts = attempts + 1, submissions = submissions + 1, \"submittedAt\" = "
                + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", fiscalId, org());
        accepted(d, port.submit(new FiscalDocumentPort.Request(str(d.get("requestRef")), str(d.get("operation")),
                prepared.payload())));
    }

    /** What one attempt sends: the payload, or why the operation fails, or neither (it waits). */
    private record Prepared(Map<String, Object> payload, String failure) {}

    /**
     * ADR-S094 C4b: a credit note is sent once the invoice it credits is registered, with that invoice's fiscal number
     * and reference. While the invoice's own registration is open the credit note waits; an invoice whose registration
     * failed fails its credit note. Other operations send their payload as queued.
     */
    private Prepared prepare(Map<String, Object> d) {
        Map<String, Object> p = new LinkedHashMap<>(payload(d));
        if (!"credit_note".equals(str(d.get("operation")))) {
            return new Prepared(p, null);
        }
        Map<String, Object> issue = latestIssue(str(p.get("originalInvoiceId")));
        String status = issue == null ? "failed" : str(issue.get("status"));
        if ("failed".equals(status)) {
            return new Prepared(null, "The credited invoice is not registered with the fiscal authority");
        }
        if (!"succeeded".equals(status)) {
            return new Prepared(null, null);
        }
        p.put("originalFiscalNumber", str(issue.get("fiscalNumber")));
        p.put("originalRequestRef", str(issue.get("requestRef")));
        return new Prepared(p, null);
    }

    /**
     * Claim an open operation (its own transaction): status {@code sent}, attempt counted. A row claimed by another
     * worker is left alone until its claim expires. An operation whose outcome is unknown is looked up first when the
     * provider can be asked; one sent straight away has its send recorded here, before the call. A provider that can
     * neither be asked nor dedupe gets nothing: the row goes to review.
     */
    private Claim claim(String fiscalId, FiscalDocumentPort port) {
        Map<String, Object> d = db.row("SELECT *, \"claimedAt\" < " + NOW + " - make_interval(secs => ?) AS expired,"
                + " EXTRACT(EPOCH FROM " + NOW + " - \"submittedAt\") AS \"sinceSubmit\" FROM \"FiscalDocument\" WHERE"
                + " id = ? AND \"organizationId\" = ? FOR UPDATE", (double) CLAIM_TIMEOUT.toSeconds(), fiscalId, org());
        if (d == null) {
            return null;
        }
        String status = str(d.get("status"));
        boolean abandoned = "sent".equals(status) && Boolean.TRUE.equals(d.get("expired"));
        if (!"pending".equals(status) && !"unknown".equals(status) && !abandoned) {
            return null;
        }
        if (abandoned) {
            log.warn("Fiscal operation {} ({}): the worker of attempt {} stopped after its claim; looking it up first",
                    fiscalId, d.get("requestRef"), d.get("attempts"));
        }
        Prepared prepared = prepare(d);
        if (prepared.failure() != null) {
            fail(d, prepared.failure());
            return null;
        }
        if (prepared.payload() == null) {
            return null; // C4b: a credit note waits for the invoice it credits
        }
        // after a timeout, or a claim whose worker never recorded what happened, the provider may have the request
        boolean unknownOutcome = !"pending".equals(status);
        if (unknownOutcome && !port.supportsLookup() && !port.dedupes()) {
            review(d, abandoned ? "A worker stopped while sending this request and the provider cannot be asked whether"
                    + " it received it: reconcile it with the provider" : "The provider cannot be asked whether it"
                    + " received this request: reconcile it with the provider");
            return null;
        }
        boolean lookupFirst = unknownOutcome && port.supportsLookup();
        int attempt = ((Number) d.get("attempts")).intValue() + 1;
        db.update("UPDATE \"FiscalDocument\" SET status = 'sent', \"claimedAt\" = " + NOW + ", attempts = ?,"
                + (lookupFirst ? "" : " submissions = submissions + 1, \"submittedAt\" = " + NOW + ",")
                + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", attempt, fiscalId, org());
        Object since = d.get("sinceSubmit");
        Duration sinceSubmit = since == null ? null : Duration.ofMillis((long) (Double.parseDouble(since.toString())
                * 1000));
        return new Claim(fiscalId, str(d.get("requestRef")), str(d.get("operation")), prepared.payload(), port,
                lookupFirst, sinceSubmit, attempt);
    }

    /** A claimed attempt. {@code sinceSubmit}: time since the last send before this attempt (null: never sent). */
    private record Claim(String id, String ref, String operation, Map<String, Object> payload, FiscalDocumentPort port,
            boolean lookupFirst, Duration sinceSubmit, int attempt) {}

    private enum Kind { RESULT, UNSETTLED, TIMEOUT, SUBMIT_ERROR, LOOKUP_ERROR, LOST }

    /** What one call to the provider came to. */
    private record Attempt(Kind kind, FiscalDocumentPort.Result result, String error) {}

    /** The call, outside any transaction: lookup first when the outcome is unknown, else (or then) submit. */
    private Attempt call(Claim c) {
        if (c.lookupFirst()) {
            try {
                Optional<FiscalDocumentPort.Result> known = c.port().lookup(c.ref());
                if (known.isPresent()) {
                    return new Attempt(Kind.RESULT, known.get(), null);
                }
            } catch (RuntimeException e) {
                return new Attempt(Kind.LOOKUP_ERROR, null, e.getMessage());
            }
            if (c.sinceSubmit() != null && c.sinceSubmit().compareTo(c.port().settlement()) < 0) {
                return new Attempt(Kind.UNSETTLED, null, null);
            }
            // not received, and the settlement time has passed: send it again under the same reference, recording the
            // send before it happens
            Integer marked = retrySafe.execute(s -> db.update("UPDATE \"FiscalDocument\" SET submissions = submissions + 1,"
                    + " \"submittedAt\" = " + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ? AND status = 'sent' AND"
                    + " attempts = ? AND \"organizationId\" = ?", c.id(), c.attempt(), org()));
            if (marked == null || marked == 0) {
                return new Attempt(Kind.LOST, null, null);
            }
        }
        try {
            return new Attempt(Kind.RESULT, c.port().submit(new FiscalDocumentPort.Request(c.ref(), c.operation(),
                    c.payload())), null);
        } catch (FiscalDocumentPort.Timeout e) {
            return new Attempt(Kind.TIMEOUT, null, e.getMessage());
        } catch (RuntimeException e) {
            return new Attempt(Kind.SUBMIT_ERROR, null, e.getMessage());
        }
    }

    /** Record the attempt (its own transaction), only while the claim is still this attempt's. */
    private void record(Claim c, Attempt a) {
        Map<String, Object> d = db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ? AND status ="
                + " 'sent' AND attempts = ? FOR UPDATE", c.id(), org(), c.attempt());
        if (d == null || a.kind() == Kind.LOST) {
            log.warn("Fiscal operation {}: attempt {} lost its claim; the next attempt settles it", c.id(), c.attempt());
            return;
        }
        switch (a.kind()) {
            case RESULT -> accepted(d, a.result());
            case UNSETTLED -> unknown(d, "Not found at the provider yet; looked up again after its settlement time");
            case TIMEOUT, LOOKUP_ERROR -> unknown(d, a.error());
            case SUBMIT_ERROR -> {
                // the adapter's answer for a request the provider did not accept: it may be sent again
                if (c.attempt() >= MAX_ATTEMPTS) {
                    fail(d, a.error());
                } else {
                    db.update("UPDATE \"FiscalDocument\" SET status = 'pending', \"claimedAt\" = NULL, \"lastError\" = ?,"
                            + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", a.error(), c.id(),
                            org());
                }
            }
            default -> {
                // LOST: handled above
            }
        }
    }

    private void accepted(Map<String, Object> d, FiscalDocumentPort.Result result) {
        if (!result.accepted()) {
            fail(d, result.error());
            return;
        }
        db.update("UPDATE \"FiscalDocument\" SET status = 'succeeded', \"claimedAt\" = NULL, \"externalRef\" = ?,"
                + " \"fiscalNumber\" = ?, \"responsePayload\" = ?::jsonb, \"lastError\" = NULL, \"updatedAt\" = " + NOW
                + " WHERE id = ? AND \"organizationId\" = ?", result.externalRef(), result.fiscalNumber(),
                EntityJson.toJson(result.response() == null ? Map.of() : result.response()), d.get("id"), org());
        posInvoiceOutcome(d.get("id"));
    }

    private void unknown(Map<String, Object> d, String error) {
        db.update("UPDATE \"FiscalDocument\" SET status = 'unknown', \"claimedAt\" = NULL, \"lastError\" = ?, \"updatedAt\""
                + " = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", error, d.get("id"), org());
    }

    private void review(Map<String, Object> d, String reason) {
        db.update("UPDATE \"FiscalDocument\" SET status = 'review', \"claimedAt\" = NULL, \"lastError\" = ?, \"updatedAt\" ="
                + " " + NOW + " WHERE id = ? AND \"organizationId\" = ?", reason, d.get("id"), org());
    }

    // ------------------------------------------------------------------ manual reconciliation

    /**
     * ADR-S094 C3b (§5.5): settle an operation whose outcome is unknown by hand, after checking with the provider.
     * {@code resolution}: {@code issued} (the provider has it: its {@code fiscalNumber} for an issue or a credit note, optional
     * {@code externalRef}) or {@code not_received} (it never arrived: sent again under the same reference). A
     * {@code note} is required. Only for operations in review or unknown.
     */
    public Map<String, Object> resolve(String orderId, String fiscalId, Map<String, Object> in) {
        return resolveOwned("salesOrderId", orderId, fiscalId, in);
    }

    private Map<String, Object> resolveOwned(String ownerColumn, String ownerId, String fiscalId,
            Map<String, Object> in) {
        for (String k : in.keySet()) {
            if (!Set.of("resolution", "fiscalNumber", "externalRef", "note").contains(k)) {
                throw ApiException.badRequest("property " + k + " should not exist");
            }
        }
        String resolution = str(in.get("resolution"));
        if (!Set.of("issued", "not_received").contains(Objects.requireNonNullElse(resolution, ""))) {
            throw ApiException.badRequest("resolution must be one of: issued, not_received");
        }
        String note = str(in.get("note"));
        if (blank(note)) {
            throw ApiException.badRequest("note should not be empty");
        }
        Boolean resend = retrySafe.execute(s -> {
            Map<String, Object> d = db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"" + ownerColumn + "\" = ?"
                    + " AND \"organizationId\" = ? FOR UPDATE", fiscalId, ownerId, org());
            if (d == null) {
                throw ApiException.notFound("Fiscal operation not found");
            }
            if (!Set.of("review", "unknown").contains(str(d.get("status")))) {
                throw ApiException.badRequest("Only an operation whose outcome is unknown can be reconciled by hand");
            }
            String number = str(in.get("fiscalNumber"));
            // an issue and (C4b) a credit note each get a fiscal number of their own
            if ("issued".equals(resolution) && Set.of("issue", "credit_note").contains(str(d.get("operation")))
                    && blank(number)) {
                throw ApiException.badRequest("fiscalNumber should not be empty: give the number the provider issued");
            }
            db.update("UPDATE \"FiscalDocument\" SET \"resolvedById\" = ?, \"resolvedAt\" = " + NOW + ", resolution = ?,"
                    + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?", user(), resolution + ": "
                            + note.trim(), fiscalId, org());
            if ("issued".equals(resolution)) {
                accepted(d, FiscalDocumentPort.Result.ok(blank(str(in.get("externalRef"))) ? null
                        : str(in.get("externalRef")).trim(), blank(number) ? null : number.trim()));
                return false;
            }
            db.update("UPDATE \"FiscalDocument\" SET status = 'pending', \"lastError\" = NULL, \"updatedAt\" = " + NOW
                    + " WHERE id = ? AND \"organizationId\" = ?", fiscalId, org());
            return true;
        });
        if (Boolean.TRUE.equals(resend)) {
            run(fiscalId);
        }
        return db.row("SELECT * FROM \"FiscalDocument\" WHERE id = ? AND \"organizationId\" = ?", fiscalId, org());
    }

    /**
     * ADR-S094 C3b (§5.5): alert, once, on operations still not confirmed {@link #ALERT_AFTER} after they were asked
     * for (unknown, in review, or claimed by a worker that stopped): a log line and a notification to whoever
     * asked. Returns how many were raised.
     */
    @Transactional
    public int alertStuck() {
        int n = 0;
        for (Map<String, Object> d : db.rows("SELECT * FROM \"FiscalDocument\" WHERE \"organizationId\" = ? AND"
                + " \"alertedAt\" IS NULL AND \"createdAt\" < " + NOW + " - make_interval(secs => ?) AND (status IN"
                + " ('unknown', 'review') OR (status = 'sent' AND \"claimedAt\" < " + NOW + " - make_interval(secs => ?)))"
                + " FOR UPDATE SKIP LOCKED", org(), (double) ALERT_AFTER.toSeconds(), (double) CLAIM_TIMEOUT.toSeconds())) {
            db.update("UPDATE \"FiscalDocument\" SET \"alertedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ?",
                    d.get("id"), org());
            Target t = target(d);
            String what = "Fiscal " + d.get("operation") + " " + d.get("requestRef") + " is not confirmed";
            log.warn("{}: {}", what, d.get("status"));
            String userId = str(d.get("userId"));
            if (userId != null) {
                try {
                    // under a savepoint: a failed notification must not abort the alert's transaction
                    Savepoints.run(db.jdbc(), () -> notifications.send(new NotificationsService.SendInput(org(), userId,
                            "in_app", "sales", what, "Its outcome at the fiscal authority is " + d.get("status") + ": "
                                    + Objects.requireNonNullElse(str(d.get("lastError")), "no answer yet"),
                            Obj.of("link", "/sales/orders/" + t.saleId()))));
                } catch (RuntimeException e) {
                    // a notification never blocks the outbox: alertedAt and the log line above record the alert
                    log.warn("Fiscal alert notification for {} failed: {}", d.get("id"), e.toString());
                }
            }
            n++;
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> d) {
        Object p = d.get("requestPayload");
        if (p instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        Object parsed = p == null ? null : EntityJson.parseJson(p.toString());
        if (parsed instanceof tools.jackson.databind.JsonNode node && node.isObject()) {
            Map<String, Object> out = new LinkedHashMap<>();
            // R-series: a POS payload nests its buyer and lines; scalars keep their string form as before
            node.properties().forEach(e -> out.put(e.getKey(), e.getValue().isNull() ? null
                    : e.getValue().isContainer() ? JSON.treeToValue(e.getValue(), Object.class)
                    : e.getValue().asString()));
            return out;
        }
        return Map.of();
    }

    private void fail(Map<String, Object> d, String error) {
        db.update("UPDATE \"FiscalDocument\" SET status = 'failed', \"claimedAt\" = NULL, \"lastError\" = ?, \"updatedAt\" = "
                + NOW + " WHERE id = ? AND \"organizationId\" = ?", error, d.get("id"), org());
        posInvoiceOutcome(d.get("id"));
    }
}
