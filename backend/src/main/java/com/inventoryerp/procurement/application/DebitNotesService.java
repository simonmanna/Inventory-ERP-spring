package com.inventoryerp.procurement.application;

import com.inventoryerp.core.application.ProductVariantService;
import com.inventoryerp.core.application.UomConversionService.UnitRole;
import com.inventoryerp.core.application.UomConversionService.LineUnit;
import com.inventoryerp.core.application.UomConversionService;
import static com.inventoryerp.procurement.application.ProcurementSql.NOW;
import static com.inventoryerp.procurement.application.ProcurementSql.org;
import static com.inventoryerp.procurement.application.ProcurementSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.core.domain.Partner;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockMove.Issued;
import com.inventoryerp.inventory.application.StockReversalService;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.procurement.domain.DebitNote;
import com.inventoryerp.procurement.domain.DebitNoteLine;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Debit notes (port of {@code debit-notes.service.ts}): outbound (to a customer, Dr AR / Cr revenue) and inbound
 * (from a supplier). An inbound {@code returned_goods} note is a return-to-vendor: stock leaves at cost and the note
 * owns the balanced GL (Dr AP / Cr Stock Valuation ± return variance).
 */
@Service
public class DebitNotesService {

    /** {@code CreateDebitNoteDto}. */
    public record CreateInput(String direction, String partnerId, String documentId, String reason, String reasonNote,
            String issueDate, String currencyCode, BigDecimal exchangeRate, String notes, String locationId,
            List<LineInput> lines) {}

    /** {@code DebitNoteLineDto}. */
    public record LineInput(String productId, String description, BigDecimal quantity, BigDecimal unitPrice,
            String taxId, String notes, String uomId, String variantId) {

        public LineInput(String productId, String description, BigDecimal quantity, BigDecimal unitPrice,
                String taxId, String notes, String uomId) {
            this(productId, description, quantity, unitPrice, taxId, notes, uomId, null);
        }

        public LineInput(String productId, String description, BigDecimal quantity, BigDecimal unitPrice,
                String taxId, String notes) {
            this(productId, description, quantity, unitPrice, taxId, notes, null, null);
        }
    }

    private final JdbcClient jdbc;
    private final UomConversionService units;
    private final SequenceService sequence;
    private final EventBus events;
    private final AuditService audit;
    private final ApprovalsService approvals;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final StockService stock;
    private final TransactionTemplate tx;
    private final ProductVariantService variants;
    private final CurrencyService currencies;
    private final SupplierReturnLedger ledger;

    public DebitNotesService(JdbcClient jdbc, SequenceService sequence, EventBus events, AuditService audit,
            ApprovalsService approvals, PostingService posting, AccountDeterminationService determination,
            StockService stock, PlatformTransactionManager txm, UomConversionService units,
            ProductVariantService variants, CurrencyService currencies, SupplierReturnLedger ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.currencies = currencies;
        this.variants = variants;
        this.units = units;
        this.sequence = sequence;
        this.events = events;
        this.audit = audit;
        this.approvals = approvals;
        this.posting = posting;
        this.determination = determination;
        this.stock = stock;
        this.tx = new TransactionTemplate(txm);
    }

    private com.inventoryerp.inventory.application.LocationScope locationScope;

    /** IIP M-20: the user's data scope for the location a return names (setter: keeps the constructor as it is). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLocationScope(com.inventoryerp.inventory.application.LocationScope locationScope) {
        this.locationScope = locationScope;
    }

    /** Draft note with lines; tax is computed at post time. */
    public Map<String, Object> create(CreateInput input) {
        String orgId = org();
        if (input.lines() == null || input.lines().isEmpty()) {
            throw ApiException.badRequest("At least one line required");
        }
        long partner = jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?")
                .params(input.partnerId(), orgId).query(Long.class).single();
        if (partner == 0) {
            throw ApiException.notFound("Partner not found");
        }
        // Gap fix h03-F9: quantities above zero, prices not negative (the DTO checks the same; internal callers too).
        for (LineInput ln : input.lines()) {
            if (ln.quantity() == null || ln.quantity().signum() <= 0) {
                throw ApiException.badRequest("Debit note line \"" + ln.description() + "\": quantity must be greater"
                        + " than zero");
            }
            if (ln.unitPrice() == null || ln.unitPrice().signum() < 0) {
                throw ApiException.badRequest("Debit note line \"" + ln.description() + "\": unit price must not be"
                        + " negative");
            }
        }
        boolean outboundNote = "outbound".equals(input.direction());
        String documentId = input.documentId() == null || input.documentId().isBlank() ? null : input.documentId();
        String functional = posting.baseCurrency();
        String documentCurrency = documentId == null ? null
                : referencedDocumentCurrency(documentId, input.partnerId(), outboundNote, functional, orgId);
        // Gap fix h03-F4 / h03-F9 (Nest deviation, owner-approved 2026-11-17): a note without a currency is in its
        // document's currency, else the functional one (Nest stored 'USD'); a note in another currency carries a real
        // rate (stated, else the rate table); a rate of zero or less is refused instead of becoming 1.
        String currency = input.currencyCode() != null && !input.currencyCode().isBlank() ? input.currencyCode()
                : documentCurrency != null ? documentCurrency : functional;
        if (documentCurrency != null && !documentCurrency.equalsIgnoreCase(currency)) {
            throw ApiException.badRequest("A debit note against " + (outboundNote ? "an invoice" : "a bill")
                    + " must be in the document's currency (" + documentCurrency + ")");
        }
        if (input.exchangeRate() != null && input.exchangeRate().signum() <= 0) {
            throw ApiException.badRequest("exchangeRate must be greater than zero");
        }
        Instant rateDate = ProcurementSql.date(input.issueDate());
        BigDecimal rate = currency.equalsIgnoreCase(functional) ? BigDecimal.ONE
                : currencies.resolveStated(currency, functional, input.exchangeRate(),
                        rateDate != null ? rateDate : Instant.now(), "purchase").rate();
        int year = BusinessZone.today().getYear();
        String prefix = "outbound".equals(input.direction()) ? "DBN-OUT-" + year + "-" : "DBN-IN-" + year + "-";
        String noteNumber = sequence.next("debitnote:" + year, prefix, 5);
        BigDecimal subtotal = Money.ZERO;
        for (LineInput ln : input.lines()) {
            subtotal = subtotal.add(ln.quantity().multiply(ln.unitPrice()));
        }
        BigDecimal sub = subtotal;
        // Phase I2 (D2, audit V-8): a returned variant must be the product's own (archived allowed: the stock exists).
        for (LineInput ln : input.lines()) {
            variants.assertOwn(ln.productId(), ln.variantId());
        }
        // Purchase readiness H3 (2026-11-27): a return against a bill can only send back goods that bill billed.
        if (documentId != null && !outboundNote && "inbound".equals(input.direction())
                && "returned_goods".equals(input.reason())) {
            for (LineInput ln : input.lines()) {
                if (ln.productId() != null && !ln.productId().isBlank() && ledger.billedBase(documentId,
                        ln.productId(), blankToNull(ln.variantId())).signum() <= 0) {
                    throw ApiException.badRequest(notOnBill(documentId, ln.description()));
                }
            }
        }
        // Returned quantities are in the line unit (default: the product's purchase unit), frozen with its factor.
        List<LineUnit> lineUnits = new ArrayList<>();
        for (LineInput ln : input.lines()) {
            lineUnits.add(units.resolveLineUnit(ln.productId(), ln.uomId(), UnitRole.PURCHASE));
        }
        Map<String, Object> note = tx.execute(st -> {
            String id = UUID.randomUUID().toString();
            Instant issueDate = ProcurementSql.date(input.issueDate());
            List<Object> params = new ArrayList<>(List.of(id, orgId, noteNumber, input.direction(), input.partnerId()));
            params.add(documentId);
            params.add(input.reason());
            params.add(input.reasonNote());
            if (issueDate != null) {
                params.add(SqlRows.ts(issueDate));
            }
            params.add(currency);
            params.add(rate);
            params.add(sub);
            params.add(sub);
            params.add(input.notes());
            params.add(input.locationId() != null && !input.locationId().isEmpty()
                    ? JsonNodeText.of("locationId", input.locationId()) : "{}");
            params.add(user());
            Map<String, Object> created = SqlRows.one(DebitNote.class, jdbc.sql("INSERT INTO \"DebitNote\" (id,"
                            + " \"organizationId\", \"noteNumber\", direction, \"partnerId\", \"documentId\", reason,"
                            + " \"reasonNote\", \"issueDate\", \"currencyCode\", \"exchangeRate\", subtotal, \"taxAmount\","
                            + " \"totalAmount\", status, notes, \"customFields\", \"createdBy\", \"createdAt\", \"updatedAt\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?::\"DebitNoteReason\", ?, " + (issueDate != null ? "?" : NOW)
                            + ", ?, ?, ?, 0, ?, 'draft', ?, ?::jsonb, ?, " + NOW + ", " + NOW + ") RETURNING *")
                    .params(params));
            List<Map<String, Object>> lines = new ArrayList<>();
            int idx = 0;
            for (LineInput ln : input.lines()) {
                BigDecimal lineSub = ln.quantity().multiply(ln.unitPrice());
                LineUnit unit = lineUnits.get(idx);
                lines.add(SqlRows.one(DebitNoteLine.class, jdbc.sql("INSERT INTO \"DebitNoteLine\" (id, \"organizationId\","
                                + " \"debitNoteId\", \"productId\", description, quantity, \"unitPrice\", \"taxId\", subtotal,"
                                + " total, \"lineNumber\", notes, \"uomId\", \"uomFactor\", \"variantId\") VALUES (?, ?, ?, ?, ?,"
                                + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *")
                        .params(UUID.randomUUID().toString(), orgId, id, ln.productId(), ln.description(), ln.quantity(),
                                ln.unitPrice(), ln.taxId(), lineSub, lineSub, ++idx, ln.notes(), unit.uomId(),
                                unit.factor(), ln.variantId() == null || ln.variantId().isBlank() ? null
                                        : ln.variantId())));
            }
            created.put("lines", lines);
            return created;
        });
        audit.record(AuditInput.of("DebitNote", (String) note.get("id"), "create", null, Obj.of("noteNumber", noteNumber,
                "direction", input.direction())));
        events.publish("debit_note.created", Obj.of("organizationId", orgId, "noteId", note.get("id"), "noteNumber",
                noteNumber, "direction", input.direction()));
        return note;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private String notOnBill(String billId, String description) {
        String number = jdbc.sql("SELECT \"documentNumber\" FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?")
                .params(billId, org()).query(String.class).optional().orElse(billId);
        return "Supplier bill " + number + " does not bill " + description + "; a return against a bill can only send"
                + " back goods that bill billed";
    }

    /**
     * Purchase readiness H3 (2026-11-27): under a lock on the bill, each returned product (and variant) is limited to
     * what the bill billed less earlier posted returns against it, and — when the bill was matched to receipts — less
     * what supplier claims and bill-less returns already took of those received goods. Quantities compare in base
     * units; messages speak the note line's unit.
     */
    @SuppressWarnings("unchecked")
    private void assertBillReturnable(Map<String, Object> note, String billId, String orgId) {
        Map<String, Object> bill = SqlRows.one(jdbc.sql("SELECT id, \"documentNumber\", status::text AS status FROM"
                + " \"Document\" WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text = 'vendor_bill'"
                + " FOR UPDATE").params(billId, orgId));
        if (bill == null || !("posted".equals(bill.get("status")) || "paid".equals(bill.get("status")))) {
            throw ApiException.badRequest("The referenced supplier bill is no longer posted; the return cannot be"
                    + " credited against it");
        }
        String number = (String) bill.get("documentNumber");
        Map<String, BigDecimal[]> wanted = new java.util.LinkedHashMap<>();
        Map<String, Map<String, Object>> firstLine = new java.util.HashMap<>();
        for (Map<String, Object> ln : (List<Map<String, Object>>) note.get("lines")) {
            String productId = (String) ln.get("productId");
            if (productId == null) {
                continue;
            }
            String key = productId + "|" + (ln.get("variantId") == null ? "" : ln.get("variantId"));
            BigDecimal factor = ledger.factor(productId, (String) ln.get("uomId"), ln.get("uomFactor"));
            BigDecimal[] acc = wanted.computeIfAbsent(key, k -> new BigDecimal[] {Money.ZERO});
            acc[0] = acc[0].add(Money.dec(ln.get("quantity")).multiply(factor));
            firstLine.putIfAbsent(key, new java.util.HashMap<>(Map.of("line", ln, "factor", factor)));
        }
        for (Map.Entry<String, BigDecimal[]> e : wanted.entrySet()) {
            Map<String, Object> ln = (Map<String, Object>) firstLine.get(e.getKey()).get("line");
            BigDecimal factor = (BigDecimal) firstLine.get(e.getKey()).get("factor");
            String productId = (String) ln.get("productId");
            String variantId = (String) ln.get("variantId");
            BigDecimal billed = ledger.billedBase(billId, productId, variantId);
            if (billed.signum() <= 0) {
                throw ApiException.badRequest(notOnBill(billId, String.valueOf(ln.get("description"))));
            }
            BigDecimal earlier = ledger.returnedOnBillBase(billId, productId, variantId, (String) note.get("id"));
            List<SupplierReturnLedger.PoolLine> pool = ledger.pool(billId, productId, variantId, true);
            BigDecimal limit = billed;
            BigDecimal heldElsewhere = Money.ZERO;
            if (!pool.isEmpty()) {
                BigDecimal matched = Money.ZERO;
                for (SupplierReturnLedger.PoolLine p : pool) {
                    matched = matched.add(p.matched().multiply(p.line().factor()));
                }
                BigDecimal capacity = ledger.capacityBase(pool);
                heldElsewhere = matched.subtract(capacity).max(Money.ZERO);
                limit = Money.min(billed, capacity);
            }
            BigDecimal free = limit.subtract(earlier).max(Money.ZERO);
            BigDecimal want = e.getValue()[0];
            if (SupplierReturnLedger.q(want).compareTo(SupplierReturnLedger.q(free)) > 0) {
                throw ApiException.badRequest("Only " + inUnit(free, factor) + " of " + ln.get("description")
                        + " can still be returned against supplier bill " + number + ": it billed "
                        + inUnit(billed, factor) + ", earlier returns against it took " + inUnit(earlier, factor)
                        + (heldElsewhere.signum() > 0 ? " and supplier claims or returns without a bill already cover "
                                + inUnit(heldElsewhere, factor) + " of the received goods" : "")
                        + "; this return asks for " + inUnit(want, factor));
            }
        }
    }

    private static String inUnit(BigDecimal base, BigDecimal factor) {
        return JsNumbers.dec(SupplierReturnLedger.q(Money.div(base, factor)));
    }

    /**
     * Gap fix h03-F4: a note may name only a posted (or paid) bill of its supplier (inbound) or invoice of its customer
     * (outbound) — one partner's note used to lower another's bill. Returns that document's currency.
     */
    private String referencedDocumentCurrency(String documentId, String partnerId, boolean outbound, String functional,
            String orgId) {
        Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT \"partnerId\", \"documentType\"::text AS type,"
                + " status::text AS status, \"currencyId\" FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?")
                .params(documentId, orgId));
        boolean fits = doc != null && (outbound ? "sales_invoice" : "vendor_bill").equals(doc.get("type"))
                && partnerId.equals(doc.get("partnerId"))
                && ("posted".equals(doc.get("status")) || "paid".equals(doc.get("status")));
        if (!fits) {
            throw ApiException.badRequest(outbound ? "The referenced document must be a posted sales invoice of this"
                    + " customer" : "The referenced document must be a posted vendor bill of this supplier");
        }
        String currency = (String) doc.get("currencyId");
        return currency == null || currency.isBlank() ? functional : currency;
    }

    /**
     * Gap fix h03-F4: the note's rate to the functional currency. A note in the functional currency, or one stored at a
     * rate of 1 (a draft saved before the fix defaulted to 'USD' at 1), posts in the functional currency as before.
     */
    private BigDecimal noteRate(Map<String, Object> note) {
        Object code = note.get("currencyCode");
        BigDecimal rate = Money.dec(note.get("exchangeRate"));
        if (code == null || String.valueOf(code).equalsIgnoreCase(posting.baseCurrency()) || rate.signum() <= 0) {
            return BigDecimal.ONE;
        }
        return rate;
    }

    /**
     * Decimals of the tax that a note's prices hold: those of the company's currency, as on its bills (UGX has none), so
     * goods sent back take the very VAT with them that they came with; cents on a note in a foreign currency. A tax on
     * top of the price keeps its cents on every note, as before.
     */
    private int taxScale(Map<String, Object> note) {
        return noteRate(note).compareTo(BigDecimal.ONE) == 0 ? posting.baseScale() : 2;
    }

    /** {@code amount} (note currency) in the functional currency, to the cent. */
    private static BigDecimal functional(BigDecimal amount, BigDecimal rate) {
        return rate.compareTo(BigDecimal.ONE) == 0 ? amount
                : amount.multiply(rate).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    /** Tiny JSON object writer for the {@code customFields} stash. */
    private static final class JsonNodeText {
        static String of(String key, String value) {
            return "{\"" + key + "\":" + tools.jackson.databind.json.JsonMapper.builder().build()
                    .writeValueAsString(value) + "}";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadForPost(String id, String orgId) {
        Map<String, Object> note = SqlRows.one(DebitNote.class, jdbc.sql("SELECT * FROM \"DebitNote\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, orgId));
        if (note == null) {
            return null;
        }
        note.put("lines", lines(id));
        note.put("partner", SqlRows.one(Partner.class, jdbc.sql("SELECT * FROM \"Partner\" WHERE id = ?"
                + " AND \"organizationId\" = ?").params(note.get("partnerId"), orgId)));
        return note;
    }

    private List<Map<String, Object>> lines(Object noteId) {
        return SqlRows.list(DebitNoteLine.class, jdbc.sql("SELECT * FROM \"DebitNoteLine\" WHERE \"debitNoteId\" = ?")
                .param(noteId));
    }

    private static String partnerCol(Map<String, Object> note, String col) {
        @SuppressWarnings("unchecked")
        Map<String, Object> partner = (Map<String, Object>) note.get("partner");
        return partner == null ? null : (String) partner.get(col);
    }

    /** Post behind the debit_note approval gate; returned goods from a supplier take the RTV path. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> post(String id) {
        String orgId = org();
        Map<String, Object> note = loadForPost(id, orgId);
        if (note == null) {
            throw ApiException.notFound("Debit note not found");
        }
        if (!"draft".equals(note.get("status"))) {
            throw ApiException.badRequest("Cannot post debit note in status " + note.get("status"));
        }
        List<Map<String, Object>> noteLines = (List<Map<String, Object>>) note.get("lines");
        BigDecimal amount = Money.ZERO;
        for (Map<String, Object> ln : noteLines) {
            amount = amount.add(Money.dec(ln.get("subtotal")));
        }
        Map<String, Object> gate = approvals.checkOrRequestApproval("debit_note", id, Obj.of("amount",
                JsNumbers.js(amount), "direction", note.get("direction"), "reason", note.get("reason")));
        if (gate != null && Boolean.TRUE.equals(gate.get("needsApproval"))) {
            throw ApiException.badRequest("Approval required before posting debit note. Pending approval request "
                    + gate.get("requestId") + ".");
        }
        boolean outbound = "outbound".equals(note.get("direction"));
        if (!outbound && "inbound".equals(note.get("direction")) && "returned_goods".equals(note.get("reason"))) {
            return postSupplierReturn(note);
        }

        String journalCode = outbound ? "SALES" : "PURCH";
        String counterAccount = outbound ? determination.receivableAccount(partnerCol(note, "receivableAccountId"))
                : determination.payableAccount(partnerCol(note, "payableAccountId"));
        List<Line> postingLines = new ArrayList<>();
        // ACC-4 (B8): each line's tax (from its taxId) is part of the note: input VAT on a supplier's note, output VAT
        // on a note to a customer; the AR / AP leg carries subtotal + tax.
        Map<String, BigDecimal> taxByAccount = new java.util.LinkedHashMap<>();
        BigDecimal noteTax = Money.ZERO;
        BigDecimal noteNet = Money.ZERO;
        List<BigDecimal> nets = new ArrayList<>();
        for (Map<String, Object> ln : noteLines) {
            BigDecimal tax = lineTax(ln, outbound, taxByAccount, taxScale(note));
            BigDecimal price = Money.dec(ln.get("subtotal"));
            BigDecimal net = priceHoldsTax(ln) ? price.subtract(tax) : price;
            nets.add(net);
            noteNet = noteNet.add(net);
            noteTax = noteTax.add(tax);
            // Dr AR (outbound) / Cr AP (inbound) per line, tagged with the partner so the sub-ledger and ageing see it.
            String v = JsNumbers.dec(net.add(tax));
            String partnerId = (String) note.get("partnerId");
            postingLines.add(outbound ? new Line(counterAccount, v, null, partnerId, null, null, null, null)
                    : new Line(counterAccount, null, v, partnerId, null, null, null, null));
        }
        taxByAccount.forEach((acc, amt) -> postingLines.add(outbound ? Line.credit(acc, JsNumbers.dec(amt), "Output tax")
                : Line.debit(acc, JsNumbers.dec(amt), "Input tax")));
        BigDecimal noteTotal = noteNet.add(noteTax);
        BigDecimal netTotal = noteNet;
        BigDecimal taxTotal = noteTax;
        for (int i = 0; i < noteLines.size(); i++) {
            Map<String, Object> ln = noteLines.get(i);
            String accountId = null;
            if (ln.get("productId") != null) {
                Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT c.\"incomeAccountId\", c.\"expenseAccountId\""
                        + " FROM \"Product\" p LEFT JOIN \"ProductCategory\" c ON c.id = p.\"categoryId\" WHERE p.id = ?"
                        + " AND p.\"organizationId\" = ?").params(ln.get("productId"), orgId));
                if (product != null) {
                    if (outbound && product.get("incomeAccountId") != null) {
                        accountId = (String) product.get("incomeAccountId");
                    } else if (!outbound && "inbound".equals(note.get("direction"))
                            && product.get("expenseAccountId") != null) {
                        accountId = (String) product.get("expenseAccountId");
                    }
                }
            }
            if (accountId == null) {
                accountId = outbound ? determination.mapped("sales_revenue") : determination.mapped("default_expense");
            }
            // B1 (post-parity): Nest credited the expense leg too, so an inbound note never balanced. A supplier's
            // debit note raises what we owe: Dr expense / Cr AP.
            // B5: exact decimal into the engine (a double lost precision on large amounts)
            BigDecimal amt = nets.get(i);
            postingLines.add(outbound ? Line.credit(accountId, amt, null) : Line.debit(accountId, amt, null));
            // Control-account policy (V518, "close now"): the income / expense side is configuration (product category,
            // mapping); on a designated AR / AP account it would move AR / AP with no open item behind it.
            com.inventoryerp.accounting.application.ControlAccountGuards.assertNotControl(jdbc, orgId,
                    "Debit note line account (product category or default mapping)", accountId);
        }
        // Gap fix h03-F4: a note in another currency posts in that currency at its rate (it posted the foreign amounts
        // as functional ones).
        BigDecimal rate = noteRate(note);
        String text = (outbound ? "Debit note to customer" : "Debit note from supplier") + " " + note.get("noteNumber");
        PostingRequest request = rate.compareTo(BigDecimal.ONE) == 0
                ? PostingRequest.of(journalCode, (Instant) note.get("issueDate"), text, "debit_note", id,
                        "debit_note:" + id, postingLines)
                : new PostingRequest(journalCode, (Instant) note.get("issueDate"), text, (String) note.get("currencyCode"),
                        rate, "debit_note", id, null, "debit_note:" + id, null, null, null, postingLines);
        // The status claim, the journal and the flip land together; the claim serialises concurrent posts (P0-3).
        Map<String, Object> updated = tx.execute(st -> {
            Map<String, Object> row = markPosted(id, orgId);
            posting.post(request);
            jdbc.sql("UPDATE \"DebitNote\" SET subtotal = ?, \"taxAmount\" = ?, \"totalAmount\" = ? WHERE id = ?")
                    .params(netTotal, taxTotal, noteTotal, id).update();
            row.put("subtotal", netTotal);
            row.put("taxAmount", taxTotal);
            row.put("totalAmount", noteTotal);
            BigDecimal raised = raiseReferencedDocument((String) note.get("documentId"), outbound, noteTotal);
            recordDocumentAdjustment(id, raised);
            audit.recordInTx(AuditInput.of("DebitNote", id, "update", null, Obj.of("status", "posted")));
            return row;
        });
        events.publish("debit_note.posted", Obj.of("organizationId", orgId, "noteId", id, "direction",
                note.get("direction"), "amount", JsNumbers.dec(Money.dec(note.get("totalAmount")))));
        return updated;
    }

    /**
     * The line's price holds its tax (an inclusive one, like VAT in a shelf price): the tax is a part of the line, as
     * on the invoice and the bill. It was put on top: a note of 13,000 posted 15,340.
     */
    private boolean priceHoldsTax(Map<String, Object> ln) {
        return ln.get("taxId") != null && jdbc.sql("SELECT count(*) FROM \"Tax\" WHERE id = ? AND"
                + " \"organizationId\" = ? AND \"isInclusive\" AND NOT \"isGroup\" AND type::text <> 'withholding'")
                .params(ln.get("taxId"), org()).query(Long.class).single() > 0;
    }

    /**
     * Whether the goods of a returned line went into stock at the price with its tax, without input VAT: an order line
     * takes none from an inclusive tax, and the bill of its receipt adds none. Only a bill that received the goods
     * itself took it.
     */
    private boolean receivedWithTaxInCost(Map<String, Object> ln, String documentId, String orgId) {
        return documentId == null || jdbc.sql("SELECT count(*) FROM \"VendorBillReceiptMatch\" m JOIN"
                        + " \"DocumentLine\" l ON l.id = m.\"documentLineId\" WHERE m.\"organizationId\" = ?"
                        + " AND m.\"vendorBillId\" = ? AND m.vouchered AND l.\"productId\" = ?")
                .params(orgId, documentId, ln.get("productId")).query(Long.class).single() > 0;
    }

    /**
     * Tax of one note line at its tax's rate, accumulated per GL account: on top of the price, to the cent, or the part
     * of it when the price holds the tax ({@link #priceHoldsTax}), to {@code scale} decimals ({@link #taxScale}).
     */
    private BigDecimal lineTax(Map<String, Object> ln, boolean outbound, Map<String, BigDecimal> byAccount, int scale) {
        if (ln.get("taxId") == null) {
            return Money.ZERO;
        }
        Map<String, Object> tax = SqlRows.one(jdbc.sql("SELECT rate, \"accountId\", type::text AS type, \"isGroup\","
                + " \"isInclusive\" FROM \"Tax\" WHERE id = ? AND \"organizationId\" = ?")
                .params(ln.get("taxId"), org()));
        if (tax == null || "withholding".equals(tax.get("type"))) {
            return Money.ZERO;
        }
        if (Boolean.TRUE.equals(tax.get("isGroup"))) {
            // ADR-S071: a group applies its ordered children (exclusive; compound on the running total), one tax line
            // per account; withholding and reverse-charge children do not apply to a note.
            BigDecimal net = Money.dec(ln.get("subtotal"));
            BigDecimal total = Money.ZERO;
            for (Map<String, Object> c : SqlRows.list(jdbc.sql("SELECT t.rate, t.\"accountId\", t.\"isCompound\" FROM"
                    + " \"TaxGroupMember\" m JOIN \"Tax\" t ON t.id = m.\"childTaxId\" WHERE m.\"groupTaxId\" = ? AND"
                    + " m.\"organizationId\" = ? AND t.\"deletedAt\" IS NULL AND t.type::text <> 'withholding' AND NOT"
                    + " t.\"reverseCharge\" ORDER BY m.sequence").params(ln.get("taxId"), org()))) {
                BigDecimal base = Boolean.TRUE.equals(c.get("isCompound")) ? net.add(total) : net;
                BigDecimal amount = base.multiply(Money.dec(c.get("rate"))).divide(BigDecimal.valueOf(100), 2,
                        java.math.RoundingMode.HALF_UP);
                if (amount.signum() == 0) {
                    continue;
                }
                String account = outbound
                        ? (c.get("accountId") != null ? (String) c.get("accountId") : determination.mapped("tax_payable"))
                        : determination.mapped("tax_receivable");
                byAccount.merge(account, amount, BigDecimal::add);
                total = total.add(amount);
            }
            return total;
        }
        BigDecimal taxRate = Money.dec(tax.get("rate"));
        boolean held = Boolean.TRUE.equals(tax.get("isInclusive"));
        BigDecimal of = held ? taxRate.add(BigDecimal.valueOf(100)) : BigDecimal.valueOf(100);
        BigDecimal amount = Money.dec(ln.get("subtotal")).multiply(taxRate).divide(of, held ? scale : 2,
                java.math.RoundingMode.HALF_UP);
        if (amount.signum() == 0) {
            return Money.ZERO;
        }
        String account = outbound
                ? (tax.get("accountId") != null ? (String) tax.get("accountId") : determination.mapped("tax_payable"))
                : determination.mapped("tax_receivable");
        byAccount.merge(account, amount, BigDecimal::add);
        return amount;
    }

    /**
     * ACC-4 (B8): a note raised against a posted bill (from the supplier) or invoice (to the customer) adds to that
     * document's open amount, so it is settled with it and the sub-ledger matches the GL.
     */
    private BigDecimal raiseReferencedDocument(String documentId, boolean outbound, BigDecimal amount) {
        if (documentId == null || amount.signum() <= 0) {
            return Money.ZERO;
        }
        int raised = jdbc.sql("UPDATE \"Document\" SET \"amountResidual\" = \"amountResidual\" + ?, status = CASE WHEN status::text ="
                        + " 'paid' THEN 'posted'::\"DocumentStatus\" ELSE status END, \"paymentStatus\" = CASE WHEN"
                        + " \"amountPaid\" > 0 THEN 'partial'::\"PaymentStatus\" ELSE 'not_paid'::\"PaymentStatus\" END,"
                        + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text"
                        + " = ? AND status::text IN ('posted', 'paid')")
                .params(amount, documentId, org(), outbound ? "sales_invoice" : "vendor_bill").update();
        return raised > 0 ? amount : Money.ZERO;
    }

    /**
     * Document reversals (V520): what the note moved its referenced document's residual by (+ raised, − lowered), so a
     * reversal gives back exactly that.
     */
    private void recordDocumentAdjustment(String noteId, BigDecimal adjustment) {
        jdbc.sql("UPDATE \"DebitNote\" SET \"documentAdjustment\" = ? WHERE id = ?").params(adjustment, noteId).update();
    }

    /**
     * A returned-goods note settles that much of the referenced bill's open amount (never below zero); returns what it
     * actually took off the residual.
     */
    private BigDecimal lowerReferencedBill(String documentId, BigDecimal amount) {
        if (documentId == null || amount.signum() <= 0) {
            return Money.ZERO;
        }
        BigDecimal residual = jdbc.sql("SELECT \"amountResidual\" FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"documentType\"::text = 'vendor_bill' AND status::text = 'posted' FOR UPDATE")
                .params(documentId, org()).query(BigDecimal.class).optional().orElse(null);
        if (residual == null) {
            return Money.ZERO;
        }
        jdbc.sql("UPDATE \"Document\" SET \"amountResidual\" = GREATEST(\"amountResidual\" - ?, 0),"
                        + " status = CASE WHEN \"amountResidual\" - ? <= 0.005 THEN 'paid'::\"DocumentStatus\" ELSE status END,"
                        + " \"paymentStatus\" = CASE WHEN \"amountResidual\" - ? <= 0.005 THEN 'paid'::\"PaymentStatus\""
                        + " ELSE 'partial'::\"PaymentStatus\" END, \"updatedAt\" = " + NOW
                        + " WHERE id = ? AND \"organizationId\" = ? AND \"documentType\"::text = 'vendor_bill'"
                        + " AND status::text = 'posted'")
                .params(amount, amount, amount, documentId, org()).update();
        return residual.signum() <= 0 ? Money.ZERO : residual.min(amount);
    }

    /** Purchase price variance, the stock adjustment expense account when no PPV account is mapped. */
    private String returnVarianceAccount() {
        try {
            return determination.mapped("purchase_price_variance");
        } catch (RuntimeException e) {
            return determination.mapped("stock_adjustment_expense");
        }
    }

    private Map<String, Object> markPosted(String id, String orgId) {
        Map<String, Object> row = SqlRows.one(DebitNote.class, jdbc.sql("UPDATE \"DebitNote\" SET status = 'posted',"
                        + " \"postedAt\" = " + NOW + ", \"postedById\" = ?, \"updatedAt\" = " + NOW + " WHERE id = ?"
                        + " AND \"organizationId\" = ? AND status = 'draft' AND \"deletedAt\" IS NULL RETURNING *")
                .params(user(), id, orgId));
        if (row == null) {
            // P0-3: only one concurrent post can claim the draft; the loser must not move stock or post again.
            throw ApiException.conflict("Debit note was already posted by another request");
        }
        return row;
    }

    /**
     * Return-to-vendor: ship stock back at cost (quantity-only issue) and post Dr AP (gross) / Cr Stock Valuation and
     * Cr input VAT, with the supplier-credit vs cost variance to purchase price variance. The referenced bill's open
     * amount drops by the note's gross so the supplier is not paid for returned goods. One transaction. (Review
     * 2026-11-15, P-5: Nest posted the net price only, kept the VAT, left the bill's residual and used the stock
     * adjustment accounts.)
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> postSupplierReturn(Map<String, Object> note) {
        String orgId = org();
        String id = (String) note.get("id");
        String documentId = (String) note.get("documentId");
        BigDecimal rate = noteRate(note);
        String foreignCurrency = rate.compareTo(BigDecimal.ONE) == 0 ? null : (String) note.get("currencyCode");
        int taxScale = taxScale(note);
        Map<String, Object> updated = tx.execute(st -> {
            Map<String, Object> claimed = markPosted(id, orgId);
            if (documentId != null) {
                assertBillReturnable(note, documentId, orgId);
            }
            Map<String, Object> chosen = chosenReturnLocation(note, orgId);
            String apAccount = determination.payableAccount(partnerCol(note, "payableAccountId"));
            List<Line> postingLines = new ArrayList<>();
            // The supplier's credit (AP part) in the note currency and in the functional one; GRNI cleared.
            BigDecimal apForeign = Money.ZERO;
            BigDecimal apFunctional = Money.ZERO;
            BigDecimal grniCleared = Money.ZERO;
            Map<String, BigDecimal> taxByAccount = new java.util.LinkedHashMap<>();
            BigDecimal noteTax = Money.ZERO;
            BigDecimal noteSubtotal = Money.ZERO;
            String variance = returnVarianceAccount();
            for (Map<String, Object> ln : (List<Map<String, Object>>) note.get("lines")) {
                BigDecimal price = Money.dec(ln.get("subtotal"));
                BigDecimal qty = Money.dec(ln.get("quantity"));
                Map<String, Object> product = ln.get("productId") == null ? null : SqlRows.one(jdbc.sql("SELECT"
                        + " \"trackInventory\", \"batchTracking\", \"productType\"::text AS \"productType\" FROM"
                        + " \"Product\" WHERE id = ?"
                        + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(ln.get("productId"), orgId));
                boolean isStock = product != null && Boolean.TRUE.equals(product.get("trackInventory"))
                        && ("stockable".equals(product.get("productType"))
                                || "consumable".equals(product.get("productType")));
                boolean holdsTax = priceHoldsTax(ln);
                boolean taxTaken = !holdsTax || !isStock || !receivedWithTaxInCost(ln, documentId, orgId);
                BigDecimal tax = taxTaken ? lineTax(ln, false, new java.util.LinkedHashMap<>(), taxScale) : Money.ZERO;
                noteTax = noteTax.add(tax);
                noteSubtotal = noteSubtotal.add(holdsTax ? price.subtract(tax) : price);
                // Gap fix h03-F4: a return that names no bill takes the supplier's open (unbilled) receipt quantity, as
                // a bill would. Goods of a receipt without an order clear its GRNI at the receipt cost and carry no
                // supplier credit (they were never billed); goods of a purchase-order receipt reduce the payable its
                // voucher raised. Either way the receipt keeps that much less open to bill.
                List<Consumed> consumed = documentId == null && isStock && qty.signum() > 0
                        ? consumeOpenReceipts(note, ln, orgId) : List.of();
                BigDecimal grniQty = Money.ZERO;
                BigDecimal grniValue = Money.ZERO;
                for (Consumed c : consumed) {
                    if (!c.vouchered()) {
                        grniQty = grniQty.add(c.noteQuantity());
                        grniValue = grniValue.add(Money.round(c.receiptQuantity().multiply(c.unitCost())));
                    }
                }
                BigDecimal apPrice = grniQty.signum() == 0 ? price
                        : Money.round(Money.div(price.multiply(qty.subtract(grniQty).max(Money.ZERO)), qty));
                Map<String, Object> apLine = new java.util.HashMap<>(ln);
                apLine.put("subtotal", apPrice);
                BigDecimal apTax = taxTaken ? lineTax(apLine, false, taxByAccount, taxScale) : Money.ZERO;
                apPrice = holdsTax ? apPrice.subtract(apTax) : apPrice;
                apForeign = apForeign.add(apPrice).add(apTax);
                BigDecimal apPriceFunctional = functional(apPrice, rate);
                apFunctional = apFunctional.add(apPriceFunctional);
                grniCleared = grniCleared.add(grniValue);
                // IIP F7 / M-20: the goods leave from each receipt's own warehouse (or the location the note names),
                // in the receipt line's lot — one issue per (location, lot), not the whole line from the first one.
                List<ReturnPart> parts = returnParts(consumed, chosen, qty, orgId);
                if (isStock && qty.signum() > 0 && !parts.isEmpty()) {
                    BigDecimal cost = Money.ZERO;
                    // IIP R1 (P3-5): the parts of one product in the engine's lock order (by location, then lot),
                    // not receipt order, so two returns of the same product cannot take the quant locks crosswise.
                    for (ReturnPart part : StockMove.inLockOrder(parts, ReturnPart::locationId,
                            ReturnPart::batchNumber)) {
                        StockMove move = StockMove.of((String) ln.get("productId"), part.locationId(), part.quantity())
                                .variant((String) ln.get("variantId"))
                                .uom((String) ln.get("uomId"), ln.get("uomFactor") == null ? null
                                        : Money.dec(ln.get("uomFactor")))
                                .moveType("return_to_supplier").skipGl().requireAvailable(true)
                                .source("debit_note", id).reference((String) note.get("noteNumber"))
                                .honourReservations(null); // K1 (F5): a return to the supplier leaves reserved stock
                        if (part.batchNumber() != null && Boolean.TRUE.equals(product.get("batchTracking"))) {
                            move.batch(part.batchNumber()).strategy("MANUAL");
                        }
                        Issued issueRes = stock.issue(move);
                        BigDecimal partCost = issueRes == null ? Money.ZERO : Money.dec(issueRes.totalValue());
                        if (partCost.signum() > 0) {
                            // IPR GL-8 (deviation): credit the account the product's receipts debit (its STOCK_IN rule
                            // or inventory account override), not the organisation's stock valuation account, so the
                            // per-account tie-out keeps following the product.
                            String stockAccount = stockPosting.stockAccount((String) ln.get("productId"), partCost);
                            postingLines.add(com.inventoryerp.inventory.application.StockPostingService.stampLine(
                                    Line.credit(stockAccount, JsNumbers.dec(partCost), null),
                                    (String) ln.get("productId"), part.locationId()));
                        }
                        cost = cost.add(partCost);
                    }
                    // Return variance: supplier credit (price) plus GRNI cleared vs the stock cost removed.
                    BigDecimal diff = apPriceFunctional.add(grniValue).subtract(cost);
                    if (diff.signum() > 0) {
                        postingLines.add(Line.credit(variance, JsNumbers.dec(diff), "Return price variance"));
                    } else if (diff.signum() < 0) {
                        postingLines.add(Line.debit(variance, JsNumbers.dec(diff.negate()), "Return price variance"));
                    }
                } else if (apPriceFunctional.signum() > 0) {
                    // Non-stock line on an RTV (e.g. a credited service/fee): reduce expense.
                    postingLines.add(Line.credit(determination.mapped("default_expense"),
                            JsNumbers.dec(apPriceFunctional), null));
                }
            }
            for (Map.Entry<String, BigDecimal> t : taxByAccount.entrySet()) {
                BigDecimal taxFunctional = functional(t.getValue(), rate);
                apFunctional = apFunctional.add(taxFunctional);
                postingLines.add(Line.credit(t.getKey(), JsNumbers.dec(taxFunctional), "Input tax reversal"));
            }
            if (grniCleared.signum() > 0) {
                postingLines.addFirst(Line.debit(determination.mapped("grni_accrued"), JsNumbers.dec(grniCleared),
                        "GRNI cleared by return"));
            }
            if (apFunctional.signum() > 0) {
                Line ap = new Line(apAccount, JsNumbers.dec(apFunctional), null, (String) note.get("partnerId"), null,
                        null, null, null);
                postingLines.addFirst(foreignCurrency == null ? ap : ap.inCurrency(foreignCurrency,
                        JsNumbers.dec(apForeign)));
            }
            if (!postingLines.isEmpty()) {
                posting.post(PostingRequest.of("PURCH", (Instant) note.get("issueDate"), "Return to vendor "
                        + note.get("noteNumber"), "debit_note", id, "debit_note_rtv:" + id, postingLines));
            }
            BigDecimal noteTotal = noteSubtotal.add(noteTax);
            jdbc.sql("UPDATE \"DebitNote\" SET subtotal = ?, \"taxAmount\" = ?, \"totalAmount\" = ? WHERE id = ?")
                    .params(noteSubtotal, noteTax, noteTotal, id).update();
            claimed.put("subtotal", noteSubtotal);
            claimed.put("taxAmount", noteTax);
            claimed.put("totalAmount", noteTotal);
            BigDecimal lowered = lowerReferencedBill(documentId, apForeign);
            recordDocumentAdjustment(id, lowered.negate());
            return claimed;
        });
        audit.record(AuditInput.of("DebitNote", id, "update", null, Obj.of("status", "posted", "kind",
                "return_to_vendor")));
        events.publish("debit_note.posted", Obj.of("organizationId", orgId, "noteId", id, "direction",
                note.get("direction"), "amount", JsNumbers.dec(Money.dec(note.get("totalAmount")))));
        return updated;
    }

    /** RTV source warehouse the note names (the stashed {@code customFields.locationId}), else {@code null}. */
    private Map<String, Object> chosenReturnLocation(Map<String, Object> note, String orgId) {
        Object custom = note.get("customFields");
        String stashed = null;
        if (custom instanceof JsonNode node && node.has("locationId") && !node.get("locationId").isNull()) {
            stashed = node.get("locationId").asString();
        } else if (custom instanceof Map<?, ?> m && m.get("locationId") != null) {
            stashed = String.valueOf(m.get("locationId"));
        }
        if (stashed != null && !stashed.isEmpty()) {
            Map<String, Object> loc = SqlRows.one(jdbc.sql("SELECT * FROM \"InventoryLocation\" WHERE id = ?"
                    + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(stashed, orgId));
            // IIP M-20: the named location is in the user's data scope and holds stock (not a virtual or transit one).
            if (loc == null) {
                throw ApiException.badRequest("The return location no longer exists");
            }
            if (locationScope != null) {
                locationScope.assertAllowed(stashed);
            }
            String type = String.valueOf(loc.get("type"));
            if ("virtual".equals(type) || "transit".equals(type)) {
                throw ApiException.badRequest("Goods are returned to a supplier from a stock location, not from "
                        + loc.get("name") + " (" + type + ")");
            }
            return loc;
        }
        return null;
    }

    /** One stock issue of a return line: where from, how much (in the note line's unit) and which lot. */
    private record ReturnPart(String locationId, BigDecimal quantity, String batchNumber) {}

    /**
     * IIP F7: the issues of a returned line. The receipt quantities it consumed, grouped by (warehouse, lot): from the
     * location the note names when it names one, else each receipt's warehouse; what no receipt covers (a return
     * against a bill) from the named location, else the default return warehouse.
     */
    private List<ReturnPart> returnParts(List<Consumed> consumed, Map<String, Object> chosen, BigDecimal qty,
            String orgId) {
        Map<List<String>, BigDecimal> grouped = new java.util.LinkedHashMap<>();
        BigDecimal covered = Money.ZERO;
        String fallback = null;
        for (Consumed c : consumed) {
            String loc = chosen != null ? (String) chosen.get("id") : c.warehouseId();
            if (loc == null) {
                if (fallback == null) {
                    Map<String, Object> d = defaultReturnLocation(orgId);
                    fallback = d == null ? null : (String) d.get("id");
                }
                loc = fallback;
            }
            if (loc == null) {
                continue;
            }
            String lot = c.batchNumber() == null || c.batchNumber().isBlank() ? null : c.batchNumber();
            grouped.merge(java.util.Arrays.asList(loc, lot), c.noteQuantity(), BigDecimal::add);
            covered = covered.add(c.noteQuantity());
        }
        BigDecimal rest = qty.subtract(covered);
        if (rest.signum() > 0) {
            String loc = chosen != null ? (String) chosen.get("id") : null;
            if (loc == null) {
                Map<String, Object> d = defaultReturnLocation(orgId);
                loc = d == null ? null : (String) d.get("id");
            }
            if (loc != null) {
                grouped.merge(java.util.Arrays.asList(loc, null), rest, BigDecimal::add);
            }
        }
        List<ReturnPart> out = new ArrayList<>();
        grouped.forEach((k, v) -> out.add(new ReturnPart(k.get(0), v, k.get(1))));
        return out;
    }

    /**
     * Gap fix h03-F4: the warehouse a return without a named location (and without a receipt to return from) ships
     * from — the organisation's first active warehouse, by creation, not an arbitrary one.
     */
    private Map<String, Object> defaultReturnLocation(String orgId) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"InventoryLocation\" WHERE \"organizationId\" = ? AND type ="
                + " 'warehouse' AND \"isActive\" = true AND \"deletedAt\" IS NULL ORDER BY \"createdAt\", id LIMIT 1")
                .param(orgId));
    }

    /** Open receipt quantity a return took: in the note line's unit and the receipt line's, at the receipt cost. */
    private record Consumed(String receiptLineId, BigDecimal noteQuantity, BigDecimal receiptQuantity,
            boolean vouchered, BigDecimal unitCost, String warehouseId, String batchNumber) {}

    /**
     * Gap fix h03-F4: take a returned line's quantity off the supplier's open (unbilled) posted receipt lines of the
     * product and variant, oldest first, locked in the bill matcher's order so a bill and a return cannot both take the
     * same quantity. Each take is recorded ({@code DebitNoteReceiptMatch}) so a reversal of the note gives it back.
     */
    private List<Consumed> consumeOpenReceipts(Map<String, Object> note, Map<String, Object> ln, String orgId) {
        String productId = (String) ln.get("productId");
        BigDecimal remaining = Money.dec(ln.get("quantity"));
        BigDecimal noteFactor = ln.get("uomFactor") != null && Money.dec(ln.get("uomFactor")).signum() > 0
                ? Money.dec(ln.get("uomFactor")) : units.factorToBase(productId, (String) ln.get("uomId"));
        List<Map<String, Object>> open = SqlRows.list(jdbc.sql("SELECT l.id, l.quantity, l.\"billedQuantity\","
                        + " l.\"unitCost\", l.\"uomFactor\", l.\"uomId\", l.\"batchNumber\", r.\"purchaseOrderId\","
                        + " r.\"warehouseId\","
                        + " (SELECT COALESCE(sum(b.quantity), 0) FROM \"VendorBillReceiptMatch\" b WHERE"
                        + " b.\"goodsReceiptLineId\" = l.id AND b.\"organizationId\" = l.\"organizationId\") AS"
                        + " \"billMatched\" FROM"
                        + " \"GoodsReceiptLine\" l JOIN \"GoodsReceiptNote\" r ON r.id = l.\"goodsReceiptId\" WHERE"
                        + " l.\"organizationId\" = ? AND l.\"productId\" = ? AND l.\"variantId\" IS NOT DISTINCT FROM ?"
                        + " AND r.\"organizationId\" = ? AND r.status = 'posted' AND r.\"partnerId\" = ?"
                        + " AND l.quantity > l.\"billedQuantity\""
                        + " ORDER BY r.\"receivedAt\" ASC, l.\"lineNumber\" ASC, l.id ASC FOR UPDATE OF l")
                .params(orgId, productId, ln.get("variantId"), orgId, note.get("partnerId")));
        if (!open.isEmpty()) {
            // The row lock may have waited for a receipt reversal; the joined status above is from before the wait,
            // so a fresh read decides which receipts are still posted.
            java.util.Set<String> posted = new java.util.HashSet<>(jdbc.sql("SELECT l.id FROM \"GoodsReceiptLine\" l"
                    + " JOIN \"GoodsReceiptNote\" r ON r.id = l.\"goodsReceiptId\" WHERE l.id = ANY(?::text[]) AND"
                    + " l.\"organizationId\" = ? AND r.status = 'posted'").params(open.stream()
                    .map(l -> (String) l.get("id")).toArray(String[]::new), orgId).query(String.class).list());
            open = open.stream().filter(l -> posted.contains((String) l.get("id"))).toList();
        }
        // Purchase readiness H4 (2026-11-27): verified / settled claim quantities on a receipt line are not open to a
        // return either (a claim on an order receipt does not move billedQuantity).
        List<String> openIds = open.stream().map(l -> (String) l.get("id")).toList();
        Map<String, BigDecimal> claimedQty = ledger.reservedByClaims(openIds);
        Map<String, BigDecimal> returnedQty = ledger.returnedByMatch(openIds);
        List<Consumed> out = new ArrayList<>();
        for (Map<String, Object> l : open) {
            if (remaining.signum() <= 0) {
                break;
            }
            String lineId = (String) l.get("id");
            BigDecimal physical = Money.dec(l.get("quantity")).subtract(Money.dec(l.get("billMatched")))
                    .subtract(returnedQty.getOrDefault(lineId, Money.ZERO))
                    .subtract(claimedQty.getOrDefault(lineId, Money.ZERO));
            BigDecimal openQty = Money.min(Money.dec(l.get("quantity")).subtract(Money.dec(l.get("billedQuantity"))),
                    physical);
            if (openQty.signum() <= 0) {
                continue;
            }
            BigDecimal receiptFactor = l.get("uomFactor") != null && Money.dec(l.get("uomFactor")).signum() > 0
                    ? Money.dec(l.get("uomFactor")) : units.factorToBase(productId, (String) l.get("uomId"));
            // Multiply before dividing so whole units stay exact (24 Piece of a Box-24 line is exactly 1 Box).
            BigDecimal openInNote = Money.div(openQty.multiply(receiptFactor), noteFactor);
            BigDecimal take = Money.min(openInNote, remaining);
            BigDecimal takeInReceipt = take.compareTo(openInNote) == 0 ? openQty
                    : Money.div(take.multiply(noteFactor), receiptFactor).setScale(6, java.math.RoundingMode.HALF_UP);
            jdbc.sql("UPDATE \"GoodsReceiptLine\" SET \"billedQuantity\" = \"billedQuantity\" + ? WHERE id = ? AND"
                    + " \"organizationId\" = ?").params(takeInReceipt, l.get("id"), orgId).update();
            jdbc.sql("INSERT INTO \"DebitNoteReceiptMatch\" (id, \"organizationId\", \"debitNoteId\", \"debitNoteLineId\","
                            + " \"goodsReceiptLineId\", quantity, vouchered, \"unitCost\") VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), orgId, note.get("id"), ln.get("id"), l.get("id"), takeInReceipt,
                            l.get("purchaseOrderId") != null, Money.dec(l.get("unitCost")))
                    .update();
            out.add(new Consumed((String) l.get("id"), take, takeInReceipt, l.get("purchaseOrderId") != null,
                    Money.dec(l.get("unitCost")), (String) l.get("warehouseId"), (String) l.get("batchNumber")));
            remaining = remaining.subtract(take);
        }
        if (SupplierReturnLedger.q(remaining).signum() > 0) {
            refuseUnopenedReturn(note, ln, Money.dec(ln.get("quantity")).subtract(remaining), orgId);
        }
        return out;
    }

    /**
     * Purchase readiness MEDIUM #5 (2026-11-27): a return that names no bill can send back only goods still open on
     * the supplier's unbilled receipts. Billed goods must be returned against their bill (so the bill is credited, not
     * left with an unapplied debit); goods never received from the supplier cannot be returned to it.
     */
    private void refuseUnopenedReturn(Map<String, Object> note, Map<String, Object> ln, BigDecimal taken,
            String orgId) {
        List<String> bills = jdbc.sql("SELECT DISTINCT d.\"documentNumber\" FROM \"DocumentLine\" dl JOIN \"Document\""
                + " d ON d.id = dl.\"documentId\" WHERE d.\"organizationId\" = ? AND d.\"partnerId\" = ? AND"
                + " d.\"documentType\"::text = 'vendor_bill' AND d.status::text IN ('posted', 'paid') AND"
                + " dl.\"productId\" = ? AND dl.\"variantId\" IS NOT DISTINCT FROM ? ORDER BY 1 LIMIT 5")
                .params(orgId, note.get("partnerId"), ln.get("productId"), ln.get("variantId")).query(String.class)
                .list();
        String asked = JsNumbers.dec(SupplierReturnLedger.q(Money.dec(ln.get("quantity"))));
        if (!bills.isEmpty()) {
            throw ApiException.badRequest("Only " + JsNumbers.dec(SupplierReturnLedger.q(taken)) + " of "
                    + ln.get("description") + " are open on unbilled receipts from this supplier (this return asks for "
                    + asked + "); the rest is already billed — name the supplier bill (" + String.join(", ", bills)
                    + ") on the return so that bill is credited");
        }
        throw ApiException.badRequest("Only " + JsNumbers.dec(SupplierReturnLedger.q(taken)) + " of "
                + ln.get("description") + " received from this supplier are still open to return; this return asks for "
                + asked);
    }

    /**
     * Gap fix h03-F4: a reversed return gives the receipt quantity it took back to its receipt lines (open to bill
     * again; the mirrored journal restores their GRNI or payable).
     */
    private void releaseReceiptMatches(String noteId, String orgId) {
        List<Map<String, Object>> matches = SqlRows.list(jdbc.sql("SELECT m.\"goodsReceiptLineId\", m.quantity FROM"
                + " \"DebitNoteReceiptMatch\" m JOIN \"GoodsReceiptLine\" l ON l.id = m.\"goodsReceiptLineId\" JOIN"
                + " \"GoodsReceiptNote\" r ON r.id = l.\"goodsReceiptId\" WHERE m.\"organizationId\" = ? AND"
                + " m.\"debitNoteId\" = ? AND m.\"releasedAt\" IS NULL ORDER BY r.\"receivedAt\", l.\"lineNumber\", l.id"
                + " FOR UPDATE OF l").params(orgId, noteId));
        for (Map<String, Object> m : matches) {
            jdbc.sql("UPDATE \"GoodsReceiptLine\" SET \"billedQuantity\" = GREATEST(0, \"billedQuantity\" - ?) WHERE"
                    + " id = ? AND \"organizationId\" = ?").params(m.get("quantity"), m.get("goodsReceiptLineId"), orgId)
                    .update();
        }
        jdbc.sql("UPDATE \"DebitNoteReceiptMatch\" SET \"releasedAt\" = " + NOW + " WHERE \"organizationId\" = ? AND"
                + " \"debitNoteId\" = ? AND \"releasedAt\" IS NULL").params(orgId, noteId).update();
    }

    /** Cancel a draft (a posted note is reversed with {@link #reverse}). */
    public Map<String, Object> cancel(String id) {
        String orgId = org();
        Map<String, Object> note = SqlRows.one(DebitNote.class, jdbc.sql("SELECT * FROM \"DebitNote\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, orgId));
        if (note == null) {
            throw ApiException.notFound("Debit note not found");
        }
        if ("posted".equals(note.get("status"))) {
            throw ApiException.badRequest("Cannot cancel a posted debit note; reverse it instead"
                    + " (PATCH /procurement/debit-notes/" + id + "/reverse)");
        }
        if ("reversed".equals(note.get("status"))) {
            throw ApiException.badRequest("Debit note " + note.get("noteNumber") + " is already reversed");
        }
        Map<String, Object> row = SqlRows.one(DebitNote.class, jdbc.sql("UPDATE \"DebitNote\" SET status = 'cancelled',"
                + " \"updatedAt\" = " + NOW + " WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL"
                + " RETURNING *").params(id, orgId));
        if (row == null) {
            throw new IllegalStateException("No record was found for an update.");
        }
        return row;
    }

    // ------------------------------------------------------------------ reversal

    private com.inventoryerp.inventory.application.StockPostingService stockPosting;

    /** IPR GL-8: the product's stock account for a return to vendor. */
    @org.springframework.beans.factory.annotation.Autowired
    void setStockPosting(com.inventoryerp.inventory.application.StockPostingService stockPosting) {
        this.stockPosting = stockPosting;
    }

    private com.inventoryerp.accounting.application.DocumentReversalService reversals;

    @org.springframework.beans.factory.annotation.Autowired
    void setReversals(com.inventoryerp.accounting.application.DocumentReversalService reversals) {
        this.reversals = reversals;
    }

    private static final BigDecimal CENT = new BigDecimal("0.005");

    /**
     * Debit-note document reversal (owner decision 2026-11-17; a posted note could not be cancelled and its only undo
     * was the generic journal reversal). With a reason, behind the {@code debit_note_reverse} approval gate, the
     * {@code debit_note:reverse} permission and the {@code document_reversal} separation-of-duties pair, in one
     * transaction under row locks on the referenced invoice / bill and the note:
     * <ul>
     *   <li>sub-ledger: what the note did to its referenced document is given back — a note that raised the open amount
     *       ({@code documentAdjustment} &gt; 0) lowers it again, refused when that part was already paid (void the
     *       payments first); a return-to-vendor that lowered the bill raises it again. A note posted before V520 has no
     *       recorded adjustment: a raise is taken as its total, a lowering as min(total, payable − paid − residual). A
     *       referenced document that is cancelled is left alone;</li>
     *   <li>GL: its {@code debit_note} entries (note and return-to-vendor) are mirrored by {@link PostingService#reverse};</li>
     *   <li>stock: goods a return-to-vendor shipped back come back in at the cost they left at ({@code reversal_in},
     *       no separate GL: the mirrored entry restores the stock valuation);</li>
     *   <li>the note becomes {@code reversed} and a {@code DocumentReversal} row keeps reason, who, when and the entries.</li>
     * </ul>
     * A replay on a reversed note returns it unchanged.
     */
    public Map<String, Object> reverse(String id, String reasonIn) {
        String orgId = org();
        Map<String, Object> note = SqlRows.one(DebitNote.class, jdbc.sql("SELECT * FROM \"DebitNote\" WHERE id = ?"
                + " AND \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(id, orgId));
        if (note == null) {
            throw ApiException.notFound("Debit note not found");
        }
        if ("reversed".equals(note.get("status"))) {
            return reversedView(id);
        }
        String reason = reversals.requireReason(reasonIn, "reverse a debit note");
        String number = (String) note.get("noteNumber");
        if (!"posted".equals(note.get("status"))) {
            throw ApiException.badRequest("Only a posted debit note can be reversed (debit note " + number + " is "
                    + note.get("status") + "; cancel a draft instead)");
        }
        reversals.requireApproval("debit_note_reverse", id, "debit note " + number, Money.dec(note.get("totalAmount")));
        reversals.assertSeparated("DebitNote", id, java.util.Arrays.asList((String) note.get("createdBy"),
                (String) note.get("postedById")));
        tx.executeWithoutResult(st -> {
            String documentId = (String) note.get("documentId");
            if (documentId != null) {
                jdbc.sql("SELECT id FROM \"Document\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE")
                        .params(documentId, orgId).query().listOfRows();
            }
            Map<String, Object> locked = SqlRows.one(jdbc.sql("SELECT status, \"totalAmount\", \"documentAdjustment\","
                    + " direction, reason::text AS reason FROM \"DebitNote\" WHERE id = ? AND \"organizationId\" = ?"
                    + " FOR UPDATE").params(id, orgId));
            if ("reversed".equals(locked.get("status"))) {
                return; // a concurrent reversal won the lock: replay
            }
            if (!"posted".equals(locked.get("status"))) {
                throw ApiException.badRequest("Only a posted debit note can be reversed");
            }
            boolean rtv = "inbound".equals(locked.get("direction")) && "returned_goods".equals(locked.get("reason"));
            BigDecimal total = Money.dec(locked.get("totalAmount"));
            List<Map<String, Object>> unwound = new ArrayList<>();
            if (documentId != null) {
                unwound.addAll(restoreReferencedDocument(documentId, number, rtv, total,
                        locked.get("documentAdjustment") == null ? null : Money.dec(locked.get("documentAdjustment"))));
            }
            String text = "Reversal of debit note " + number + ": " + reason;
            for (String entryId : jdbc.sql("SELECT id FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND"
                    + " \"sourceType\" = 'debit_note' AND \"sourceId\" = ? AND status = 'posted' ORDER BY \"postedAt\", id")
                    .params(orgId, id).query(String.class).list()) {
                posting.reverse(entryId, null, text);
            }
            if (rtv) {
                bringBackReturnedStock(id, number);
                releaseReceiptMatches(id, orgId);
            }
            jdbc.sql("UPDATE \"DebitNote\" SET status = 'reversed', \"updatedAt\" = " + NOW + ", \"updatedBy\" = ?"
                    + " WHERE id = ?").params(user(), id).update();
            reversals.record(new com.inventoryerp.accounting.application.DocumentReversalService.Recording("debit_note",
                    id, number, (String) note.get("partnerId"), reason, "DebitNote", List.of("debit_note"),
                    List.of("debit_note_reversal"), unwound));
        });
        return reversedView(id);
    }

    /** Undo the note's effect on its referenced invoice / bill; the unwound adjustment for the reversal record. */
    private List<Map<String, Object>> restoreReferencedDocument(String documentId, String number, boolean rtv,
            BigDecimal total, BigDecimal recorded) {
        Map<String, Object> doc = SqlRows.one(jdbc.sql("SELECT id, \"documentNumber\", \"documentType\"::text AS type,"
                + " status::text AS status, \"totalAmount\", \"withholdingAmount\", \"amountPaid\", \"amountResidual\""
                + " FROM \"Document\" WHERE id = ? AND \"organizationId\" = ?").params(documentId, org()));
        if (doc == null || !("posted".equals(doc.get("status")) || "paid".equals(doc.get("status")))) {
            return List.of();
        }
        BigDecimal residual = Money.dec(doc.get("amountResidual"));
        BigDecimal payable = Money.dec(doc.get("totalAmount")).subtract(Money.dec(doc.get("withholdingAmount")));
        BigDecimal paid = Money.dec(doc.get("amountPaid"));
        BigDecimal delta;
        if (!rtv) {
            BigDecimal raised = recorded != null ? recorded : total;
            if (raised.signum() <= 0) {
                return List.of();
            }
            if (residual.add(CENT).compareTo(raised) < 0) {
                List<Map<String, Object>> payments = reversals.appliedPayments(documentId);
                throw ApiException.badRequest("Debit note " + number + " cannot be reversed: the " + JsNumbers.dec(raised)
                        + " it added to " + doc.get("documentNumber") + " is already settled (open " + JsNumbers.dec(residual)
                        + ")" + (payments.isEmpty() ? "" : "; void " + com.inventoryerp.accounting.application
                                .DocumentReversalService.describePayments(payments) + " first") + ".");
            }
            delta = raised.negate();
        } else {
            BigDecimal lowered = recorded != null ? recorded.negate()
                    : total.min(payable.subtract(paid).subtract(residual).max(Money.ZERO));
            if (lowered.signum() <= 0) {
                return List.of();
            }
            delta = lowered;
        }
        BigDecimal newResidual = residual.add(delta).max(Money.ZERO);
        String paymentStatus = newResidual.compareTo(CENT) <= 0 ? "paid" : paid.signum() > 0
                || newResidual.compareTo(payable) < 0 ? "partial" : "not_paid";
        String status = newResidual.compareTo(CENT) <= 0 ? "paid" : "posted";
        jdbc.sql("UPDATE \"Document\" SET \"amountResidual\" = ?, \"paymentStatus\" = ?::\"PaymentStatus\", status ="
                        + " ?::\"DocumentStatus\", \"updatedAt\" = " + NOW + " WHERE id = ?")
                .params(newResidual, paymentStatus, status, documentId).update();
        return List.of(Obj.of("kind", rtv ? "bill_residual_restored" : "document_residual_lowered", "documentId",
                documentId, "documentNumber", doc.get("documentNumber"), "amount", JsNumbers.dec(delta.abs()),
                "residualBefore", JsNumbers.dec(residual), "residualAfter", JsNumbers.dec(newResidual)));
    }

    private StockReversalService stockReturns;

    /** R1: goods back from the supplier return against the shipment's own rows. */
    @org.springframework.beans.factory.annotation.Autowired
    void setStockReturns(StockReversalService stockReturns) {
        this.stockReturns = stockReturns;
    }

    /** Receive back what a return-to-vendor shipped out, at the cost it left at (once per note; no GL of its own). */
    private void bringBackReturnedStock(String id, String number) {
        long done = jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"referenceType\" = 'debit_note_reversal'"
                + " AND \"referenceId\" = ? AND \"organizationId\" = ?").params(id, org()).query(Long.class).single();
        if (done > 0) {
            return;
        }
        long shipped = jdbc.sql("SELECT count(*) FROM \"InventoryLedger\" WHERE \"referenceType\" = 'debit_note' AND"
                + " \"referenceId\" = ? AND \"organizationId\" = ? AND \"quantityChange\" < 0").params(id, org())
                .query(Long.class).single();
        if (shipped == 0) {
            return;
        }
        try {
            // R1: back onto the lot, expiry, serial, location and cost each unit was shipped out from.
            stockReturns.returnFromSource(new StockReversalService.ReturnFromSource(
                    StockReversalService.IssueSource.of("debit_note", id), null, "debit_note_reversal", id, number,
                    "Goods back from supplier on reversal of debit note " + number, null, null, false, "reversal_in"));
        } catch (ApiException e) {
            throw ApiException.badRequest("Cannot reverse debit note " + number + ": the returned goods cannot be"
                    + " taken back into stock (" + e.getMessage() + ")");
        }
    }

    /** The note with lines and partner, plus its {@code reversal} record once reversed. */
    private Map<String, Object> reversedView(String id) {
        Map<String, Object> out = loadForPost(id, org());
        Map<String, Object> r = reversals.find("debit_note", id);
        if (out != null && r != null) {
            out.put("reversal", r);
        }
        return out;
    }

    /** Latest 200 notes (by issue date) with lines and the partner name. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String direction, String status) {
        List<Object> params = new ArrayList<>(List.of(org()));
        String where = " \"organizationId\" = ? AND \"deletedAt\" IS NULL";
        if (direction != null && !direction.isEmpty()) {
            where += " AND direction = ?";
            params.add(direction);
        }
        if (status != null && !status.isEmpty()) {
            where += " AND status = ?";
            params.add(status);
        }
        List<Map<String, Object>> rows = SqlRows.list(DebitNote.class, jdbc.sql("SELECT * FROM \"DebitNote\" WHERE"
                + where + " ORDER BY \"issueDate\" DESC LIMIT 200").params(params));
        // Gap fix h03-F10: lines and partner names load once for the page (two queries per note before).
        Map<String, List<Map<String, Object>>> linesByNote = new java.util.HashMap<>();
        Map<String, String> partnerNames = new java.util.HashMap<>();
        if (!rows.isEmpty()) {
            String[] noteIds = rows.stream().map(r -> (String) r.get("id")).toArray(String[]::new);
            for (Map<String, Object> l : SqlRows.list(DebitNoteLine.class, jdbc.sql("SELECT * FROM \"DebitNoteLine\""
                    + " WHERE \"debitNoteId\" = ANY(?::text[]) AND \"organizationId\" = ? ORDER BY \"debitNoteId\","
                    + " \"lineNumber\", id").params(noteIds, org()))) {
                linesByNote.computeIfAbsent((String) l.get("debitNoteId"), k -> new ArrayList<>()).add(l);
            }
            String[] partnerIds = rows.stream().map(r -> (String) r.get("partnerId")).distinct().toArray(String[]::new);
            for (Map<String, Object> p : SqlRows.list(jdbc.sql("SELECT id, name FROM \"Partner\" WHERE id ="
                    + " ANY(?::text[]) AND \"organizationId\" = ?").params(partnerIds, org()))) {
                partnerNames.put((String) p.get("id"), (String) p.get("name"));
            }
        }
        for (Map<String, Object> r : rows) {
            r.put("lines", linesByNote.getOrDefault((String) r.get("id"), new ArrayList<>()));
            Object partnerId = r.get("partnerId");
            Map<String, Object> partner = null;
            if (partnerNames.containsKey(partnerId)) {
                partner = new java.util.LinkedHashMap<>();
                partner.put("name", partnerNames.get(partnerId));
            }
            r.put("partner", partner);
        }
        return rows;
    }

    /** Note with lines and partner; {@code null} when missing. */
    @Transactional(readOnly = true)
    public Map<String, Object> findOne(String id) {
        return loadForPost(id, org());
    }
}
