package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.AccountResolverService;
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
 */
@Component
public class PosRounding {

    public static final String LINE_KIND = "rounding";
    public static final String ACCOUNT_CODE = "ROUNDING";
    public static final String ACCOUNT_NAME = "Rounding Differences";
    public static final String ACCOUNT_MAPPING = "rounding";
    public static final String LABEL = "Rounding";

    private final DocumentBuilderService builder;
    private final AccountResolverService accounts;
    private final PosSettingsService settings;

    public PosRounding(DocumentBuilderService builder, AccountResolverService accounts, PosSettingsService settings) {
        this.builder = builder;
        this.accounts = accounts;
        this.settings = settings;
    }

    /** A bill's totals after rounding; {@code amount} = the rounding line (zero = no line). */
    public record Rounded(Totals totals, BigDecimal amount) {

        public boolean hasLine() {
            return amount.signum() != 0;
        }
    }

    /**
     * How a bill is paid, as far as its rounding goes: whether cash is part of it, what is paid by other means, and all
     * the tenders together ({@code null}: not stated).
     */
    public record Paid(boolean cash, BigDecimal other, BigDecimal sum) {

        /** Nothing in cash (a credit sale, a quote, mobile money or a card alone). */
        public static final Paid NO_CASH = new Paid(false, BigDecimal.ZERO, null);
        /** All of it in cash. */
        public static final Paid ALL_CASH = new Paid(true, BigDecimal.ZERO, null);
    }

    /** The rounded target for {@code total}: currency decimals, then the cash increment on what is paid in cash. */
    public BigDecimal target(BigDecimal total, Paid paid) {
        BigDecimal t = total.setScale(builder.moneyScale(), RoundingMode.HALF_UP);
        RetailSettings.CashRounding rule = settings.retail().cashRounding();
        if (!rule.appliesToPayment(paid.cash())) {
            return t;
        }
        if (OfflineReplay.active() && paid.sum() != null && paid.sum().compareTo(t) == 0) {
            return t; // sold by a device that does not round (Android): booked at the amount it took
        }
        if ("all".equals(rule.appliesTo())) {
            return cash(t);
        }
        BigDecimal inCash = t.subtract(paid.other());
        return inCash.signum() <= 0 ? t : paid.other().add(cash(inCash));
    }

    /** An amount paid in cash, in or out, rounded to the increment; as it is without one, and never down to nothing. */
    public BigDecimal cash(BigDecimal amount) {
        BigDecimal rounded = settings.retail().cashRounding().apply(amount);
        return rounded.signum() == 0 ? amount : rounded;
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
        RetailSettings.CashRounding cash = settings.retail().cashRounding();
        return Obj.of("amount", PosSql.js(total.subtract(unrounded)), "increment", PosSql.js(cash.increment()), "mode",
                cash.mode(), "appliesTo", cash.appliesTo(), "total", PosSql.js(total), "cashTotal", PosSql.js(cashTotal),
                "cashAdjustment", PosSql.js(cashTotal.subtract(unrounded)));
    }

    /** Rounding Differences ({@code ROUNDING}), created with its mapping on first use. */
    public String account() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "other_expense", ACCOUNT_MAPPING);
    }

    /**
     * How {@code input} pays its bill. Cash is part of it with a {@code cash} tender, or with no tenders and a cash (or
     * absent) {@code paymentMethod}; never for a credit sale.
     */
    public static Paid paid(Map<String, Object> input) {
        if (input == null || "credit".equals(input.get("settleMode"))) {
            return Paid.NO_CASH;
        }
        List<Object> tenders = PosSql.list(input.get("tenders"));
        if (tenders.isEmpty()) {
            Object pm = input.get("paymentMethod");
            return pm == null || "cash".equals(pm) ? Paid.ALL_CASH : Paid.NO_CASH;
        }
        boolean cash = false;
        BigDecimal other = BigDecimal.ZERO;
        BigDecimal sum = BigDecimal.ZERO;
        for (Object t : tenders) {
            if (t instanceof Map<?, ?> m) {
                BigDecimal amount = PosSql.dec(m.get("amount"));
                sum = sum.add(amount);
                if ("cash".equals(m.get("method"))) {
                    cash = true;
                } else {
                    other = other.add(amount);
                }
            }
        }
        return new Paid(cash, other, sum);
    }
}
