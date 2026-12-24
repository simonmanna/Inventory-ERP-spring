package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.AccountResolverService.AccountMeta;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.DocumentReversalService;
import com.inventoryerp.accounting.application.FiscalPeriodControl;
import com.inventoryerp.accounting.application.FxRateOverride;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.OpeningMigration;
import com.inventoryerp.accounting.application.OpeningMigrationSwitches;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.core.application.BranchScopeService;
import com.inventoryerp.core.application.BranchScopeService.DataScope;
import com.inventoryerp.invoicing.application.CustomerDepositService.OldAdvance;
import com.inventoryerp.invoicing.application.OpeningBalanceChecks.Checked;
import com.inventoryerp.invoicing.application.OpeningBalanceChecks.Finding;
import com.inventoryerp.invoicing.application.OpeningBalanceChecks.NewPartner;
import com.inventoryerp.invoicing.application.OpeningBalanceChecks.Result;
import com.inventoryerp.invoicing.application.OpeningInvoiceService.OldBalance;
import com.inventoryerp.kernel.approvals.ApprovalHubService;
import com.inventoryerp.kernel.approvals.ApprovalsService;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-S108: old balances of customers, suppliers and accounts, entered, approved and posted as opening balance entries
 * ({@code OB-2026-00007}).
 *
 * <pre>
 * enter ──► waiting for approval ──► posted ──► reversed (the entry, or line by line)
 *                │      ▲
 *                ▼      │ correct
 *             returned ─┘         waiting or returned ──► cancelled
 * </pre>
 *
 * <ul>
 * <li>Nothing reaches the ledger before the approval. The approval posts the whole entry or nothing, in one
 * transaction: each old invoice and bill becomes an open item ({@link OpeningInvoiceService},
 * {@link OpeningBillService}), each advance of a customer a deposit ({@link CustomerDepositService#openFromOldBooks}),
 * each advance to a supplier an open payment ({@link OpeningSupplierAdvanceService}). Money in the bank, cash, taxes
 * and all other accounts are a journal entry and nothing else.
 * <li>One person may enter and approve, unless the company switched the two-person rule on
 * ({@link SegregationOfDutiesService#OPENING_BALANCE}) or set up an approval workflow for {@value #APPROVAL}.
 * <li>A posted line is never edited. It is reversed with a reason, which gives its old number free, and entered again.
 * </ul>
 *
 * <p>Order of the locks: the entry, then the migration and the company's lock dates, then the documents.
 */
@Service
public class OpeningBalanceEntryService {

    /** Most lines one entry takes; it is posted in one transaction. */
    public static final int MAX_LINES = 100;

    /** Entity type of its approval requests, and key of its two-person pair. */
    static final String APPROVAL = "opening_balance";

    private static final String AUDIT = "OpeningBalanceBatch";

    private static final String WAITING = "waiting_approval";
    private static final String RETURNED = "returned";
    private static final String POSTED = "posted";

    /** Where the VAT of an advance stands; the evidence only when it was {@code declared} already. */
    public record VatInput(String status, String taxId, BigDecimal amount, String invoiceNumber, String month) {}

    /**
     * One old balance.
     *
     * @param area {@code customer_debt}, {@code customer_advance}, {@code supplier_debt} or {@code supplier_advance},
     *     which name a {@code partnerId}; {@code bank}, {@code cash}, {@code tax} or {@code account}, which name an
     *     {@code accountId} and its {@code side}
     * @param side {@code debit}: the company has it or is owed it; {@code credit}: the company owes it
     * @param reference the number of the old invoice or bill; without one the line is an old total
     * @param addToExisting it comes on top of an old balance the customer, supplier or account has already
     */
    public record LineInput(String area, String partnerId, String accountId, String side, BigDecimal amount,
            String currencyCode, BigDecimal exchangeRate, String reference, String oldDate, String dueDate,
            String description, boolean addToExisting, VatInput vat) {}

    /** What is entered. */
    public record EntryInput(String reference, String notes, List<LineInput> lines) {}

    /**
     * The customer or supplier on the form, before it is saved.
     *
     * @param receivableAccountId the receivable account chosen for them, or null
     * @param payableAccountId the payable account chosen for them, or null
     */
    public record NewPartnerInput(String name, String receivableAccountId, String payableAccountId) {}

    private final JdbcClient jdbc;
    private final OpeningEntries openings;
    private final OpeningMigrationSwitches switches;
    private final OpeningBalanceChecks checks;
    private final OpeningAccounts openAccounts;
    private final OpeningInvoiceService invoices;
    private final CustomerDepositService deposits;
    private final OpeningBillService bills;
    private final OpeningSupplierAdvanceService advances;
    private final PostingService posting;
    private final FiscalPeriodControl periods;
    private final AccountResolverService accounts;
    private final DocumentReversalService reversals;
    private final ApprovalsService approvals;
    private final ApprovalHubService approvalHub;
    private final SegregationOfDutiesService sod;
    private final BranchScopeService scopes;
    private final SequenceService sequence;
    private final AuditService audit;
    private final EventBus events;

    public OpeningBalanceEntryService(JdbcClient jdbc, OpeningEntries openings, OpeningMigrationSwitches switches,
            OpeningBalanceChecks checks, OpeningAccounts openAccounts, OpeningInvoiceService invoices,
            CustomerDepositService deposits,
            OpeningBillService bills, OpeningSupplierAdvanceService advances, PostingService posting,
            FiscalPeriodControl periods, AccountResolverService accounts, DocumentReversalService reversals,
            ApprovalsService approvals, ApprovalHubService approvalHub, SegregationOfDutiesService sod,
            BranchScopeService scopes, SequenceService sequence, AuditService audit, EventBus events) {
        this.jdbc = jdbc;
        this.openings = openings;
        this.switches = switches;
        this.checks = checks;
        this.openAccounts = openAccounts;
        this.invoices = invoices;
        this.deposits = deposits;
        this.bills = bills;
        this.advances = advances;
        this.posting = posting;
        this.periods = periods;
        this.accounts = accounts;
        this.reversals = reversals;
        this.approvals = approvals;
        this.approvalHub = approvalHub;
        this.sod = sod;
        this.scopes = scopes;
        this.sequence = sequence;
        this.audit = audit;
        this.events = events;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ------------------------------------------------------------------ preview

    /**
     * What these lines would post, with everything that is wrong or worth a second look. Writes nothing.
     *
     * @param entryId the entry that is being corrected, or null: its own lines are no duplicates
     * @param partner the customer or supplier on the form who is not saved yet, or null: lines without one are theirs
     */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(EntryInput in, String entryId, NewPartnerInput partner) {
        switches.requireMigration();
        assertMayEnter(in);
        OpeningMigration m = openMigration();
        NewPartner fresh = partner == null ? null : new NewPartner(partner.name(), partner.receivableAccountId(),
                partner.payableAccountId());
        Result[] r = new Result[1];
        // An override of the rate rule is recorded when it is used, not when it is only looked at.
        FxRateOverride.with(null, () -> r[0] = checks.check(in.lines(), m, entryId, false, fresh));
        ZoneId zone = AccountingDay.zone(jdbc);
        Instant balanceDate = m.balanceDate(zone);
        boolean reached = !balanceDate.isAfter(Instant.now());
        Instant at = reached ? posting.openDateOrToday(balanceDate, r[0].lines().stream().map(Checked::account)
                .filter(Objects::nonNull).map(AccountMeta::id).toList()) : balanceDate;
        return Obj.of("valid", r[0].problems().isEmpty(), "problems", findings(r[0].problems()), "warnings",
                findings(r[0].warnings()), "cutOffDate", m.cutOffDate().toString(), "balanceDate", balanceDate,
                "canPostNow", reached && periods.isOpen(at), "postingDate", AccountingDay.of(at, zone).toString(),
                "currencyCode", posting.baseCurrency(), "totals", totals(r[0].lines()), "lines",
                r[0].lines().stream().map(this::previewed).toList(), "journal",
                r[0].problems().isEmpty() ? journal(r[0].lines(), m) : List.of());
    }

    private Map<String, Object> previewed(Checked l) {
        Map<String, Object> out = Obj.of("line", l.number(), "area", l.area().value(), "partnerId",
                NewPartner.ID.equals(l.partnerId()) ? null : l.partnerId(), "partnerName",
                l.area().ofAccount() ? null : l.holder(), "reference", l.reference(), "amount", l.amount(),
                "currencyCode", l.currency() == null ? posting.baseCurrency() : l.currency(), "exchangeRate", l.rate(),
                "baseAmount", l.base());
        if (l.account() != null) {
            out.putAll(Obj.of("accountId", l.account().id(), "accountCode", l.account().code(), "accountName",
                    l.account().name(), "side", l.side()));
        }
        return out;
    }

    /**
     * The journal of the entry in the company's currency, one row per account and side: what the company has and is
     * owed, then what it owes, each against Opening Balance Equity.
     */
    private List<Map<String, Object>> journal(List<Checked> lines, OpeningMigration m) {
        Map<String, BigDecimal> have = new LinkedHashMap<>();
        Map<String, BigDecimal> owe = new LinkedHashMap<>();
        lines.forEach(l -> (l.debit() ? have : owe).merge(l.postsTo(), l.base(), BigDecimal::add));
        List<Map<String, Object>> out = new ArrayList<>();
        have.forEach((account, amount) -> out.add(row(accounts.metaById(account), amount, null)));
        AccountMeta equity = accounts.metaById(m.equityAccountId());
        if (!have.isEmpty()) {
            out.add(row(equity, null, sum(have)));
        }
        if (!owe.isEmpty()) {
            out.add(row(equity, sum(owe), null));
            // The account of customer advances is created when the first one is posted, not by looking at one.
            owe.forEach((account, amount) -> out.add(account == null ? Obj.of("accountId", null, "code", "2350",
                    "name", "Customer Deposits", "debit", null, "credit", amount) : row(accounts.metaById(account),
                            null, amount)));
        }
        return out;
    }

    private static BigDecimal sum(Map<String, BigDecimal> amounts) {
        return amounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static Map<String, Object> row(AccountMeta a, BigDecimal debit, BigDecimal credit) {
        return Obj.of("accountId", a.id(), "code", a.code(), "name", a.name(), "debit", debit, "credit", credit);
    }

    /**
     * What the lines are worth in the company's currency: by customers and suppliers, and all that the company has or
     * is owed ({@code assets}) next to all that it owes ({@code liabilities}). As {@link #TOTALS} for saved lines.
     */
    private static Map<String, Object> totals(List<Checked> lines) {
        return Obj.of("customerDebt", total(lines, l -> l.area() == OpeningArea.CUSTOMER_DEBT), "customerAdvance",
                total(lines, l -> l.area() == OpeningArea.CUSTOMER_ADVANCE), "supplierDebt", total(lines, l -> l.area()
                        == OpeningArea.SUPPLIER_DEBT), "supplierAdvance", total(lines, l -> l.area()
                                == OpeningArea.SUPPLIER_ADVANCE), "assets", total(lines, Checked::debit), "liabilities",
                total(lines, l -> !l.debit()));
    }

    private static BigDecimal total(List<Checked> lines, Predicate<Checked> which) {
        return lines.stream().filter(which).map(Checked::base).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static List<Map<String, Object>> findings(List<Finding> in) {
        return in.stream().map(f -> Obj.of("line", f.line(), "field", f.field(), "message", f.message())).toList();
    }

    // ------------------------------------------------------------------ enter, correct

    /** Save an entry; it waits for approval and posts nothing yet. */
    @Transactional
    public Map<String, Object> create(EntryInput in) {
        switches.requireMigration();
        assertMayEnter(in);
        OpeningMigration m = openMigration();
        List<Checked> lines = checked(in, m, null);
        String id = UUID.randomUUID().toString();
        int year = m.cutOffDate().getYear();
        String number = sequence.next("opening_balance:" + year, "OB-" + year + "-", 5);
        String branch = scopes.documentBranch(null);
        String me = TenantContext.userId();
        jdbc.sql("INSERT INTO \"OpeningBalanceBatch\" (id, \"organizationId\", \"migrationId\", round, number,"
                        + " \"cutOffDate\", \"branchId\", reference, notes, \"makerIds\", \"createdById\") VALUES (?,"
                        + " ?, ?, ?, ?, ?, ?, ?, ?, ?::text[], ?)")
                .params(id, org(), m.id(), m.round(), number, m.cutOffDate(), branch, trim(in.reference()),
                        trim(in.notes()), me == null ? new String[0] : new String[] {me}, me).update();
        insertLines(id, lines);
        askApproval(id);
        audit.recordInTx(AuditInput.of(AUDIT, id, "create", null, content(number, in, lines)));
        return detail(id);
    }

    /**
     * Replace the content of an entry that is not posted yet. Whoever corrects it becomes one of its makers, and
     * anything that was approved about it before no longer counts.
     */
    @Transactional
    public Map<String, Object> correct(String id, int version, EntryInput in) {
        switches.requireMigration();
        assertMayEnter(in);
        Map<String, Object> b = lock(id);
        assertStatus(b, "corrected", WAITING, RETURNED);
        assertVersion(b, version);
        OpeningMigration m = openMigration();
        List<Checked> lines = checked(in, m, id);
        dropRequest(b, "Opening balance " + b.get("number") + " was corrected");
        Map<String, Object> before = Obj.of("version", version, "totals", storedTotals(id));
        jdbc.sql("DELETE FROM \"OpeningBalanceLine\" WHERE \"batchId\" = ? AND \"organizationId\" = ?").params(id,
                org()).update();
        Set<String> makers = new LinkedHashSet<>(makers(b));
        if (TenantContext.userId() != null) {
            makers.add(TenantContext.userId());
        }
        jdbc.sql("UPDATE \"OpeningBalanceBatch\" SET status = ?, version = version + 1, round = ?, \"cutOffDate\" = ?,"
                        + " reference = ?, notes = ?, \"makerIds\" = ?::text[], \"approvalRequestId\" = NULL,"
                        + " \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                .params(WAITING, m.round(), m.cutOffDate(), trim(in.reference()), trim(in.notes()),
                        makers.toArray(String[]::new), id, org()).update();
        insertLines(id, lines);
        askApproval(id);
        audit.recordInTx(AuditInput.of(AUDIT, id, "update", before, content((String) b.get("number"), in, lines)));
        return detail(id);
    }

    private static void assertMayEnter(EntryInput in) {
        if (in.lines() != null) {
            in.lines().stream().map(l -> OpeningArea.of(l.area())).filter(a -> !a.openTo(TenantContext.permissions()))
                    .findFirst().ifPresent(a -> {
                        throw ApiException.forbidden("You cannot enter " + a.refusal());
                    });
        }
    }

    /** The lines as they are saved, or a refusal that names what is wrong with them. */
    private List<Checked> checked(EntryInput in, OpeningMigration m, String ownId) {
        if (in.lines() == null || in.lines().isEmpty()) {
            throw ApiException.badRequest("Enter at least one old balance");
        }
        if (in.lines().size() > MAX_LINES) {
            throw ApiException.badRequest("An entry takes at most " + MAX_LINES + " lines");
        }
        Result r = checks.check(in.lines(), m, ownId, false);
        refuse(r);
        return r.lines();
    }

    private static void refuse(Result r) {
        if (r.problems().isEmpty()) {
            return;
        }
        Finding first = r.problems().getFirst();
        int more = r.problems().size() - 1;
        throw new ApiException(HttpStatus.BAD_REQUEST, (r.lines().size() == 1 ? "" : "Line " + first.line() + ": ")
                + first.message() + (more == 0 ? "" : " (and " + more + " more to correct)"), Map.of("problems",
                        findings(r.problems())));
    }

    private void insertLines(String batchId, List<Checked> lines) {
        // In the order of their keys: two people who enter the same invoices at the same time wait for each other.
        List<Checked> ordered = lines.stream().sorted(Comparator.comparing(Checked::duplicateKey,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(Checked::number)).toList();
        String base = posting.baseCurrency();
        for (Checked l : ordered) {
            VatInput v = l.vat();
            try {
                jdbc.sql("INSERT INTO \"OpeningBalanceLine\" (id, \"organizationId\", \"batchId\", \"lineNumber\","
                                + " area, \"partnerId\", \"accountId\", side, amount, \"currencyCode\","
                                + " \"exchangeRate\", \"baseAmount\", reference,"
                                + " \"oldDate\", \"dueDate\", description, \"vatStatus\", \"vatTaxId\", \"vatAmount\","
                                + " \"vatInvoiceNumber\", \"vatMonth\", \"addToExisting\", \"duplicateKey\") VALUES (?,"
                                + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                        .params(UUID.randomUUID().toString(), org(), batchId, l.number(), l.area().value(),
                                l.partnerId(), l.account() == null ? null : l.account().id(), l.side(), l.amount(),
                                l.currency() == null ? base : l.currency(), l.rate(), l.base(),
                                l.reference(), l.oldDate(), l.dueDate(), l.description(), v == null ? null : v.status(),
                                v == null ? null : v.taxId(), v == null ? null : v.amount(),
                                v == null ? null : v.invoiceNumber(), v == null ? null : v.month(), l.addToExisting(),
                                l.duplicateKey()).update();
            } catch (DuplicateKeyException e) {
                // Someone else entered it between the check and here.
                throw ApiException.conflict((l.reference() == null ? "An old balance" : "The old number "
                        + l.reference()) + " of " + l.holder() + " was entered by someone else at the same moment."
                        + " Look at the entries before you save this one again.");
            }
        }
    }

    // ------------------------------------------------------------------ approve, return, cancel

    /**
     * Approve and post an entry.
     *
     * @param version the version the approver has read; a later correction has to be read first
     * @return the entry; still waiting when its approval workflow asks another person too
     */
    @Transactional
    public Map<String, Object> approve(String id, int version, String comment) {
        switches.requireMigration();
        Map<String, Object> b = lock(id);
        assertStatus(b, "approved", WAITING);
        assertVersion(b, version);
        Ready ready = ready(b);
        if (cleared(b, comment)) {
            post(b, ready);
        }
        return detail(id);
    }

    /** An entry that can be posted now: where its other side goes, and the one posting time of all its lines. */
    private record Ready(OpeningEntries.Target target, Instant at) {}

    /**
     * Whether a waiting entry could be posted now: the cut-off date is still the one it was entered for and is reached,
     * nothing ordinary lies before it, that day or today is open, and the lines still pass every check. From here on
     * nobody can change that date.
     */
    private Ready ready(Map<String, Object> b) {
        OpeningMigration m = openMigration();
        if (!m.cutOffDate().equals(b.get("cutOffDate")) || m.round() != ((Number) b.get("round")).intValue()) {
            throw ApiException.conflict("The cut-off date changed after " + b.get("number") + " was saved. Check it and"
                    + " save it again.");
        }
        String id = (String) b.get("id");
        List<LineInput> lines = storedLines(id).stream().map(OpeningBalanceEntryService::input).toList();
        List<String> named = lines.stream().map(LineInput::accountId).filter(Objects::nonNull).toList();
        openAccounts.assertNoOpenShift(named);
        openings.reserve(m);
        OpeningEntries.Target target = openings.target("GEN");
        refuse(checks.check(lines, m, id, true));
        // The balance date, or now when that day is closed: for everybody, or for one of these accounts by a VAT
        // settlement or a bank reconciliation. To the millisecond the tables keep, or an invoice (cut off) and an
        // advance (rounded) would end up a millisecond apart.
        Instant at = posting.openDateOrToday(m.balanceDate(AccountingDay.zone(jdbc)), named).truncatedTo(
                ChronoUnit.MILLIS);
        periods.assertOpen(at);
        return new Ready(target, at);
    }

    /**
     * Whether the entry may be posted now. With an approval request the workflow decides, and this approval is the
     * user's decision in it; without one the two-person rule does.
     */
    private boolean cleared(Map<String, Object> b, String comment) {
        String id = (String) b.get("id");
        String number = (String) b.get("number");
        String request = (String) b.get("approvalRequestId");
        if (request == null) {
            if (approvals.wouldRequireApproval(APPROVAL, snapshot(b))) {
                throw ApiException.conflict("An approval workflow for opening balances was set up after " + number
                        + " was saved. Save it again, so that it goes to the people who approve it.");
            }
            sod.assertSeparated(APPROVAL, AUDIT, id, makers(b));
            return true;
        }
        String status = requestStatus(request);
        if ("pending".equals(status)) {
            approvals.decideWithin(request, "approved", comment);
            status = requestStatus(request);
        }
        if ("pending".equals(status)) {
            return false;
        }
        if (!"approved".equals(status)) {
            throw ApiException.conflict("The approval of " + number + " was refused or withdrawn. Correct the entry, so"
                    + " that it is asked for again.");
        }
        approvals.consumeApproval(request, APPROVAL + ":" + number);
        return true;
    }

    private String requestStatus(String request) {
        return jdbc.sql("SELECT status::text FROM \"ApprovalRequest\" WHERE id = ? AND \"organizationId\" = ?")
                .params(request, org()).query(String.class).optional().orElse(null);
    }

    /** Post every line of an approved entry, or nothing. */
    private void post(Map<String, Object> b, Ready ready) {
        String id = (String) b.get("id");
        String number = (String) b.get("number");
        OpeningEntries.Target target = ready.target();
        Instant at = ready.at();
        openings.prepare(target.migration());
        String base = posting.baseCurrency();
        for (Map<String, Object> l : storedLines(id)) {
            OpeningArea area = OpeningArea.of((String) l.get("area"));
            String cur = base.equals(l.get("currencyCode")) ? null : (String) l.get("currencyCode");
            OldBalance old = new OldBalance(id, number + "-" + l.get("lineNumber"), (String) l.get("partnerId"),
                    SqlRows.dec(l, "amount"), cur, SqlRows.dec(l, "exchangeRate"), at, (LocalDate) l.get("dueDate"),
                    (String) l.get("reference"), (String) l.get("description"), (String) b.get("branchId"));
            Map<String, Object> posted = switch (area) {
                case CUSTOMER_DEBT -> invoices.post(old);
                case CUSTOMER_ADVANCE -> deposits.openFromOldBooks(new OldAdvance(target, old.number(),
                        old.partnerId(), old.amount().subtract(l.get("vatAmount") == null ? BigDecimal.ZERO
                                : SqlRows.dec(l, "vatAmount")), old.currencyCode(), old.exchangeRate(), at,
                        old.reference(), old.notes(), old.branchId()));
                case SUPPLIER_DEBT -> bills.post(old);
                case SUPPLIER_ADVANCE -> advances.post(target, old);
                case BANK, CASH, TAX, ACCOUNT -> Obj.of("journalEntryId", postAccount(target, l, old));
            };
            jdbc.sql("UPDATE \"OpeningBalanceLine\" SET status = 'posted', \"documentId\" = ?, \"depositId\" = ?,"
                            + " \"paymentId\" = ?, \"journalEntryId\" = ?, \"updatedAt\" = now()"
                            + " WHERE id = ? AND \"organizationId\" = ?")
                    .params(area.isDebt() ? posted.get("id") : null, area == OpeningArea.CUSTOMER_ADVANCE
                            ? posted.get("id") : null, area == OpeningArea.SUPPLIER_ADVANCE ? posted.get("id") : null,
                            posted.get("journalEntryId"), l.get("id"), org()).update();
        }
        jdbc.sql("UPDATE \"OpeningBalanceBatch\" SET status = 'posted', \"approvedById\" = ?, \"approvedAt\" = now(),"
                + " \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?").params(TenantContext.userId(), id,
                org()).update();
        audit.recordInTx(AuditInput.of(AUDIT, id, "approve", Obj.of("status", WAITING), Obj.of("status", POSTED,
                "version", b.get("version"), "postingDate", at.toString(), "totals", storedTotals(id))));
        events.publishFact(DomainEvents.OPENING_BALANCE_POSTED, Obj.of("organizationId", org(), "entryId", id, "number",
                number));
    }

    /**
     * The old balance of an account against Opening Balance Equity; returns the journal entry's id. The journal is all
     * there is of it: no register keeps such an account ({@link OpeningAccounts}).
     */
    private String postAccount(OpeningEntries.Target target, Map<String, Object> l, OldBalance old) {
        String id = (String) l.get("id");
        String text = OpeningInvoiceService.text(old.number(), old.reference());
        String worth = JsNumbers.dec(SqlRows.dec(l, "baseAmount"));
        boolean debit = OpeningArea.DEBIT.equals(l.get("side"));
        Line account = debit ? Line.debit((String) l.get("accountId"), worth, text)
                : Line.credit((String) l.get("accountId"), worth, text);
        Line equity = debit ? Line.credit(target.equityAccountId(), worth, text)
                : Line.debit(target.equityAccountId(), worth, text);
        if (old.currencyCode() != null) {
            account = account.inCurrency(old.currencyCode(), JsNumbers.dec(old.amount()));
            equity = equity.inCurrency(old.currencyCode(), JsNumbers.dec(old.amount()));
        }
        return (String) openings.post(target, PostingRequest.of(target.journalCode(), old.at(), text,
                OpeningBalanceService.SOURCE, id, OpeningBalanceService.SOURCE + ":" + id, List.of(account, equity)))
                .get("id");
    }

    /** Send an entry back to whoever entered it, with a reason; it is corrected or cancelled there. */
    @Transactional
    public Map<String, Object> sendBack(String id, String reasonIn) {
        String reason = reversals.requireReason(reasonIn, "return an opening balance");
        Map<String, Object> b = lock(id);
        assertStatus(b, "returned", WAITING);
        String request = (String) b.get("approvalRequestId");
        if (request != null && "pending".equals(requestStatus(request))) {
            approvals.decideWithin(request, "rejected", reason);
        } else {
            dropRequest(b, reason);
        }
        returned(b, reason);
        return detail(id);
    }

    private void returned(Map<String, Object> b, String reason) {
        jdbc.sql("UPDATE \"OpeningBalanceBatch\" SET status = 'returned', \"returnedById\" = ?, \"returnedAt\" = now(),"
                + " \"returnReason\" = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                .params(TenantContext.userId(), reason, b.get("id"), org()).update();
        audit.recordInTx(AuditInput.of(AUDIT, (String) b.get("id"), "reject", Obj.of("status", b.get("status")), Obj.of(
                "status", RETURNED, "reason", reason)));
    }

    /** Drop an entry that was not posted; its old numbers can be entered again. */
    @Transactional
    public Map<String, Object> cancel(String id, String reasonIn) {
        String reason = reversals.requireReason(reasonIn, "cancel an opening balance");
        Map<String, Object> b = lock(id);
        assertStatus(b, "cancelled", WAITING, RETURNED);
        dropRequest(b, "Opening balance " + b.get("number") + " was cancelled");
        jdbc.sql("UPDATE \"OpeningBalanceLine\" SET status = 'cancelled', \"updatedAt\" = now() WHERE \"batchId\" = ?"
                + " AND \"organizationId\" = ?").params(id, org()).update();
        jdbc.sql("UPDATE \"OpeningBalanceBatch\" SET status = 'cancelled', \"cancelledById\" = ?, \"cancelledAt\" ="
                + " now(), \"cancelReason\" = ?, \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                .params(TenantContext.userId(), reason, id, org()).update();
        audit.recordInTx(AuditInput.of(AUDIT, id, "cancel", Obj.of("status", b.get("status")), Obj.of("status",
                "cancelled", "reason", reason)));
        return detail(id);
    }

    /** Who took the last decision about an approval request, and what they said. */
    record Decision(String userId, String comment) {}

    Decision lastDecision(String requestId) {
        return jdbc.sql("SELECT \"approverId\", comment FROM \"ApprovalDecision\" WHERE \"requestId\" = ? AND"
                        + " \"organizationId\" = ? ORDER BY \"decidedAt\" DESC, id LIMIT 1").params(requestId, org())
                .query((rs, n) -> new Decision(rs.getString(1), rs.getString(2))).optional().orElse(null);
    }

    /**
     * Someone decided about an entry in the approvals inbox; called as that person. Approved: it is posted. Refused: it
     * goes back with the reason. What was decided is read from the request, because the event of a decision also
     * arrives when that decision was rolled back. A repeat, or a decision about a version that was corrected since,
     * changes nothing.
     */
    @Transactional
    void onDecision(String id, String requestId, String comment) {
        Map<String, Object> b = row(id, true);
        if (b == null || !WAITING.equals(b.get("status")) || !requestId.equals(b.get("approvalRequestId"))) {
            return;
        }
        String status = requestStatus(requestId);
        if ("rejected".equals(status)) {
            returned(b, comment == null || comment.isBlank() ? "Refused in the approvals inbox" : comment.trim());
        } else if ("approved".equals(status)) {
            switches.requireMigration();
            Ready ready = ready(b);
            if (cleared(b, null)) {
                post(b, ready);
            }
        }
    }

    // ------------------------------------------------------------------ reverse

    /**
     * Reverse a posted entry, or some of its lines, with a reason. The ledger keeps both entries; the old numbers can
     * be entered again. Refused when something is settled against a line: a payment, a credit or debit note, a used
     * advance.
     *
     * @param lineIds null or empty = every line that still stands
     */
    @Transactional
    public Map<String, Object> reverse(String id, List<String> lineIds, String reasonIn) {
        String reason = reversals.requireReason(reasonIn, "reverse an opening balance");
        Map<String, Object> seen = find(id);
        assertReversible(seen);
        requireReversalApproval(seen, lineIds);
        Map<String, Object> b = lock(id);
        assertReversible(b);
        List<String> people = people(b);
        reversals.assertSeparated(AUDIT, id, people);
        List<Map<String, Object>> lines = standing(id, lineIds);
        openAccounts.assertNoOpenShift(lines.stream().map(l -> (String) l.get("accountId")).filter(Objects::nonNull)
                .toList());
        if (lines.stream().anyMatch(l -> area(l).ofAccount())) {
            // such a line is nothing but its journal entry
            sod.assertSeparated(SegregationOfDutiesService.JOURNAL_REVERSAL, AUDIT, id, people);
        }
        for (Map<String, Object> l : lines) {
            switch (area(l)) {
                case CUSTOMER_DEBT -> invoices.cancel((String) l.get("documentId"), reason);
                case CUSTOMER_ADVANCE -> deposits.reverseFromOldBooks((String) l.get("depositId"), reason);
                case SUPPLIER_DEBT -> bills.cancel((String) l.get("documentId"), reason);
                case SUPPLIER_ADVANCE -> advances.cancel((String) l.get("paymentId"), reason);
                case BANK, CASH, TAX, ACCOUNT -> posting.reverse((String) l.get("journalEntryId"), null,
                        "Reversal of opening balance " + b.get("number") + "-" + l.get("lineNumber") + ": " + reason);
            }
        }
        reversed(id, lines.stream().map(l -> (String) l.get("id")).toList(), reason);
        return detail(id);
    }

    /** Whoever entered, corrected or approved an entry: who may not take it back where two people are asked for. */
    private static List<String> people(Map<String, Object> b) {
        List<String> people = new ArrayList<>(makers(b));
        people.add((String) b.get("approvedById"));
        return people;
    }

    private void assertReversible(Map<String, Object> b) {
        assertStatus(b, "reversed", POSTED);
        assertMigrationOpen();
    }

    private static OpeningArea area(Map<String, Object> line) {
        return OpeningArea.of((String) line.get("area"));
    }

    /**
     * The workflow that approves the reversal of such a line, as for a new document of its kind; null when there is
     * none, as for a journal entry.
     */
    private static String reversalApproval(OpeningArea area) {
        return switch (area) {
            case CUSTOMER_DEBT, CUSTOMER_ADVANCE -> "invoice_cancel";
            case SUPPLIER_DEBT -> "vendor_bill_cancel";
            case SUPPLIER_ADVANCE -> "payment_void";
            case BANK, CASH, TAX, ACCOUNT -> null;
        };
    }

    /**
     * Where reversals are approved, an approval is for what was asked for. Named lines are a request of their own, so
     * what was approved for one line does not cover the next, whatever became of the others meanwhile. Without naming
     * lines it is for the entry: for all that is left of it when it is reversed. Asks in a transaction of its own, so
     * before anything is locked here. An entry with several kinds of balances asks for each of them.
     */
    private void requireReversalApproval(Map<String, Object> b, List<String> lineIds) {
        String id = (String) b.get("id");
        List<Map<String, Object>> lines = standing(id, lineIds);
        String request = id;
        String what = "opening balance " + b.get("number");
        if (lineIds != null && !lineIds.isEmpty()) {
            List<String> numbers = lines.stream().map(l -> String.valueOf(l.get("lineNumber"))).toList();
            request = id + ":" + String.join(",", numbers);
            what += numbers.size() == 1 ? ", line " + numbers.getFirst() : ", lines " + String.join(", ", numbers);
        }
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        for (Map<String, Object> l : lines) {
            String approval = reversalApproval(area(l));
            if (approval != null) {
                amounts.merge(approval, SqlRows.dec(l, "baseAmount"), BigDecimal::add);
            }
        }
        for (Map.Entry<String, BigDecimal> a : amounts.entrySet()) {
            reversals.requireApproval(a.getKey(), request, what, a.getValue());
        }
    }

    /** The posted lines to reverse; each one asked for has to stand. */
    private List<Map<String, Object>> standing(String id, List<String> lineIds) {
        List<Map<String, Object>> posted = storedLines(id).stream().filter(l -> POSTED.equals(l.get("status")))
                .toList();
        if (lineIds == null || lineIds.isEmpty()) {
            return posted;
        }
        List<Map<String, Object>> chosen = posted.stream().filter(l -> lineIds.contains((String) l.get("id"))).toList();
        if (chosen.size() != new LinkedHashSet<>(lineIds).size()) {
            throw ApiException.conflict("One of these lines is not posted, or was reversed already");
        }
        return chosen;
    }

    private void reversed(String id, List<String> lineIds, String reason) {
        jdbc.sql("UPDATE \"OpeningBalanceLine\" SET status = 'reversed', \"reversedById\" = ?, \"reversedAt\" = now(),"
                + " \"reversalReason\" = ?, \"updatedAt\" = now() WHERE id = ANY(?::text[]) AND \"organizationId\" = ?"
                + " AND status = 'posted'").params(TenantContext.userId(), reason, lineIds.toArray(String[]::new),
                org()).update();
        boolean whole = jdbc.sql("UPDATE \"OpeningBalanceBatch\" b SET status = 'reversed', \"reversedById\" = ?,"
                        + " \"reversedAt\" = now(), \"reversalReason\" = ?, \"updatedAt\" = now() WHERE b.id = ? AND"
                        + " b.\"organizationId\" = ? AND NOT EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" l WHERE"
                        + " l.\"batchId\" = b.id AND l.status = 'posted')").params(TenantContext.userId(), reason, id,
                        org()).update() > 0;
        audit.recordInTx(AuditInput.of(AUDIT, id, "cancel", Obj.of("status", POSTED), Obj.of("status", whole
                ? "reversed" : POSTED, "reversedLines", lineIds, "reason", reason)));
    }

    /** An old invoice is about to be cancelled on its own, as an invoice. */
    void beforeInvoiceCancelled(String documentId) {
        beforeUndone("documentId", documentId, "this old invoice");
    }

    void invoiceCancelled(String documentId) {
        undone("documentId", documentId, "Cancelled as an invoice");
    }

    /** An old bill is about to be voided on its own, as a bill. */
    void beforeBillVoided(String documentId) {
        beforeUndone("documentId", documentId, "this old bill");
    }

    void billVoided(String documentId) {
        undone("documentId", documentId, "Voided as a bill");
    }

    /** An advance to a supplier is about to be voided on its own, as a payment. */
    void beforeAdvanceVoided(String paymentId) {
        beforeUndone("paymentId", paymentId, "this old advance");
    }

    void advanceVoided(String paymentId) {
        undone("paymentId", paymentId, "Voided as a payment");
    }

    /**
     * What a line became can be undone on its own only while the migration is open, and by whom its entry could be
     * reversed. That entry is locked first, as everywhere here, so whoever reverses it at the same time comes before
     * or after.
     *
     * @param column where the line names it
     */
    private void beforeUndone(String column, String id, String what) {
        Map<String, Object> line = lineOf(column, id);
        if (line == null) {
            return;
        }
        Map<String, Object> b = row((String) line.get("batchId"), true);
        if (lineOf(column, id) == null) {
            throw ApiException.conflict("Opening balance " + b.get("number") + " was reversed meanwhile, and " + what
                    + " with it");
        }
        assertMigrationOpen();
        // The document itself names only whoever approved the entry. An approval of its reversal counts here as well.
        reversals.assertSeparated("paymentId".equals(column) ? "Payment" : "Document", id, people(b));
    }

    /** It was undone on its own: its line is reversed too and its old number is free again. */
    private void undone(String column, String id, String reason) {
        Map<String, Object> line = lineOf(column, id);
        if (line != null) {
            reversed((String) line.get("batchId"), List.of((String) line.get("id")), reason);
        }
    }

    private Map<String, Object> lineOf(String column, String id) {
        return SqlRows.one(jdbc.sql("SELECT id, \"batchId\" FROM \"OpeningBalanceLine\" WHERE \"" + column
                + "\" = ? AND \"organizationId\" = ? AND status = 'posted'").params(id, org()));
    }

    // ------------------------------------------------------------------ VAT of an advance

    /**
     * Say where the VAT of a posted advance stands: {@code not_declared} or {@code not_applicable}. Until then an
     * advance entered with "I don't know" cannot be used. VAT that was declared already changes the amount that is
     * posted, so that line is reversed and entered again.
     */
    @Transactional
    public Map<String, Object> decideVat(String id, String lineId, String status) {
        Map<String, Object> b = lock(id);
        assertStatus(b, "decided", POSTED);
        assertMigrationOpen();
        Map<String, Object> l = storedLines(id).stream().filter(x -> lineId.equals(x.get("id"))).findFirst()
                .orElseThrow(() -> ApiException.notFound("Opening balance line not found"));
        if (l.get("depositId") == null || !POSTED.equals(l.get("status"))) {
            throw ApiException.badRequest("Only an advance that is posted has a VAT status to decide");
        }
        if (OpeningBalanceChecks.VAT_DECLARED.equals(l.get("vatStatus"))) {
            throw ApiException.badRequest("This advance was entered without the VAT that was declared already. Reverse"
                    + " the line and enter it again if that is wrong.");
        }
        BigDecimal used = jdbc.sql("SELECT \"appliedAmount\" + \"refundedAmount\" FROM \"CustomerDeposit\" WHERE id = ?"
                + " AND \"organizationId\" = ? FOR UPDATE").params(l.get("depositId"), org()).query(BigDecimal.class)
                .single();
        if (used.signum() > 0) {
            throw ApiException.badRequest("This advance was already used: its VAT status can no longer change");
        }
        jdbc.sql("UPDATE \"OpeningBalanceLine\" SET \"vatStatus\" = ?, \"vatDecidedById\" = ?, \"vatDecidedAt\" ="
                + " now(), \"updatedAt\" = now() WHERE id = ? AND \"organizationId\" = ?")
                .params(status, TenantContext.userId(), lineId, org()).update();
        audit.recordInTx(AuditInput.of(AUDIT, id, "update", Obj.of("lineId", lineId, "vatStatus", l.get("vatStatus")),
                Obj.of("lineId", lineId, "vatStatus", status)));
        return detail(id);
    }

    // ------------------------------------------------------------------ approval requests

    /** Open the approval request when a workflow applies; the entry keeps its id. */
    private void askApproval(String id) {
        Map<String, Object> r = approvals.checkOrRequestApprovalOfAmount(APPROVAL, id, snapshot(row(id, false)));
        if (r != null) {
            jdbc.sql("UPDATE \"OpeningBalanceBatch\" SET \"approvalRequestId\" = ? WHERE id = ? AND \"organizationId\""
                    + " = ?").params(r.get("requestId"), id, org()).update();
        }
    }

    private void dropRequest(Map<String, Object> b, String reason) {
        if (b.get("approvalRequestId") != null) {
            approvals.supersede((String) b.get("approvalRequestId"), reason);
        }
    }

    /** What an approver sees, and what the rules of a workflow read. */
    private Map<String, Object> snapshot(Map<String, Object> b) {
        Map<String, Object> t = storedTotals((String) b.get("id"));
        Map<String, Object> out = Obj.of("amount", JsNumbers.js(((BigDecimal) t.get("assets"))
                .add((BigDecimal) t.get("liabilities"))), "document", "Opening balance " + b.get("number"),
                "number", b.get("number"), "cutOffDate", String.valueOf(b.get("cutOffDate")), "lines", t.get("lines"),
                "customerDebt", JsNumbers.js((BigDecimal) t.get("customerDebt")), "customerAdvance",
                JsNumbers.js((BigDecimal) t.get("customerAdvance")), "makerIds", String.join(",", makers(b)));
        for (String more : List.of("supplierDebt", "supplierAdvance", "otherAssets", "otherLiabilities")) {
            BigDecimal amount = (BigDecimal) t.get(more);
            if (amount.signum() != 0) {
                out.put(more, JsNumbers.js(amount));
            }
        }
        if (b.get("reference") != null) {
            out.put("reference", b.get("reference"));
        }
        if (b.get("branchId") != null) {
            out.put("branchId", b.get("branchId"));
        }
        return out;
    }

    // ------------------------------------------------------------------ rules

    private OpeningMigration openMigration() {
        OpeningMigration m = openings.migration().orElseThrow(() -> ApiException.conflict("Set the cut-off date first:"
                + " the first day this company works in the new system"));
        if (!m.isOpen()) {
            throw finished();
        }
        return m;
    }

    private void assertMigrationOpen() {
        if (!openings.migration().map(OpeningMigration::isOpen).orElse(false)) {
            throw finished();
        }
    }

    private static ApiException finished() {
        return ApiException.conflict("The move from the old books is finished: its opening balances no longer change");
    }

    private static void assertStatus(Map<String, Object> b, String action, String... allowed) {
        if (!List.of(allowed).contains((String) b.get("status"))) {
            throw ApiException.conflict("Opening balance " + b.get("number") + " is "
                    + switch ((String) b.get("status")) {
                        case WAITING -> "waiting for approval";
                        case RETURNED -> "returned for correction";
                        default -> b.get("status");
                    } + ": it cannot be " + action);
        }
    }

    private static void assertVersion(Map<String, Object> b, int version) {
        if (((Number) b.get("version")).intValue() != version) {
            throw ApiException.conflict("Opening balance " + b.get("number") + " was corrected meanwhile. Look at it"
                    + " again before you go on.");
        }
    }

    // ------------------------------------------------------------------ reading

    /**
     * One page of entries, newest first. A user limited to branches gets only theirs, and nobody gets an entry with a
     * line they may not see ({@link OpeningArea#openTo}).
     */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(String status, String partnerId, Integer pageIn, Integer pageSizeIn) {
        int page = pageIn == null ? 1 : Math.max(1, pageIn);
        int pageSize = pageSizeIn == null ? 25 : Math.min(200, Math.max(1, pageSizeIn));
        List<Object> params = new ArrayList<>(List.of(org()));
        StringBuilder where = new StringBuilder(" WHERE b.\"organizationId\" = ?");
        if (status != null && !status.isBlank()) {
            where.append(" AND b.status = ?");
            params.add(status);
        }
        if (partnerId != null && !partnerId.isBlank()) {
            where.append(" AND EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" x WHERE x.\"batchId\" = b.id AND"
                    + " x.\"partnerId\" = ?)");
            params.add(partnerId);
        }
        DataScope scope = scopes.scope();
        if (scope.restricted()) {
            where.append(" AND b.\"branchId\" = ANY(?::text[])");
            params.add(scope.branchArray());
        }
        String[] hidden = OpeningArea.hiddenFrom(TenantContext.permissions());
        if (hidden.length > 0) {
            where.append(" AND NOT EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" x WHERE x.\"batchId\" = b.id AND x.area"
                    + " = ANY(?::text[]))");
            params.add(hidden);
        }
        long total = jdbc.sql("SELECT count(*) FROM \"OpeningBalanceBatch\" b" + where).params(params).query(Long.class)
                .single();
        List<Map<String, Object>> rows = SqlRows.list(jdbc.sql(BATCH + where + " ORDER BY b.\"createdAt\" DESC,"
                + " b.number DESC LIMIT " + pageSize + " OFFSET " + (long) (page - 1) * pageSize).params(params));
        rows.forEach(OpeningBalanceEntryService::days);
        return PageResult.of(rows, page, pageSize, total);
    }

    /**
     * One entry with its lines, what each of them posted, and who did what with it. Whoever an approval workflow asks
     * to decide on it may read it whatever it holds: nobody should have to approve what they cannot see.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> b = inReach(row(id, false));
        OpeningArea hidden = hiddenArea(b);
        if (hidden != null && !decidesOn(id)) {
            throw refused(b, hidden);
        }
        Map<String, Object> out = detail(id);
        out.put("history", history(id));
        return out;
    }

    /**
     * Who did what with an entry, oldest first, from the audit trail. That also knows what the entry itself no longer
     * shows: a correction replaces its lines, and one line can be reversed without the others.
     */
    private List<Map<String, Object>> history(String id) {
        List<Map<String, Object>> steps = SqlRows.list(jdbc.sql("SELECT b.action::text AS action, b.\"createdAt\" AS"
                + " at, " + person("actorId") + " AS \"byName\", b.\"newValues\" ->> 'reason' AS reason,"
                + " b.\"newValues\" ->> 'vatStatus' AS \"vatStatus\", b.\"newValues\" ->> 'status' AS status,"
                + " ARRAY(SELECT l.\"lineNumber\" FROM \"OpeningBalanceLine\" l WHERE l.\"batchId\" = b.\"entityId\""
                + " AND (l.id = b.\"newValues\" ->> 'lineId' OR jsonb_exists(b.\"newValues\" -> 'reversedLines',"
                + " l.id)) ORDER BY 1) AS lines FROM \"AuditLog\" b WHERE b.\"organizationId\" = ? AND b.entity = ?"
                + " AND b.\"entityId\" = ? ORDER BY b.\"createdAt\", b.id").params(org(), AUDIT, id));
        return steps.stream().map(s -> Obj.of("what", what(s), "at", s.get("at"), "byName", s.get("byName"), "reason",
                s.get("reason"), "vatStatus", s.get("vatStatus"), "lines", s.get("lines"))).toList();
    }

    private static String what(Map<String, Object> step) {
        return switch ((String) step.get("action")) {
            case "create" -> "entered";
            case "update" -> step.get("vatStatus") == null ? "corrected" : "vat_decided";
            case "reject" -> "returned";
            case "approve" -> "approved";
            default -> "cancelled".equals(step.get("status")) ? "cancelled" : "reversed";
        };
    }

    static String person(String column) {
        return "(SELECT trim(u.\"firstName\" || ' ' || coalesce(u.\"lastName\", '')) FROM \"User\" u WHERE u.id = b.\""
                + column + "\" AND u.\"organizationId\" = b.\"organizationId\")";
    }

    /** SQL: what the lines {@code l} are worth in the company's currency, as {@link #totals}. */
    private static final String TOTALS = worth("l.area = 'customer_debt'", "customerDebt") + ", "
            + worth("l.area = 'customer_advance'", "customerAdvance") + ", "
            + worth("l.area = 'supplier_debt'", "supplierDebt") + ", "
            + worth("l.area = 'supplier_advance'", "supplierAdvance") + ", "
            + worth("l.side = 'debit'", "otherAssets") + ", " + worth("l.side = 'credit'", "otherLiabilities") + ", "
            + worth("l.area IN ('customer_debt', 'supplier_advance') OR l.side = 'debit'", "assets") + ", "
            + worth("l.area IN ('customer_advance', 'supplier_debt') OR l.side = 'credit'", "liabilities");

    private static String worth(String which, String name) {
        return "coalesce(sum(l.\"baseAmount\") FILTER (WHERE " + which + "), 0) AS \"" + name + "\"";
    }

    private static final String BATCH = "SELECT b.id, b.number, b.status, b.version, b.\"cutOffDate\", b.\"branchId\","
            + " b.reference, b.notes, b.\"createdById\", " + person("createdById") + " AS \"createdByName\","
            + " b.\"createdAt\", b.\"approvedById\", " + person("approvedById") + " AS \"approvedByName\","
            + " b.\"approvedAt\", " + person("returnedById") + " AS \"returnedByName\", b.\"returnedAt\","
            + " b.\"returnReason\", " + person("cancelledById") + " AS \"cancelledByName\", b.\"cancelledAt\","
            + " b.\"cancelReason\", " + person("reversedById") + " AS \"reversedByName\", b.\"reversedAt\","
            + " b.\"reversalReason\", b.\"approvalRequestId\", (SELECT r.status::text FROM \"ApprovalRequest\" r WHERE"
            + " r.id = b.\"approvalRequestId\") AS \"approvalStatus\", s.* FROM \"OpeningBalanceBatch\" b CROSS JOIN"
            + " LATERAL (SELECT count(*) AS \"lineCount\", count(DISTINCT l.\"partnerId\") AS \"partnerCount\","
            + " min(p.name) AS \"partnerName\", count(DISTINCT l.\"accountId\") AS \"accountCount\","
            + " min(a.code || ' ' || a.name) AS \"accountName\", " + TOTALS + ", coalesce(sum(l.\"baseAmount\")"
            + " FILTER (WHERE l.status = 'reversed'), 0) AS"
            + " \"reversedAmount\" FROM \"OpeningBalanceLine\" l LEFT JOIN \"Partner\" p ON p.id = l.\"partnerId\""
            + " LEFT JOIN \"Account\" a ON a.id = l.\"accountId\" WHERE l.\"batchId\" = b.id) s";

    private Map<String, Object> detail(String id) {
        Map<String, Object> out = SqlRows.one(jdbc.sql(BATCH + " WHERE b.id = ? AND b.\"organizationId\" = ?")
                .params(id, org()));
        days(out);
        out.put("makerIds", makers(row(id, false)));
        List<Map<String, Object>> lines = SqlRows.list(jdbc.sql("SELECT l.*, p.code AS \"partnerCode\", p.name AS"
                + " \"partnerName\", a.code AS \"accountCode\", a.name AS \"accountName\", d.\"documentNumber\","
                + " d.\"documentType\"::text AS \"documentType\", d.status::text AS \"documentStatus\","
                + " d.\"amountPaid\","
                + " d.\"amountResidual\", c.number AS \"depositNumber\", c.status AS \"depositStatus\", c.amount -"
                + " c.\"appliedAmount\" - c.\"refundedAmount\" AS \"depositAvailable\", y.\"paymentNumber\","
                + " y.status::text AS \"paymentStatus\", y.\"unallocatedAmount\" AS \"paymentAvailable\","
                + " e.\"entryNumber\", e.\"postingDate\", e.\"balanceDate\" FROM \"OpeningBalanceLine\" l"
                + " LEFT JOIN \"Partner\" p ON p.id = l.\"partnerId\""
                + " LEFT JOIN \"Account\" a ON a.id = l.\"accountId\""
                + " LEFT JOIN \"Document\" d ON d.id = l.\"documentId\" LEFT JOIN \"CustomerDeposit\" c"
                + " ON c.id = l.\"depositId\" LEFT JOIN \"Payment\" y ON y.id = l.\"paymentId\""
                + " LEFT JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE"
                + " l.\"batchId\" = ? AND l.\"organizationId\" = ? ORDER BY l.\"lineNumber\"").params(id, org()));
        out.put("lines", lines.stream().map(OpeningBalanceEntryService::line).toList());
        return out;
    }

    private static Map<String, Object> line(Map<String, Object> l) {
        Map<String, Object> out = Obj.of("id", l.get("id"), "lineNumber", l.get("lineNumber"), "area", l.get("area"),
                "status", l.get("status"), "partnerId", l.get("partnerId"), "partnerCode", l.get("partnerCode"),
                "partnerName", l.get("partnerName"), "amount", l.get("amount"), "currencyCode", l.get("currencyCode"),
                "exchangeRate", l.get("exchangeRate"), "baseAmount", l.get("baseAmount"), "reference",
                l.get("reference"), "oldDate", day(l.get("oldDate")), "dueDate", day(l.get("dueDate")), "description",
                l.get("description"), "addToExisting", l.get("addToExisting"));
        if (l.get("accountId") != null) {
            out.putAll(Obj.of("accountId", l.get("accountId"), "accountCode", l.get("accountCode"), "accountName",
                    l.get("accountName"), "side", l.get("side")));
        }
        out.put("vat", l.get("vatStatus") == null ? null : Obj.of("status", l.get("vatStatus"), "taxId",
                l.get("vatTaxId"), "amount", l.get("vatAmount"), "invoiceNumber", l.get("vatInvoiceNumber"), "month",
                l.get("vatMonth"), "decidedAt", l.get("vatDecidedAt"), "decidedById", l.get("vatDecidedById")));
        out.put("document", l.get("documentId") == null ? null : Obj.of("id", l.get("documentId"), "number",
                l.get("documentNumber"), "type", l.get("documentType"), "status", l.get("documentStatus"),
                "amountPaid", l.get("amountPaid"), "amountResidual", l.get("amountResidual")));
        out.put("deposit", l.get("depositId") == null ? null : Obj.of("id", l.get("depositId"), "number",
                l.get("depositNumber"), "status", l.get("depositStatus"), "available", l.get("depositAvailable")));
        if (l.get("paymentId") != null) {
            out.put("payment", Obj.of("id", l.get("paymentId"), "number", l.get("paymentNumber"), "status",
                    l.get("paymentStatus"), "available", l.get("paymentAvailable")));
        }
        out.put("journalEntry", l.get("journalEntryId") == null ? null : Obj.of("id", l.get("journalEntryId"),
                "entryNumber", l.get("entryNumber"), "postingDate", l.get("postingDate"), "balanceDate",
                l.get("balanceDate")));
        out.put("reversal", l.get("reversedAt") == null ? null : Obj.of("reversedAt", l.get("reversedAt"),
                "reversedById", l.get("reversedById"), "reason", l.get("reversalReason")));
        return out;
    }

    private static void days(Map<String, Object> b) {
        b.put("cutOffDate", day(b.get("cutOffDate")));
    }

    private static String day(Object v) {
        return v == null ? null : v.toString();
    }

    private Map<String, Object> row(String id, boolean lock) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"OpeningBalanceBatch\" WHERE id = ? AND \"organizationId\" = ?"
                + (lock ? " FOR UPDATE" : "")).params(id, org()));
    }

    private Map<String, Object> find(String id) {
        return reachable(row(id, false));
    }

    private Map<String, Object> lock(String id) {
        return reachable(row(id, true));
    }

    private Map<String, Object> reachable(Map<String, Object> b) {
        OpeningArea hidden = hiddenArea(inReach(b));
        if (hidden != null) {
            throw refused(b, hidden);
        }
        return b;
    }

    /** The entry, if there is one and it belongs to a branch the user may see. */
    private Map<String, Object> inReach(Map<String, Object> b) {
        if (b == null) {
            throw ApiException.notFound("Opening balance not found");
        }
        scopes.assertBranch((String) b.get("branchId"));
        return b;
    }

    /** The first area among the lines that is not open to the user, or null ({@link OpeningArea#openTo}). */
    private OpeningArea hiddenArea(Map<String, Object> b) {
        String[] hidden = OpeningArea.hiddenFrom(TenantContext.permissions());
        return hidden.length == 0 ? null : jdbc.sql("SELECT area FROM \"OpeningBalanceLine\" WHERE \"batchId\" = ? AND"
                + " area = ANY(?::text[]) ORDER BY \"lineNumber\" LIMIT 1").params(b.get("id"), hidden)
                .query(String.class).optional().map(OpeningArea::of).orElse(null);
    }

    private static ApiException refused(Map<String, Object> b, OpeningArea hidden) {
        return ApiException.forbidden("You cannot open " + b.get("number") + ". It holds " + hidden.refusal());
    }

    /** Whether a workflow asks the user, or somebody they stand in for, to decide on an entry, or has asked before. */
    private boolean decidesOn(String id) {
        ApprovalHubService.Concerning theirs = approvalHub.concerning(List.of(APPROVAL));
        return theirs.waiting().contains(id) || theirs.decided().contains(id);
    }

    @SuppressWarnings("unchecked")
    private static List<String> makers(Map<String, Object> b) {
        return (List<String>) (List<?>) b.get("makerIds");
    }

    private List<Map<String, Object>> storedLines(String id) {
        return SqlRows.list(jdbc.sql("SELECT * FROM \"OpeningBalanceLine\" WHERE \"batchId\" = ? AND \"organizationId\""
                + " = ? ORDER BY \"lineNumber\"").params(id, org()));
    }

    private static LineInput input(Map<String, Object> l) {
        return new LineInput((String) l.get("area"), (String) l.get("partnerId"), (String) l.get("accountId"),
                (String) l.get("side"), SqlRows.dec(l, "amount"),
                (String) l.get("currencyCode"), SqlRows.dec(l, "exchangeRate"), (String) l.get("reference"),
                day(l.get("oldDate")), day(l.get("dueDate")), (String) l.get("description"),
                Boolean.TRUE.equals(l.get("addToExisting")), l.get("vatStatus") == null ? null : new VatInput(
                        (String) l.get("vatStatus"), (String) l.get("vatTaxId"), (BigDecimal) l.get("vatAmount"),
                        (String) l.get("vatInvoiceNumber"), (String) l.get("vatMonth")));
    }

    /** The number of {@code lines}, and what they are worth. */
    private Map<String, Object> storedTotals(String id) {
        return SqlRows.one(jdbc.sql("SELECT count(*) AS lines, " + TOTALS + " FROM \"OpeningBalanceLine\" l WHERE"
                + " l.\"batchId\" = ? AND l.\"organizationId\" = ?").params(id, org()));
    }

    /** What the audit trail keeps of an entry: every line, because a correction replaces them. */
    private static Map<String, Object> content(String number, EntryInput in, List<Checked> lines) {
        return Obj.of("number", number, "reference", trim(in.reference()), "totals", totals(lines), "lines",
                lines.stream().map(OpeningBalanceEntryService::kept).toList());
    }

    private static Map<String, Object> kept(Checked l) {
        Map<String, Object> out = Obj.of("line", l.number(), "area", l.area().value(), "partnerId", l.partnerId(),
                "amount", l.amount(), "currencyCode", l.currency(), "exchangeRate", l.currency() == null ? null
                        : l.rate(), "reference", l.reference(), "oldDate", day(l.oldDate()), "dueDate",
                day(l.dueDate()), "vatStatus", l.vat() == null ? null : l.vat().status());
        if (l.account() != null) {
            out.put("accountId", l.account().id());
            out.put("side", l.side());
        }
        return out;
    }

    private static String trim(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
