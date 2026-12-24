package com.inventoryerp.accounting.web;

import com.inventoryerp.accounting.application.BankReconciliationService;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.crud.QueryParams;
import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.web.PageResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /bank-reconciliation} (port of {@code bank-reconciliation.controller.ts}). */
@RestController
@RequestMapping("/bank-reconciliation")
public class BankReconciliationController {

    /** {@code StatementLineDto}. */
    public record StatementLineRequest(
            @NotNull(message = "must be a valid ISO 8601 date string")
            @Pattern(regexp = AccountingDtos.ISO_DATE, message = "must be a valid ISO 8601 date string") String postedAt,
            String externalRef,
            @NotNull(message = "must be a string") String description,
            @NotNull(message = "must be a number conforming to the specified constraints") BigDecimal amount,
            String currencyCode) {}

    /** {@code ImportStatementDto}. */
    public record ImportStatementRequest(
            @NotNull(message = "must be a string") String bankAccountId,
            @NotNull(message = "must be a string") String currencyCode,
            @NotNull(message = "must be an array") List<@Valid StatementLineRequest> lines) {}

    /** {@code MatchDto}. */
    public record MatchRequest(Double dateToleranceDays, String notes, Boolean signed) {}

    /** Manual match of one statement line: to a payment, or to a ledger line that has none (exactly one of them). */
    public record MatchLineRequest(String paymentId, String journalLineId) {}

    /** Why a line has no payment behind it. */
    public record ExcludeLineRequest(@NotEmpty(message = "should not be empty") String note) {}

    private final BankReconciliationService svc;

    private final com.inventoryerp.accounting.application.BankReconciliationReopenService reopening;

    public BankReconciliationController(BankReconciliationService svc,
            com.inventoryerp.accounting.application.BankReconciliationReopenService reopening) {
        this.svc = svc;
        this.reopening = reopening;
    }

    @PostMapping("/import")
    @Idempotent
    @RequirePermissions(Permissions.BANK_ACCOUNT__UPDATE)
    public Map<String, Object> importStatement(@Valid @RequestBody ImportStatementRequest dto) {
        return svc.importStatement(dto.bankAccountId(), dto.lines().stream()
                .map(l -> new BankReconciliationService.StatementLine(l.postedAt(), l.externalRef(), l.description(), l.amount(),
                        l.currencyCode() != null ? l.currencyCode() : dto.currencyCode()))
                .toList(), dto.currencyCode());
    }

    @PostMapping("/match")
    @Idempotent
    @RequirePermissions(Permissions.BANK_ACCOUNT__UPDATE)
    public Map<String, Object> match(@RequestParam(required = false) String bankAccountId,
            @Valid @RequestBody(required = false) MatchRequest dto) {
        return svc.match(bankAccountId, dto == null ? null : dto.dateToleranceDays(), dto == null ? null : dto.notes(),
                dto != null && Boolean.TRUE.equals(dto.signed()));
    }

    @PostMapping("/unmatch/{lineId}")
    @Idempotent
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @RequirePermissions(Permissions.BANK_ACCOUNT__UPDATE)
    public Map<String, Object> unmatch(@PathVariable String lineId) {
        return svc.unmatch(lineId);
    }

    @GetMapping("/lines")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public PageResult<Map<String, Object>> lines(@RequestParam Map<String, String> query) {
        return svc.lines(query.get("bankAccountId"), query.get("status"), QueryParams.page(query, "bankAccountId",
                "status"));
    }

    @GetMapping("/runs")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public List<Map<String, Object>> runs(@RequestParam String bankAccountId) {
        return svc.runs(bankAccountId);
    }

    @GetMapping("/summary")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public Map<String, Object> summary(@RequestParam String bankAccountId) {
        return svc.summary(bankAccountId);
    }

    @GetMapping("/lines/{lineId}/candidates")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public List<Map<String, Object>> candidates(@PathVariable String lineId) {
        return svc.candidates(lineId);
    }

    @PostMapping("/lines/{lineId}/match")
    @Idempotent
    @RequirePermissions(Permissions.BANK_ACCOUNT__UPDATE)
    public Map<String, Object> matchLine(@PathVariable String lineId, @Valid @RequestBody MatchLineRequest dto) {
        if ((dto.paymentId() == null) == (dto.journalLineId() == null)) {
            throw com.inventoryerp.shared.web.ApiException.badRequest("State either paymentId or journalLineId");
        }
        return dto.paymentId() != null ? svc.matchLine(lineId, dto.paymentId())
                : svc.matchLedgerLine(lineId, dto.journalLineId());
    }

    /** Unreconciled ledger lines (no payment behind them) that fit the statement line. */
    @GetMapping("/lines/{lineId}/ledger-candidates")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public List<Map<String, Object>> ledgerCandidates(@PathVariable String lineId) {
        return svc.ledgerCandidates(lineId);
    }

    /** Unreconciled ledger lines up to a day, to state which are on their way to the bank. */
    @GetMapping("/ledger-items")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public Map<String, Object> ledgerItems(@RequestParam String bankAccountId,
            @RequestParam(required = false) String asOf) {
        return svc.ledgerItems(bankAccountId, statementDay(asOf));
    }

    private static java.time.Instant statementDay(String asOf) {
        return FxRevaluationController.endOfDay(asOf == null || asOf.isEmpty() ? BusinessZone.today().toString() : asOf);
    }

    @PostMapping("/lines/{lineId}/exclude")
    @Idempotent
    @RequirePermissions(Permissions.BANK_ACCOUNT__UPDATE)
    public Map<String, Object> excludeLine(@PathVariable String lineId, @Valid @RequestBody ExcludeLineRequest dto) {
        return svc.excludeLine(lineId, dto.note());
    }

    @GetMapping("/status")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public Map<String, Object> status(@RequestParam(required = false) String bankAccountId) {
        return svc.status(bankAccountId);
    }

    /** ACC-6 extension: lock body — statement date, the bank's closing balance and an optional note. */
    public record LockStatementRequest(
            @NotNull(message = "must be a string") String bankAccountId,
            @NotNull(message = "must be a valid ISO 8601 date string")
            @Pattern(regexp = AccountingDtos.ISO_DATE, message = "must be a valid ISO 8601 date string") String asOf,
            @NotNull(message = "must be a number conforming to the specified constraints") BigDecimal closingBalance,
            String notes,
            List<String> inTransitLineIds,
            Boolean acceptOpenLines) {}

    /** ACC-6 extension: reconciliation statement (closing + outstanding book items vs ledger + unrecorded lines). */
    @GetMapping("/statement")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public Map<String, Object> statement(@RequestParam(required = false) String bankAccountId,
            @RequestParam(required = false) String asOf, @RequestParam(required = false) BigDecimal closingBalance,
            @RequestParam(required = false) List<String> inTransitLineIds) {
        return svc.statement(bankAccountId, statementDay(asOf), closingBalance,
                inTransitLineIds == null ? List.of() : inTransitLineIds);
    }

    /** ACC-6 extension: lock a reconciled statement; lines on or before {@code asOf} are frozen. */
    @PostMapping("/statement")
    @Idempotent
    @RequirePermissions(Permissions.BANK_RECONCILIATION__APPROVE)
    public Map<String, Object> lockStatement(@Valid @RequestBody LockStatementRequest dto) {
        return svc.lockStatement(dto.bankAccountId(), FxRevaluationController.endOfDay(dto.asOf()),
                dto.closingBalance(), dto.notes(), dto.inTransitLineIds() == null ? List.of() : dto.inTransitLineIds(),
                Boolean.TRUE.equals(dto.acceptOpenLines()));
    }

    /** Why a locked reconciliation is reopened. */
    public record ReopenRequest(@NotNull(message = "must be a string") String reason) {}

    /** The account's locks, newest first, with who locked and who reopened them. */
    @GetMapping("/statements")
    @RequirePermissions(Permissions.BANK_ACCOUNT__READ)
    public List<Map<String, Object>> statements(@RequestParam String bankAccountId) {
        return reopening.history(bankAccountId);
    }

    /**
     * Reopen the latest lock. The service itself requires {@code bank_reconciliation:reopen}: anyone who may see the
     * reconciliation gets that far, so that a refused attempt is on record.
     */
    @PostMapping("/statements/{id}/reopen")
    @Idempotent
    @RequirePermissions(value = {Permissions.BANK_RECONCILIATION__REOPEN, Permissions.BANK_ACCOUNT__READ}, anyOf = true)
    public Map<String, Object> reopen(@PathVariable String id, @Valid @RequestBody ReopenRequest dto) {
        return reopening.reopen(id, dto.reason());
    }
}
