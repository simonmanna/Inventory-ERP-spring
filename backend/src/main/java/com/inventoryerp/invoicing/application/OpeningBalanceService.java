package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.OpeningMigrationService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.InvoiceService.InvoiceInput;
import com.inventoryerp.invoicing.application.VendorBillService.BillInput;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opening balances when migrating onto the ERP (ADR-S005), all-or-nothing in one transaction:
 * <ul>
 *   <li>GL lines (cash, bank, inventory, fixed assets, loans, equity...) post as one {@code GEN} entry with
 *       {@code sourceType = opening_balance}; any difference balances to the {@code retained_earnings} mapping
 *       (opening-balance equity). AR / AP control accounts are refused here.</li>
 *   <li>Each customer balance becomes a posted sales invoice, and each supplier balance a posted vendor bill, with
 *       one line on the equity account — real open items for aging, statements and payments.</li>
 * </ul>
 * This is the direct way, for a company without a cut-off date. Once a cut-off date is set (ADR-S108) old balances are
 * entered, approved and posted as opening balance entries, and {@link #post} is refused.
 */
@Service
public class OpeningBalanceService {

    /** GL line: exactly one of debit / credit positive. */
    public record AccountLine(String accountId, BigDecimal debit, BigDecimal credit, String description,
            String currencyCode, BigDecimal exchangeRate) {

        /** A functional-currency line. */
        public AccountLine(String accountId, BigDecimal debit, BigDecimal credit, String description) {
            this(accountId, debit, credit, description, null, null);
        }
    }

    /** Customer or supplier open balance. */
    public record PartnerLine(String partnerId, BigDecimal amount, String dueDate, String reference,
            String currencyCode, BigDecimal exchangeRate) {

        /** A functional-currency balance. */
        public PartnerLine(String partnerId, BigDecimal amount, String dueDate, String reference) {
            this(partnerId, amount, dueDate, reference, null, null);
        }
    }

    /** Whole request. */
    public record OpeningInput(String date, String reference, List<AccountLine> accounts,
            List<PartnerLine> customers, List<PartnerLine> suppliers) {}

    static final String SOURCE = OpeningDocument.SOURCE;

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final OpeningEntries openings;
    private final OpeningMigrationService migrations;
    private final AccountResolverService accounts;
    private final InvoiceService invoices;
    private final VendorBillService bills;
    private final InventoryValuationService valuation;
    private final CurrencyService currency;
    private final AuditService audit;

    public OpeningBalanceService(JdbcClient jdbc, PostingService posting, OpeningEntries openings,
            OpeningMigrationService migrations, AccountResolverService accounts, InvoiceService invoices,
            VendorBillService bills, InventoryValuationService valuation, CurrencyService currency,
            AuditService audit) {
        this.audit = audit;
        this.valuation = valuation;
        this.currency = currency;
        this.jdbc = jdbc;
        this.posting = posting;
        this.openings = openings;
        this.migrations = migrations;
        this.accounts = accounts;
        this.invoices = invoices;
        this.bills = bills;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * Opening entries and opening documents posted here so far, newest first. What was posted through an opening
     * balance entry is listed with it ({@link OpeningBalanceEntryService}).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> list() {
        List<Map<String, Object>> entries = SqlRows.list(jdbc.sql("SELECT e.id, e.\"entryNumber\", e.\"postingDate\","
                + " e.description, e.\"sourceId\" AS \"batchId\", e.status::text AS status, (SELECT sum(l.\"baseDebit\") FROM"
                + " \"JournalLine\" l WHERE l.\"journalEntryId\" = e.id) AS total FROM \"JournalEntry\" e WHERE"
                + " e.\"organizationId\" = ? AND e.\"sourceType\" = ? AND e.\"balanceDate\" IS NULL"
                + " ORDER BY e.\"createdAt\" DESC").params(org(), SOURCE));
        List<Map<String, Object>> documents = SqlRows.list(jdbc.sql("SELECT d.id, d.\"documentNumber\","
                + " d.\"documentType\"::text AS \"documentType\", d.\"partnerId\", p.name AS \"partnerName\", d.\"issueDate\","
                + " d.\"dueDate\", d.\"totalAmount\", d.\"amountResidual\", d.status::text AS status, d.\"sourceId\" AS"
                + " \"batchId\" FROM \"Document\" d JOIN \"Partner\" p ON p.id = d.\"partnerId\" WHERE d.\"organizationId\" = ?"
                + " AND d.\"sourceType\" = ? AND NOT EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" ol WHERE"
                + " ol.\"documentId\" = d.id) ORDER BY d.\"createdAt\" DESC").params(org(), SOURCE));
        return Obj.of("entries", entries, "documents", documents);
    }

    @Transactional
    public Map<String, Object> post(OpeningInput in) {
        migrations.refuseDirectPosting();
        Instant date;
        try {
            date = EntityPatch.toInstant(in.date());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("date must be a valid ISO 8601 date string");
        }
        List<AccountLine> glLines = in.accounts() == null ? List.of() : in.accounts();
        List<PartnerLine> customers = in.customers() == null ? List.of() : in.customers();
        List<PartnerLine> suppliers = in.suppliers() == null ? List.of() : in.suppliers();
        if (glLines.isEmpty() && customers.isEmpty() && suppliers.isEmpty()) {
            throw ApiException.badRequest("Provide at least one account, customer or supplier balance");
        }
        OpeningEntries.Target target = openings.target("GEN");
        String equity = target.equityAccountId();
        String batchId = UUID.randomUUID().toString();
        String label = "Opening balance" + (in.reference() == null || in.reference().isBlank() ? ""
                : " — " + in.reference().trim());

        Map<String, Object> entry = null;
        if (!glLines.isEmpty()) {
            Set<String> ids = new HashSet<>();
            glLines.forEach(l -> ids.add(l.accountId()));
            Map<String, AccountMeta> meta = accounts.meta(ids);
            // Owner decision D5: inventory value enters only through an approved opening count, so the stock
            // subledger and the GL inventory control account start equal.
            Set<String> inventory = new HashSet<>(valuation.inventoryAccountIds());
            List<Line> lines = new ArrayList<>();
            BigDecimal net = BigDecimal.ZERO;
            for (AccountLine l : glLines) {
                AccountMeta a = meta.get(l.accountId());
                if (a == null) {
                    throw ApiException.badRequest("Account " + l.accountId() + " not found");
                }
                if ("ar".equals(a.controlAccountType()) || "ap".equals(a.controlAccountType())) {
                    throw ApiException.badRequest("Account " + a.code() + " is a receivable / payable control account."
                            + " Enter customer and supplier balances in their own sections.");
                }
                if (inventory.contains(a.id())) {
                    throw ApiException.badRequest("Account " + a.code() + " holds inventory value. Enter opening stock"
                            + " with an approved opening count so the stock ledger and the GL agree.");
                }
                if (!a.allowManualPosting()) {
                    // tax and other control accounts are fed by their sub-ledger; a GL-only opening balance would never
                    // tie out (review 2026-11-15, G-9). Inventory accounts get the more specific message above.
                    throw ApiException.badRequest("Account " + a.code() + " does not allow manual posting ("
                            + (a.categoryName() == null ? "control account" : a.categoryName())
                            + "). Enter its opening balance through its own module.");
                }
                BigDecimal d = l.debit() == null ? BigDecimal.ZERO : l.debit();
                BigDecimal c = l.credit() == null ? BigDecimal.ZERO : l.credit();
                if (d.signum() < 0 || c.signum() < 0 || (d.signum() > 0) == (c.signum() > 0)) {
                    throw ApiException.badRequest("Each account line needs exactly one positive debit or credit"
                            + " (account " + a.code() + ")");
                }
                String desc = l.description() == null || l.description().isBlank() ? label : l.description();
                // FX-2 F: a foreign balance (e.g. a USD bank) is entered in its currency and valued at the opening
                // rate (stated, else the table on the opening date, context opening_balance); equity takes the value.
                String ccy = foreignCode(l.currencyCode());
                if (ccy != null) {
                    BigDecimal rate = currency.resolveStated(ccy, posting.baseCurrency(), l.exchangeRate(), date,
                            "opening_balance").rate();
                    BigDecimal fd = d.multiply(rate).setScale(6, java.math.RoundingMode.HALF_UP);
                    BigDecimal fc = c.multiply(rate).setScale(6, java.math.RoundingMode.HALF_UP);
                    lines.add((d.signum() > 0 ? Line.debit(a.id(), PostingService.plain(fd), desc)
                            : Line.credit(a.id(), PostingService.plain(fc), desc))
                            .inCurrency(ccy, PostingService.plain(d.signum() > 0 ? d : c)));
                    net = net.add(fd).subtract(fc);
                    continue;
                }
                lines.add(d.signum() > 0 ? Line.debit(a.id(), PostingService.plain(d), desc)
                        : Line.credit(a.id(), PostingService.plain(c), desc));
                net = net.add(d).subtract(c);
            }
            if (net.signum() > 0) {
                lines.add(Line.credit(equity, PostingService.plain(net), "Opening balance equity"));
            } else if (net.signum() < 0) {
                lines.add(Line.debit(equity, PostingService.plain(net.negate()), "Opening balance equity"));
            }
            entry = openings.post(target, PostingRequest.of(target.journalCode(), date, label, SOURCE, batchId,
                    "opening_balance:" + batchId, lines));
        }

        List<Map<String, Object>> invoiceOut = new ArrayList<>();
        for (PartnerLine c : customers) {
            assertPartner(c, "Customer");
            // FX-2 F: a foreign customer balance is an invoice in its currency at the opening rate
            String ccy = foreignCode(c.currencyCode());
            Map<String, Object> doc = invoices.create(new InvoiceInput(c.partnerId(), in.date(), c.dueDate(), null, null,
                    null, null, null, null, null, null, null, null, ccy, ccy == null ? null : c.exchangeRate(),
                    ref(c, label), label,
                    List.of(LineInput.of(null, equity, label, BigDecimal.ONE, c.amount(), BigDecimal.ZERO, null,
                            null))), new SourceRef.OpeningBalance(batchId));
            String id = (String) doc.get("id");
            tag(id, batchId);
            Map<String, Object> posted = invoices.post(id);
            invoiceOut.add(Obj.of("id", id, "documentNumber", posted.get("documentNumber"), "partnerId",
                    c.partnerId(), "amount", PostingService.plain(c.amount())));
        }
        List<Map<String, Object>> billOut = new ArrayList<>();
        for (PartnerLine s : suppliers) {
            assertPartner(s, "Supplier");
            String ccy = foreignCode(s.currencyCode());
            Map<String, Object> doc = bills.create(new BillInput(s.partnerId(), in.date(), s.dueDate(), ccy,
                    ref(s, label), label, null, List.of(), List.of(LineInput.of(null, equity, label, BigDecimal.ONE,
                            s.amount(), BigDecimal.ZERO, null, null))));
            String id = (String) doc.get("id");
            tag(id, batchId);
            if (ccy != null && s.exchangeRate() != null) {
                // a bill takes no stated rate on create; the opening rate is stated on the document before posting
                jdbc.sql("UPDATE \"Document\" SET \"exchangeRate\" = ? WHERE id = ? AND \"organizationId\" = ?")
                        .params(s.exchangeRate(), id, org()).update();
            }
            Map<String, Object> posted = bills.post(id, false, false);
            billOut.add(Obj.of("id", id, "documentNumber", posted.get("documentNumber"), "partnerId", s.partnerId(),
                    "amount", PostingService.plain(s.amount())));
        }
        return Obj.of("batchId", batchId, "date", in.date(), "equityAccountId", equity,
                "journalEntry", entry == null ? null : Obj.of("id", entry.get("id"), "entryNumber",
                        entry.get("entryNumber")),
                "invoices", invoiceOut, "bills", billOut);
    }

    /**
     * Reverses a whole opening-balance batch (finance readiness audit B2), all or nothing: each customer invoice is
     * cancelled and each supplier bill voided through its own workflow (approval gate, separation of duties, refused
     * while anything is settled against it), then the batch's GL entry is reversed by the posting engine, on
     * {@code date} when given, else on the original date (refused when that period is closed or the books are locked).
     * Documents already cancelled one by one are skipped; a batch with nothing left to reverse is refused.
     */
    @Transactional
    public Map<String, Object> reverse(String batchId, String reasonIn, String dateIn) {
        String reason = reasonIn == null ? "" : reasonIn.trim();
        if (reason.isEmpty()) {
            throw ApiException.badRequest("A reason is required to reverse an opening-balance batch");
        }
        Instant date = null;
        if (dateIn != null && !dateIn.isBlank()) {
            try {
                date = EntityPatch.toInstant(dateIn);
            } catch (RuntimeException e) {
                throw ApiException.badRequest("date must be a valid ISO 8601 date string");
            }
        }
        String org = org();
        jdbc.sql("SELECT b.number FROM \"OpeningBalanceBatch\" b WHERE b.\"organizationId\" = :org AND (b.id = :id OR"
                        + " EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" l WHERE l.\"batchId\" = b.id AND l.id = :id))")
                .param("org", org).param("id", batchId).query(String.class).optional().ifPresent(number -> {
                    // ADR-S108: it has lines, permissions and an approval of its own. The journal of an account
                    // names its line, not the entry.
                    throw ApiException.conflict("Opening balance " + number + " is reversed in its own entry");
                });
        // row locks: a second reversal of the same batch waits here, then finds nothing left to reverse
        List<Map<String, Object>> entries = SqlRows.list(jdbc.sql("SELECT id, \"entryNumber\", status::text AS status"
                + " FROM \"JournalEntry\" WHERE \"organizationId\" = ? AND \"sourceType\" = ? AND \"sourceId\" = ?"
                + " ORDER BY \"createdAt\", id FOR UPDATE").params(org, SOURCE, batchId));
        List<Map<String, Object>> docs = SqlRows.list(jdbc.sql("SELECT id, \"documentNumber\", \"documentType\"::text"
                + " AS \"documentType\", status::text AS status FROM \"Document\" WHERE \"organizationId\" = ? AND"
                + " \"sourceType\" = ? AND \"sourceId\" = ? ORDER BY \"createdAt\", id FOR UPDATE")
                .params(org, SOURCE, batchId));
        if (entries.isEmpty() && docs.isEmpty()) {
            throw ApiException.notFound("Opening-balance batch not found");
        }
        List<Map<String, Object>> openEntries = entries.stream().filter(e -> "posted".equals(e.get("status"))).toList();
        List<Map<String, Object>> openDocs = docs.stream().filter(d -> !"cancelled".equals(d.get("status"))).toList();
        if (openEntries.isEmpty() && openDocs.isEmpty()) {
            throw ApiException.badRequest("Opening-balance batch " + batchId + " is already reversed");
        }
        List<Map<String, Object>> cancelled = new ArrayList<>();
        for (Map<String, Object> d : openDocs) {
            String id = (String) d.get("id");
            String type = (String) d.get("documentType");
            if ("sales_invoice".equals(type)) {
                invoices.cancel(id, reason);
            } else if ("vendor_bill".equals(type)) {
                bills.cancel(id, reason);
            } else {
                throw ApiException.badRequest("Opening-balance document " + d.get("documentNumber") + " is a " + type
                        + " and cannot be reversed with its batch");
            }
            cancelled.add(Obj.of("id", id, "documentNumber", d.get("documentNumber"), "documentType", type));
        }
        List<Map<String, Object>> reversed = new ArrayList<>();
        for (Map<String, Object> e : openEntries) {
            Map<String, Object> r = posting.reverse((String) e.get("id"), date, "Reversal of opening balance — " + reason);
            reversed.add(Obj.of("id", e.get("id"), "entryNumber", e.get("entryNumber"), "reversalId", r.get("id"),
                    "reversalNumber", r.get("entryNumber")));
        }
        Map<String, Object> out = Obj.of("batchId", batchId, "reason", reason, "reversedEntries", reversed,
                "cancelledDocuments", cancelled);
        audit.recordInTx(AuditInput.of("OpeningBalanceBatch", batchId, "cancel", null, out));
        return out;
    }

    private void assertPartner(PartnerLine l, String kind) {
        if (l.partnerId() == null) {
            throw ApiException.badRequest(kind + " balance needs a partnerId");
        }
        if (l.amount() == null || l.amount().signum() <= 0) {
            throw ApiException.badRequest(kind + " opening balance must be greater than 0");
        }
        long n = jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ? AND \"deletedAt\""
                + " IS NULL").params(l.partnerId(), org()).query(Long.class).single();
        if (n == 0) {
            throw ApiException.badRequest(kind + " " + l.partnerId() + " not found");
        }
    }

    /** The upper-cased currency code when it is not the functional currency, else {@code null}. */
    private String foreignCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String c = code.trim().toUpperCase();
        return c.equals(posting.baseCurrency()) ? null : c;
    }

    private static String ref(PartnerLine l, String label) {
        return l.reference() == null || l.reference().isBlank() ? label : l.reference().trim();
    }

    private void tag(String documentId, String batchId) {
        jdbc.sql("UPDATE \"Document\" SET \"sourceType\" = ?, \"sourceId\" = ? WHERE id = ? AND \"organizationId\" = ?")
                .params(SOURCE, batchId, documentId, org()).update();
    }
}
