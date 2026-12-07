package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.idempotency.Idempotent;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosGiftCardService;
import com.inventoryerp.pos.application.PosNoReceiptReturnService;
import com.inventoryerp.shared.validation.OneOf;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** R-series (docs/spec/pos-retail.md): gift cards and no-receipt returns at the retail till. */
@RestController
@RequestMapping("/pos")
public class PosRetailController {

    /** Sell a gift card. */
    public record IssueGiftCardRequest(
            @Pattern(regexp = "^[A-Za-z0-9-]{4,40}$", message = "code must be 4 to 40 letters, digits or dashes")
            String code,
            @NotNull(message = "amount must be a positive number") @Positive(message = "amount must be a positive number")
            BigDecimal amount,
            @NotBlank(message = "cashSessionId should not be empty") String cashSessionId,
            @NotNull(message = "method must be one of the following values: cash, card, mobile_money")
            @OneOf({"cash", "card", "mobile_money"}) String method,
            String accountId,
            String partnerId,
            LocalDate expiresAt,
            String note) {}

    /** Write off a gift card's remaining balance, or undo the write-off. */
    public record GiftCardWriteOffRequest(
            @NotBlank(message = "reason should not be empty")
            @Size(max = 500, message = "reason must be shorter than or equal to 500 characters") String reason) {}

    /** One returned line. */
    public record NoReceiptLine(
            @NotBlank(message = "productId should not be empty") String productId,
            String variantId,
            @NotNull(message = "quantity must be a positive number") @Positive(message = "quantity must be a positive number")
            BigDecimal quantity,
            @DecimalMin(value = "0", message = "unitPrice must not be less than 0") BigDecimal unitPrice) {}

    /** A no-receipt return. */
    public record NoReceiptReturnRequest(
            @NotBlank(message = "cashSessionId should not be empty") String cashSessionId,
            @NotBlank(message = "reason should not be empty") String reason,
            @NotEmpty(message = "lines should not be empty") List<@Valid NoReceiptLine> lines,
            @OneOf({"cash", "store_credit"}) String refundTo,
            String partnerId,
            @OneOf({"restock", "no_return"}) String stockDisposition,
            @NotBlank(message = "overrideById should not be empty") String overrideById,
            @NotBlank(message = "overridePin should not be empty") String overridePin) {}

    private final PosGiftCardService giftCards;
    private final PosNoReceiptReturnService returns;

    public PosRetailController(PosGiftCardService giftCards, PosNoReceiptReturnService returns) {
        this.giftCards = giftCards;
        this.returns = returns;
    }

    // idempotent POSTs answer 200 (the idempotency interceptor), as every POS money route
    @PostMapping("/gift-cards")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> issue(@Valid @RequestBody IssueGiftCardRequest dto) {
        return giftCards.issue(new PosGiftCardService.IssueInput(dto.code(), dto.amount(), dto.cashSessionId(),
                dto.method(), dto.accountId(), dto.partnerId(), dto.expiresAt(), dto.note()));
    }

    @GetMapping("/gift-cards")
    @RequirePermissions(Permissions.POS__WRITE_OFF)
    public Map<String, Object> list(@RequestParam(required = false) String filter,
            @RequestParam(required = false) String search, @RequestParam(required = false) Integer limit) {
        return giftCards.list(filter, search, limit);
    }

    @PostMapping("/gift-cards/{id}/write-off")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__WRITE_OFF)
    public Map<String, Object> writeOff(@PathVariable String id, @Valid @RequestBody GiftCardWriteOffRequest dto) {
        return giftCards.writeOff(id, dto.reason());
    }

    @PostMapping("/gift-cards/{id}/write-off/reverse")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__WRITE_OFF)
    public Map<String, Object> reverseWriteOff(@PathVariable String id, @Valid @RequestBody GiftCardWriteOffRequest dto) {
        return giftCards.reverseWriteOff(id, dto.reason());
    }

    @GetMapping("/gift-cards/{code}")
    @RequirePermissions(Permissions.POS__CHECKOUT)
    public Map<String, Object> get(@PathVariable String code) {
        return giftCards.get(code);
    }

    @PostMapping("/returns/no-receipt")
    @Idempotent(required = true)
    @RequirePermissions(Permissions.POS__REFUND)
    public Map<String, Object> noReceiptReturn(@Valid @RequestBody NoReceiptReturnRequest dto) {
        return returns.create(new PosNoReceiptReturnService.Input(dto.cashSessionId(), dto.reason(),
                dto.lines().stream().map(l -> new PosNoReceiptReturnService.Line(l.productId(), l.variantId(),
                        l.quantity(), l.unitPrice())).toList(), dto.refundTo(), dto.partnerId(), dto.stockDisposition(),
                dto.overrideById(), dto.overridePin()));
    }
}
