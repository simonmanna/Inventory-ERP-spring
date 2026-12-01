package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.kernel.common.Obj;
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
 * cash-rounding increment ({@code retail.cashRounding}) and the payment includes cash (or {@code appliesTo = all}), the
 * total is rounded to that increment instead. The difference is one more, untaxed bill line ({@code lineKind =
 * rounding}) on the shared "Rounding Differences" account (code {@code ROUNDING}, mapping {@code rounding}, created on
 * first use), so the
 * invoice, its payment, the drawer and the GL all carry the same rounded total.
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

    /** The rounded target for {@code total}: currency decimals, then the cash increment when it applies. */
    public BigDecimal target(BigDecimal total, boolean cashPayment) {
        BigDecimal t = total.setScale(builder.moneyScale(), RoundingMode.HALF_UP);
        RetailSettings.CashRounding cash = settings.retail().cashRounding();
        if (cash.appliesToPayment(cashPayment)) {
            t = cash.apply(t);
        }
        return t;
    }

    /**
     * {@code totals} (priced from {@code inputs}, service charge included) rounded for a payment that is
     * {@code cashPayment}. {@code forPosting} resolves (and creates if missing) the rounding account for the line.
     */
    public Rounded apply(List<LineInput> inputs, Totals totals, boolean cashPayment, boolean forPosting) {
        BigDecimal diff = target(totals.total(), cashPayment).subtract(totals.total());
        if (diff.signum() == 0) {
            return new Rounded(totals, BigDecimal.ZERO);
        }
        String account = forPosting ? account() : null;
        List<LineInput> all = new ArrayList<>(inputs);
        all.add(new LineInput(null, null, null, null, account, LABEL, BigDecimal.ONE, diff, BigDecimal.ZERO,
                "percentage", null, null, "manual", null, "product", Boolean.FALSE));
        return new Rounded(builder.prepareLines(all), diff);
    }

    /** Quote view: {@code amount} (currency rounding in {@code total}), the cash increment and the cash total. */
    public Map<String, Object> quoteView(BigDecimal unrounded) {
        BigDecimal total = target(unrounded, false);
        BigDecimal cashTotal = target(unrounded, true);
        RetailSettings.CashRounding cash = settings.retail().cashRounding();
        return Obj.of("amount", PosSql.js(total.subtract(unrounded)), "increment", PosSql.js(cash.increment()),
                "appliesTo", cash.appliesTo(), "total", PosSql.js(total), "cashTotal", PosSql.js(cashTotal),
                "cashAdjustment", PosSql.js(cashTotal.subtract(unrounded)));
    }

    /** Rounding Differences ({@code ROUNDING}), created with its mapping on first use. */
    public String account() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "other_expense", ACCOUNT_MAPPING);
    }

    /**
     * True when a payment described by {@code input} includes cash: a {@code cash} tender, or no tenders and a cash (or
     * absent) {@code paymentMethod}; never for a credit sale.
     */
    public static boolean cashPayment(Map<String, Object> input) {
        if (input == null || "credit".equals(input.get("settleMode"))) {
            return false;
        }
        List<Object> tenders = PosSql.list(input.get("tenders"));
        if (!tenders.isEmpty()) {
            return tenders.stream().anyMatch(t -> t instanceof Map<?, ?> m && "cash".equals(m.get("method")));
        }
        Object pm = input.get("paymentMethod");
        return pm == null || "cash".equals(pm);
    }
}
