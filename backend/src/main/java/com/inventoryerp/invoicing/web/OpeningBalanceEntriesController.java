package com.inventoryerp.invoicing.web;

import com.inventoryerp.accounting.application.OpeningMigrationService;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.EntryInput;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.LineInput;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.NewPartnerInput;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.VatInput;
import com.inventoryerp.invoicing.application.OpeningBalanceOverviewService;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-S108: the move from the old books. The cut-off date, and the opening balance entries that are entered, approved
 * and reversed for it (additive to the NestJS reference). The routes a company without a cut-off date uses are in
 * {@link FinanceExtensionsController}. Every write needs an Idempotency-Key.
 */
@RestController
@RequestMapping("/opening-balances")
public class OpeningBalanceEntriesController {

    private static final String SHORT = "must be shorter than or equal to 120 characters";
    private static final String LONG = "must be shorter than or equal to 500 characters";
    private static final String NUMBER = "must be a positive number";

    /** {@code PUT /opening-balances/migration}. */
    public record CutOffRequest(@NotBlank(message = "must be a valid date") String cutOffDate) {}

    /** Where the VAT of an old advance stands; the other fields only when it is {@code declared}. */
    public record VatRequest(
            @NotNull(message = "must be given")
            @OneOf({"not_declared", "not_applicable", "declared", "unknown"}) String status,
            String taxId,
            @Positive(message = NUMBER) BigDecimal amount,
            @Size(max = 120, message = SHORT) String invoiceNumber,
            /* the month it was declared, as in 2026-10 */
            @Size(max = 7, message = "must be a month such as 2026-10") String month) {}

    /**
     * One old balance. Without a {@code reference} (the number of the old invoice or bill) it is an old total. The first
     * four areas name a customer or supplier, the others an account and its side: {@code debit} when the company has it
     * or is owed it, {@code credit} when it owes it.
     */
    public record LineRequest(
            @NotNull(message = "must be given")
            @OneOf({"customer_debt", "customer_advance", "supplier_debt", "supplier_advance", "bank", "cash", "tax",
                "account"}) String area,
            String partnerId,
            String accountId,
            @OneOf({"debit", "credit"}) String side,
            BigDecimal amount,
            @Size(max = 3, message = "must be a currency code such as USD") String currencyCode,
            @Positive(message = NUMBER) BigDecimal exchangeRate,
            @Size(max = 120, message = SHORT) String reference,
            String oldDate,
            String dueDate,
            @Size(max = 500, message = LONG) String description,
            Boolean addToExisting,
            @Valid VatRequest vat) {

        LineInput toInput() {
            return new LineInput(area, partnerId, accountId, side, amount, currencyCode, exchangeRate, reference,
                    oldDate, dueDate, description, Boolean.TRUE.equals(addToExisting), vat == null ? null
                            : new VatInput(vat.status(), vat.taxId(), vat.amount(), vat.invoiceNumber(), vat.month()));
        }
    }

    /** What is entered, previewed or corrected; {@code version} is the version that was corrected. */
    public record EntryRequest(
            @Size(max = 120, message = SHORT) String reference,
            @Size(max = 500, message = LONG) String notes,
            @NotNull(message = "must be given")
            @Size(min = 1, max = OpeningBalanceEntryService.MAX_LINES, message = "must have between 1 and 100 entries")
            @Valid List<LineRequest> lines,
            Integer version) {

        EntryInput toInput() {
            return new EntryInput(reference, notes, lines.stream().map(LineRequest::toInput).toList());
        }
    }

    /** A customer or supplier who is on the form and not saved yet. */
    public record NewPartnerRequest(@Size(max = 500, message = LONG) String name, String receivableAccountId,
            String payableAccountId) {

        NewPartnerInput toInput() {
            return new NewPartnerInput(name, receivableAccountId, payableAccountId);
        }
    }

    /**
     * {@code POST …/preview}; {@code entryId} when an entry is being corrected. With a {@code newPartner} the lines
     * without a {@code partnerId} are theirs.
     */
    public record PreviewRequest(@NotNull(message = "must be given")
            @Size(min = 1, max = OpeningBalanceEntryService.MAX_LINES, message = "must have between 1 and 100 entries")
            @Valid List<LineRequest> lines, String entryId, @Valid NewPartnerRequest newPartner) {}

    /** {@code version}: the version the approver has read. */
    public record ApproveRequest(@NotNull(message = "must be given") Integer version,
            @Size(max = 500, message = LONG) String comment) {}

    /** Why an entry is returned or cancelled. */
    public record ReasonRequest(@NotBlank(message = "should not be empty") @Size(max = 500, message = LONG)
            String reason) {}

    /** {@code lineIds}: only these lines; without them every line that still stands. */
    public record ReverseRequest(@NotBlank(message = "should not be empty") @Size(max = 500, message = LONG)
            String reason, @Size(max = OpeningBalanceEntryService.MAX_LINES) List<@NotNull String> lineIds) {}

    /** Where the VAT of a posted advance stands. */
    public record VatDecisionRequest(@NotNull(message = "must be given")
            @OneOf({"not_declared", "not_applicable", "unknown"}) String status) {}

    private final OpeningMigrationService migrations;
    private final OpeningBalanceEntryService entries;
    private final OpeningBalanceOverviewService overview;

    public OpeningBalanceEntriesController(OpeningMigrationService migrations, OpeningBalanceEntryService entries,
            OpeningBalanceOverviewService overview) {
        this.migrations = migrations;
        this.entries = entries;
        this.overview = overview;
    }

    private static LocalDate day(String value) {
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(value + " is not a date");
        }
    }

    // ------------------------------------------------------------------ cut-off date

    /** The cut-off date, and what lies before it or before {@code candidate}. */
    @GetMapping("/migration")
    @RequirePermissions(value = {Permissions.OPENING_BALANCE__READ, Permissions.OPENING_BALANCE__CREATE,
            Permissions.OPENING_BALANCE__APPROVE, Permissions.OPENING_BALANCE__CLOSE}, anyOf = true)
    public Map<String, Object> migration(@RequestParam(required = false) String candidate) {
        return migrations.view(candidate == null || candidate.isBlank() ? null : day(candidate));
    }

    @PutMapping("/migration")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__CLOSE)
    public Map<String, Object> setCutOffDate(@Valid @RequestBody CutOffRequest dto) {
        return migrations.setCutOffDate(day(dto.cutOffDate()));
    }

    // ------------------------------------------------------------------ entries

    /** What the lines would post, and what is wrong with them. Writes nothing. */
    @PostMapping("/preview")
    @ResponseStatus(HttpStatus.OK)
    @RequirePermissions(value = {Permissions.OPENING_BALANCE__CREATE, Permissions.OPENING_BALANCE__APPROVE},
            anyOf = true)
    public Map<String, Object> preview(@Valid @RequestBody PreviewRequest dto) {
        return entries.preview(new EntryInput(null, null, dto.lines().stream().map(LineRequest::toInput).toList()),
                dto.entryId(), dto.newPartner() == null ? null : dto.newPartner().toInput());
    }

    /** The accounts that take an old balance of their own: bank, cash, tax and others. */
    @GetMapping("/accounts")
    @RequirePermissions(value = {Permissions.ACCOUNT__READ, Permissions.OPENING_BALANCE__READ,
            Permissions.OPENING_BALANCE__APPROVE, Permissions.OPENING_BALANCE__CLOSE}, anyOf = true)
    public List<Map<String, Object>> accounts() {
        return overview.accounts();
    }

    /** How far the move is: what is posted by customers, suppliers and accounts, and what still waits for somebody. */
    @GetMapping("/summary")
    @RequirePermissions(value = {Permissions.OPENING_BALANCE__READ, Permissions.OPENING_BALANCE__CREATE,
            Permissions.OPENING_BALANCE__APPROVE, Permissions.OPENING_BALANCE__CLOSE}, anyOf = true)
    public Map<String, Object> summary() {
        return overview.summary();
    }

    /** What one customer brought along from the old books, and what became of it. */
    @GetMapping("/customers/{partnerId}")
    @RequirePermissions(Permissions.INVOICE__READ)
    public Map<String, Object> customer(@PathVariable String partnerId) {
        return overview.customer(partnerId);
    }

    /** What one supplier was owed and paid in advance in the old books, and what became of it. */
    @GetMapping("/suppliers/{partnerId}")
    @RequirePermissions(Permissions.EXPENSE__READ)
    public Map<String, Object> supplier(@PathVariable String partnerId) {
        return overview.supplier(partnerId);
    }

    @GetMapping("/entries")
    @RequirePermissions(value = {Permissions.OPENING_BALANCE__READ, Permissions.OPENING_BALANCE__CREATE,
            Permissions.OPENING_BALANCE__APPROVE, Permissions.OPENING_BALANCE__CLOSE}, anyOf = true)
    public PageResult<Map<String, Object>> list(
            @RequestParam(required = false) @OneOf({"waiting_approval", "returned", "posted", "reversed", "cancelled"})
            String status,
            @RequestParam(required = false) String partnerId,
            @RequestParam(required = false) @Min(1) Integer page,
            @RequestParam(required = false) @Min(1) @Max(200) Integer pageSize) {
        return entries.list(status, partnerId, page, pageSize);
    }

    @GetMapping("/entries/{id}")
    @RequirePermissions(value = {Permissions.OPENING_BALANCE__READ, Permissions.OPENING_BALANCE__CREATE,
            Permissions.OPENING_BALANCE__APPROVE, Permissions.OPENING_BALANCE__CLOSE}, anyOf = true)
    public Map<String, Object> get(@PathVariable String id) {
        return entries.get(id);
    }

    /** Save an entry; it waits for approval. */
    @PostMapping("/entries")
    @ResponseStatus(HttpStatus.CREATED)
    @Idempotent(required = true, keepStatus = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__CREATE)
    public Map<String, Object> create(@Valid @RequestBody EntryRequest dto) {
        return entries.create(dto.toInput());
    }

    /** Correct an entry that is not posted yet. */
    @PutMapping("/entries/{id}")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__CREATE)
    public Map<String, Object> correct(@PathVariable String id, @Valid @RequestBody EntryRequest dto) {
        if (dto.version() == null) {
            throw ApiException.badRequest("version must be given");
        }
        return entries.correct(id, dto.version(), dto.toInput());
    }

    /** Approve and post. */
    @PostMapping("/entries/{id}/approve")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__APPROVE)
    public Map<String, Object> approve(@PathVariable String id, @Valid @RequestBody ApproveRequest dto) {
        return entries.approve(id, dto.version(), dto.comment());
    }

    /** Send it back to whoever entered it. */
    @PostMapping("/entries/{id}/return")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__APPROVE)
    public Map<String, Object> sendBack(@PathVariable String id, @Valid @RequestBody ReasonRequest dto) {
        return entries.sendBack(id, dto.reason());
    }

    /** Drop an entry that was not posted. */
    @PostMapping("/entries/{id}/cancel")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__CREATE)
    public Map<String, Object> cancel(@PathVariable String id, @Valid @RequestBody ReasonRequest dto) {
        return entries.cancel(id, dto.reason());
    }

    /** Reverse a posted entry or some of its lines. */
    @PostMapping("/entries/{id}/reverse")
    @Idempotent(required = true)
    @RequirePermissions({Permissions.OPENING_BALANCE__APPROVE, Permissions.JOURNAL_ENTRY__REVERSE})
    public Map<String, Object> reverse(@PathVariable String id, @Valid @RequestBody ReverseRequest dto) {
        return entries.reverse(id, dto.lineIds(), dto.reason());
    }

    /** Decide where the VAT of a posted advance stands. */
    @PostMapping("/entries/{id}/lines/{lineId}/vat")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.OPENING_BALANCE__APPROVE)
    public Map<String, Object> decideVat(@PathVariable String id, @PathVariable String lineId,
            @Valid @RequestBody VatDecisionRequest dto) {
        return entries.decideVat(id, lineId, dto.status());
    }
}
