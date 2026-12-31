package com.inventoryerp.pos.web;

import com.inventoryerp.accounting.application.TillCurrencyService;
import com.inventoryerp.accounting.application.TillRateService;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.shared.validation.OneOf;
import com.inventoryerp.shared.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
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
 * ADR-S106: set-up of tills that take payment in other currencies (extension; no Nest counterpart): the currencies a
 * till accepts, their rates with history, the drawer account of each register per currency, and the notes and coins
 * of a currency. A pending rate is approved or rejected through {@code POST /currencies/rates/{id}/approve|reject}.
 */
@RestController
@RequestMapping("/pos")
public class PosTillCurrencyController {

    /** How a till currency is used; a field left out keeps its value. */
    public record TillCurrencyRequest(
            Boolean isActive,
            @Min(value = 0, message = "sortOrder must not be less than 0") Integer sortOrder,
            @OneOf({"single", "buy_sell"}) String rateMode,
            Boolean allowChange) {}

    /** The account that holds a register's cash of one till currency. */
    public record DrawerRequest(@NotBlank(message = "should not be empty") String accountId) {}

    /**
     * A new till rate; {@code sellRate} is left out by a company that uses one rate for both directions. A rate far from
     * the one in force is refused (409 {@code TILL_RATE_LARGE_CHANGE}) until it is sent with {@code confirmLargeChange}.
     */
    public record TillRateRequest(
            @NotBlank(message = "should not be empty") String currencyCode,
            @NotNull(message = "buyRate must be a number conforming to the specified constraints") BigDecimal buyRate,
            BigDecimal sellRate,
            String effectiveAt,
            @NotBlank(message = "should not be empty") String reason,
            Boolean confirmLargeChange) {}

    /**
     * Whether a till rate waits for a second person, and by how many percent it may differ from the one in force without
     * being confirmed, and whether it is the exchange rate of the whole system (left out: as they are).
     */
    public record RatePolicyRequest(
            @NotNull(message = "requireApproval must be a boolean value") Boolean requireApproval,
            @DecimalMin(value = "0", message = "largeChangePct must not be less than 0")
            @DecimalMax(value = "1000", message = "largeChangePct must not be greater than 1000")
            BigDecimal largeChangePct,
            Boolean applyToBooks) {}

    /** One note or coin. */
    public record DenominationRequest(
            @NotNull(message = "faceValue must be a number conforming to the specified constraints")
            BigDecimal faceValue,
            @OneOf({"note", "coin"}) String kind,
            Boolean isActive) {}

    /** The whole list of a currency's notes and coins; it replaces the stored one. */
    public record DenominationsRequest(
            @NotEmpty(message = "should not be empty") List<@Valid DenominationRequest> denominations) {}

    private final TillCurrencyService till;
    private final TillRateService rates;

    public PosTillCurrencyController(TillCurrencyService till, TillRateService rates) {
        this.till = till;
        this.rates = rates;
    }

    @GetMapping("/till-currencies")
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> forTill(@RequestParam(required = false) String cashRegisterId,
            @RequestParam(required = false) String cashSessionId) {
        return till.forTill(cashRegisterId, cashSessionId);
    }

    @GetMapping("/till-currencies/setup")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> setup() {
        return till.setup();
    }

    @PutMapping("/till-currencies/{code}")
    @RequirePermissions(Permissions.SETTING__UPDATE)
    public Map<String, Object> save(@PathVariable String code, @Valid @RequestBody TillCurrencyRequest dto) {
        return till.save(code, new TillCurrencyService.Setting(dto.isActive(), dto.sortOrder(), dto.rateMode(),
                dto.allowChange()));
    }

    @GetMapping("/till-currencies/drawers")
    @RequirePermissions(Permissions.CASH_REGISTER__READ)
    public List<Map<String, Object>> drawers(@RequestParam(required = false) String cashRegisterId) {
        return till.drawers(cashRegisterId);
    }

    @PutMapping("/till-currencies/{code}/drawers/{cashRegisterId}")
    @RequirePermissions(Permissions.CASH_REGISTER__UPDATE)
    public Map<String, Object> setDrawer(@PathVariable String code, @PathVariable String cashRegisterId,
            @Valid @RequestBody DrawerRequest dto) {
        return till.setDrawer(code, cashRegisterId, dto.accountId());
    }

    @PostMapping("/till-rates")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.CURRENCY__UPDATE)
    public Map<String, Object> enterRate(@Valid @RequestBody TillRateRequest dto) {
        return till.enterRate(new TillRateService.Entry(dto.currencyCode(), dto.buyRate(), dto.sellRate(),
                instant(dto.effectiveAt()), dto.reason(), Boolean.TRUE.equals(dto.confirmLargeChange())));
    }

    /** {@code effectiveAt}: left out or empty means "from now"; otherwise an ISO-8601 date-time. */
    private static Instant instant(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return EntityPatch.toInstant(s.trim());
        } catch (DateTimeException e) {
            throw ApiException.badRequest("effectiveAt must be a valid ISO 8601 date string");
        }
    }

    @GetMapping("/till-rates/history")
    @RequirePermissions(Permissions.CURRENCY__READ)
    public List<Map<String, Object>> rateHistory(@RequestParam(required = false) String currencyCode,
            @RequestParam(required = false) String limit) {
        return rates.history(currencyCode, limit == null || limit.isEmpty() ? 100 : (int) JsNumbers.number(limit));
    }

    @GetMapping("/till-rates/policy")
    @RequirePermissions(Permissions.CURRENCY__READ)
    public Map<String, Object> ratePolicy() {
        return rates.policy();
    }

    @PutMapping("/till-rates/policy")
    @RequirePermissions(Permissions.CURRENCY__POLICY)
    public Map<String, Object> saveRatePolicy(@Valid @RequestBody RatePolicyRequest dto) {
        return rates.savePolicy(dto.requireApproval(), dto.largeChangePct(), dto.applyToBooks());
    }

    @GetMapping("/denominations/{code}")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> denominations(@PathVariable String code) {
        return till.denominations(code);
    }

    @PutMapping("/denominations/{code}")
    @RequirePermissions(Permissions.SETTING__UPDATE)
    public Map<String, Object> saveDenominations(@PathVariable String code,
            @Valid @RequestBody DenominationsRequest dto) {
        return till.saveDenominations(code, dto.denominations().stream()
                .map(d -> new TillCurrencyService.Denomination(d.faceValue(), d.kind(), d.isActive())).toList());
    }
}
