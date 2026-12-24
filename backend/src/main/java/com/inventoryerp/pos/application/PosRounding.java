package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TillTenderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OfflineReplay;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * R-series (docs/spec/pos-retail.md) — the rounding line of a POS bill.
 *
 * <p>Every POS bill total is rounded HALF_UP to the organisation currency's decimals (UGX 0; 2 when unknown): a 15 %
 * discount on 3,333 UGX or 0.237 kg × 12,500 no longer leaves fractions a till cannot take. When the organisation set a
 * cash-rounding increment ({@code retail.cashRounding}), what is paid in cash is rounded to that increment, and only
 * that: a bill paid in part by mobile money, card or credit keeps those amounts, and the cash that completes it is
 * rounded. With {@code appliesTo = all} every total is rounded. The difference is one more, untaxed bill line
 * ({@code lineKind = rounding}) on the shared "Rounding Differences" account (code {@code ROUNDING}, mapping
 * {@code rounding}, created on first use), so the invoice, its payment, the drawer and the GL all carry the same total.
 *
 * <p>ADR-S106: money in another currency counts at its value, like mobile money: 5 USD at 3,750 pay 18,750 of a bill,
 * and only the shillings next to them are rounded. A rest that no coin can pay is dropped. What the till hands back in
 * the company's currency is rounded too; as {@link TillTenderService.CashSteps} this class tells the payment by how much.
 */
@Component
public class PosRounding implements TillTenderService.CashSteps {

    public static final String LINE_KIND = "rounding";
    public static final String ACCOUNT_CODE = "ROUNDING";
    public static final String ACCOUNT_NAME = "Rounding Differences";
    public static final String ACCOUNT_MAPPING = "rounding";
    public static final String LABEL = "Rounding";

    private final DocumentBuilderService builder;
    private final AccountResolverService accounts;
    private final PosSettingsService settings;
    private final PostingService posting;

    public PosRounding(DocumentBuilderService builder, AccountResolverService accounts, PosSettingsService settings,
            PostingService posting) {
        this.builder = builder;
        this.accounts = accounts;
        this.settings = settings;
        this.posting = posting;
    }

    /** A bill's totals after rounding; {@code amount} = the rounding line (zero = no line). */
    public record Rounded(Totals totals, BigDecimal amount) {

        public boolean hasLine() {
            return amount.signum() != 0;
        }
    }

    /**
     * How a bill is paid, as far as its rounding goes.
     *
     * @param cash    whether cash of the company's own currency is part of it
     * @param foreign whether money in another currency is part of it (its value is in {@code other})
     * @param other   what is paid by other means than own cash
     * @param sum     all the tenders together ({@code null}: not stated)
     */
    public record Paid(boolean cash, boolean foreign, BigDecimal other, BigDecimal sum) {

        /** Nothing in cash (a credit sale, a quote, mobile money or a card alone). */
        public static final Paid NO_CASH = new Paid(false, false, BigDecimal.ZERO, null);
        /** All of it in cash. */
        public static final Paid ALL_CASH = new Paid(true, false, BigDecimal.ZERO, null);
    }

    /**
     * How cash is rounded: the company's rule, or, for a sale or refund an offline till sends later, the one that till
     * rounded by ({@link OfflineReplay#CASH_ROUNDING}). The money has changed hands, and the drawer is counted by it. A
     * rule the company never had is not believed; that a till did not round always is.
     */
    private RetailSettings.CashRounding rule() {
        RetailSettings retail = settings.retail();
        if (OfflineReplay.stated(OfflineReplay.CASH_ROUNDING) instanceof Map<?, ?> stated
                && stated.get("increment") instanceof Number) {
            RetailSettings.CashRounding then = RetailSettings.CashRounding.of(stated);
            if (!then.active() || retail.knows(then)) {
                return then;
            }
        }
        return retail.cashRounding();
    }

    @Override
    public boolean roundedBefore(BigDecimal amount, BigDecimal given) {
        return settings.retail().earlierCashRounding().stream().anyMatch(r -> r.apply(amount).compareTo(given) == 0);
    }

    /** Whether the organisation rounds cash at all. */
    public boolean active() {
        return rule().active();
    }

    /** The rounded target for {@code total}: currency decimals, then the cash increment on what is paid in cash. */
    public BigDecimal target(BigDecimal total, Paid paid) {
        BigDecimal t = total.setScale(builder.moneyScale(), RoundingMode.HALF_UP);
        RetailSettings.CashRounding rule = rule();
        if (!rule.appliesToPayment(paid.cash() || paid.foreign())) {
            return t;
        }
        if (OfflineReplay.active() && paid.sum() != null && paid.sum().compareTo(t) == 0) {
            return t; // sold by a device that does not round (Android): booked at the amount it took
        }
        if ("all".equals(rule.appliesTo())) {
            t = cash(t);
            if (!paid.foreign()) {
                return t;
            }
        }
        BigDecimal rest = t.subtract(paid.other());
        if (rest.signum() <= 0) {
            return t;
        }
        if (paid.cash()) {
            return paid.other().add(cash(rest));
        }
        // no own cash next to the money in another currency: what is left is paid to the shilling, or is too little
        // for any coin and dropped (32 USD at 3,750 pay a bill of 120,040)
        return round(rest).signum() == 0 ? paid.other() : t;
    }

    /**
     * What closes a posted bill of which {@code open} is left when it is paid like this. Its total cannot change any
     * more, so the difference to {@code open} goes to the rounding account with the payment: 39,285 in cash is closed
     * with 39,300 where cash is rounded to 100, and 120,040 with 32 USD at 3,750. Without cash nothing is rounded, and
     * {@code open} itself always closes a bill.
     */
    public BigDecimal settling(BigDecimal open, Paid paid) {
        if (!active() || !(paid.cash() || paid.foreign())) {
            return open;
        }
        BigDecimal rest = open.subtract(paid.other());
        if (rest.signum() <= 0) {
            return open;
        }
        if (paid.cash()) {
            return paid.other().add(cash(rest));
        }
        return round(rest).signum() == 0 ? paid.other() : open;
    }

    /** An amount paid in cash, in or out, rounded to the increment; as it is without one, and never down to nothing. */
    public BigDecimal cash(BigDecimal amount) {
        BigDecimal rounded = round(amount);
        return rounded.signum() == 0 ? amount : rounded;
    }

    /** The same where nothing is an answer: the change that is left when a customer pays in another currency. */
    @Override
    public BigDecimal round(BigDecimal amount) {
        return rule().apply(amount);
    }

    @Override
    public BigDecimal within(BigDecimal amount) {
        return rule().within(amount);
    }

    /**
     * {@code totals} (priced from {@code inputs}, service charge included) rounded for the payment {@code paid}.
     * {@code forPosting} resolves (and creates if missing) the rounding account for the line.
     */
    public Rounded apply(List<LineInput> inputs, Totals totals, Paid paid, boolean forPosting) {
        BigDecimal diff = target(totals.total(), paid).subtract(totals.total());
        if (diff.signum() == 0) {
            return new Rounded(totals, BigDecimal.ZERO);
        }
        String account = forPosting ? account() : null;
        List<LineInput> all = new ArrayList<>(inputs);
        all.add(new LineInput(null, null, null, null, account, LABEL, BigDecimal.ONE, diff, BigDecimal.ZERO,
                "percentage", null, null, "manual", null, "product", Boolean.FALSE));
        return new Rounded(builder.prepareLines(all), diff);
    }

    /** Quote view: {@code amount} (currency rounding in {@code total}), the cash rule and the total paid all in cash. */
    public Map<String, Object> quoteView(BigDecimal unrounded) {
        BigDecimal total = target(unrounded, Paid.NO_CASH);
        BigDecimal cashTotal = target(unrounded, Paid.ALL_CASH);
        RetailSettings.CashRounding cash = rule();
        return Obj.of("amount", PosSql.js(total.subtract(unrounded)), "increment", PosSql.js(cash.increment()), "mode",
                cash.mode(), "appliesTo", cash.appliesTo(), "total", PosSql.js(total), "cashTotal", PosSql.js(cashTotal),
                "cashAdjustment", PosSql.js(cashTotal.subtract(unrounded)));
    }

    /** Rounding Differences ({@code ROUNDING}), created with its mapping on first use. */
    @Override
    public String account() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "other_expense", ACCOUNT_MAPPING);
    }

    /**
     * How {@code input} pays its bill. Cash is part of it with a {@code cash} tender in the company's currency, or with
     * no tenders and a cash (or absent) {@code paymentMethod}; never for a credit sale.
     */
    public Paid paid(Map<String, Object> input) {
        if (input == null || "credit".equals(input.get("settleMode"))) {
            return Paid.NO_CASH;
        }
        List<Object> tenders = PosSql.list(input.get("tenders"));
        if (tenders.isEmpty()) {
            Object pm = input.get("paymentMethod");
            return pm == null || "cash".equals(pm) ? Paid.ALL_CASH : Paid.NO_CASH;
        }
        boolean cash = false;
        boolean foreign = false;
        BigDecimal other = BigDecimal.ZERO;
        BigDecimal sum = BigDecimal.ZERO;
        for (Object t : tenders) {
            if (t instanceof Map<?, ?> m) {
                BigDecimal amount = PosSql.dec(m.get("amount"));
                sum = sum.add(amount);
                boolean otherCurrency = m.get("tenderCurrency") instanceof String c
                        && TillTenderService.isForeign(c, posting.baseCurrency());
                foreign |= otherCurrency;
                if ("cash".equals(m.get("method")) && !otherCurrency) {
                    cash = true;
                } else {
                    other = other.add(amount);
                }
            }
        }
        return new Paid(cash, foreign, other, sum);
    }
}
