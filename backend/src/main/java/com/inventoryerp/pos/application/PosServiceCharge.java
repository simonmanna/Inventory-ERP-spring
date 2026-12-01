package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.invoicing.application.DocumentBuilderService.LineInput;
import com.inventoryerp.invoicing.application.DocumentBuilderService.PreparedLine;
import com.inventoryerp.invoicing.application.DocumentBuilderService.Totals;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.common.OfflineReplay;
import com.inventoryerp.kernel.settings.SettingResolverService;
import com.inventoryerp.kernel.settings.SettingResolverService.SettingContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * ADR-S099 — the restaurant service charge on the one shared invoice core.
 *
 * <p>The charge is an extra bill line priced by {@link DocumentBuilderService#prepareLines}: quantity 1, unit price =
 * {@code percent} of the bill's net subtotal (after line and bill discounts, before tax), rounded HALF_UP to the
 * organisation currency's decimals (UGX 0; 2 when unknown); revenue account "Service Charge Income" (code 4150, mapping {@code pos_service_charge_income}, created on
 * first use); tax = the setting's {@code taxId}, else the organisation's default sales tax, when the setting is taxable
 * (charged on top: the line is never tax-inclusive). The quote, the payment preflight, the invoice, the split bills and
 * the pre-bill all price it here, so they agree to the cent.
 *
 * <p>Never applied while replaying an offline sale ({@link OfflineReplay}): the device priced the sale without it.
 */
@Component
public class PosServiceCharge {

    /** {@code InvoiceItem.lineKind} of the service-charge line. */
    public static final String LINE_KIND = "service_charge";
    public static final String ACCOUNT_CODE = "4150";
    public static final String ACCOUNT_NAME = "Service Charge Income";
    public static final String ACCOUNT_MAPPING = "pos_service_charge_income";

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PosSettingsService settings;
    private final DocumentBuilderService builder;
    private final AccountResolverService accounts;
    private final SettingResolverService resolver;

    public PosServiceCharge(PosSettingsService settings, DocumentBuilderService builder, AccountResolverService accounts,
            SettingResolverService resolver) {
        this.settings = settings;
        this.builder = builder;
        this.accounts = accounts;
        this.resolver = resolver;
    }

    /**
     * A priced service charge: {@code totals} are the bill's totals <em>with</em> the charge, whose line is the last of
     * {@code totals.prepared()}.
     */
    public record Charge(ServiceChargePolicy policy, BigDecimal base, BigDecimal amount, Totals totals,
            List<LineInput> inputs) {

        public PreparedLine line() {
            return totals.prepared().getLast();
        }

        /** Response / receipt view: label, percent, base, amount (net), taxAmount, total. */
        public Map<String, Object> toMap() {
            PreparedLine l = line();
            return Obj.of("label", l.description(), "percent", PosSql.js(policy.percent()), "taxable",
                    l.taxAmount().signum() != 0, "base", PosSql.js(base), "amount", PosSql.js(l.subtotal()),
                    "taxAmount", PosSql.js(l.taxAmount()), "total", PosSql.js(l.total()));
        }
    }

    /**
     * The charge on a bill of {@code orderType} whose lines ({@code inputs}) price to {@code base}; {@code null} when
     * none applies. {@code forPosting} resolves (and creates if missing) the income account for the line.
     */
    public Charge compute(List<LineInput> inputs, Totals base, Object orderType, boolean forPosting) {
        // A1 (owner decision D2): a replayed sale carries the charge only when its device priced and collected it, so
        // the server total matches what the customer paid; older devices that never charged it are left as they were.
        if ((OfflineReplay.active() && !OfflineReplay.hint(OfflineReplay.SERVICE_CHARGE_APPLIED)) || base == null) {
            return null;
        }
        ServiceChargePolicy policy = settings.serviceCharge();
        if (!policy.appliesTo(orderType) || base.subtotal().signum() <= 0) {
            return null;
        }
        // Whole currency units (owner decision 2026-11-30: UGX bills carry no fractions; 2 if the currency is unknown).
        BigDecimal amount = base.subtotal().multiply(policy.percent()).divide(HUNDRED, builder.moneyScale(),
                RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            return null;
        }
        String taxId = policy.taxable() ? policy.taxId() != null ? policy.taxId() : defaultSalesTax() : null;
        String account = forPosting ? incomeAccount() : null;
        List<LineInput> all = new ArrayList<>(inputs);
        all.add(new LineInput(null, null, null, null, account, policy.lineLabel(), BigDecimal.ONE, amount,
                BigDecimal.ZERO, "percentage", null, null, "manual", taxId, "product", Boolean.FALSE));
        return new Charge(policy, base.subtotal(), amount, builder.prepareLines(all), List.copyOf(all));
    }

    /**
     * Android review A1 (B2): what an offline till needs to price the charge exactly as {@link #compute} does — the
     * policy, whether it is charged at all, the line label, the tax the line carries (the default sales tax when the
     * policy names none) and the money scale the amount is rounded to. Shipped by the sync pull as the
     * {@code pos.serviceCharge} setting.
     */
    public Map<String, Object> deviceView() {
        ServiceChargePolicy policy = settings.serviceCharge();
        Map<String, Object> view = new LinkedHashMap<>(policy.toMap());
        view.put("lineLabel", policy.lineLabel());
        view.put("effectiveTaxId", policy.taxable() ? policy.taxId() != null ? policy.taxId() : defaultSalesTax() : null);
        view.put("moneyScale", builder.moneyScale());
        return view;
    }

    /** {@link #compute} without the income account (quotes, previews). */
    public Charge preview(List<LineInput> inputs, Totals base, Object orderType) {
        return compute(inputs, base, orderType, false);
    }

    /**
     * Totals of a saved order's live lines with the order's (or {@code input}'s) bill discount, and the service charge
     * when it applies ({@code charge} null otherwise).
     */
    public record Priced(Totals totals, Charge charge, List<LineInput> inputs) {

        public Priced(Totals totals, Charge charge) {
            this(totals, charge, List.of());
        }

        public Totals withCharge() {
            return charge == null ? totals : charge.totals();
        }

        /** The bill's line inputs including the service-charge line (what {@link #withCharge} was priced from). */
        public List<LineInput> chargedInputs() {
            return charge == null ? inputs : charge.inputs();
        }
    }

    /** {@code inputs} plus the service-charge line when {@code charge} applies. */
    public static List<LineInput> chargedInputs(List<LineInput> inputs, Charge charge) {
        return charge == null ? inputs : charge.inputs();
    }

    public Priced savedOrder(Map<String, Object> order, List<Map<String, Object>> items, Map<String, Object> input) {
        Map<String, Object> in = input == null ? Map.of() : input;
        Map<String, Object> discountInput = new LinkedHashMap<>(in);
        discountInput.put("transactionDiscountType", first(in.get("transactionDiscountType"),
                order.get("transactionDiscountType"), "percentage"));
        discountInput.put("transactionDiscountAmount", first(in.get("transactionDiscountAmount"),
                order.get("transactionDiscountAmount"), 0));
        discountInput.put("transactionDiscountPercent", first(in.get("transactionDiscountPercent"),
                order.get("transactionDiscountPercent"), 0));
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> i : items) {
            if (Boolean.TRUE.equals(i.get("cancelled"))) {
                continue;
            }
            Map<String, Object> l = new LinkedHashMap<>(i);
            l.put("quantity", PosSql.num(i.get("quantity")));
            l.put("unitPrice", PosSql.num(i.get("unitPrice")));
            l.put("discountPercent", PosSql.num(i.get("discountPercent")));
            l.put("discountAmount", PosSql.num(i.get("discountAmount")));
            l.put("discountType", i.get("discountType") == null ? null : i.get("discountType").toString());
            lines.add(l);
        }
        List<LineInput> inputs = PosLines.lineInputs(PricingPolicy.discountedLines(lines, discountInput));
        Totals totals = builder.prepareLines(inputs);
        return new Priced(totals, preview(inputs, totals, order.get("orderType")), inputs);
    }

    private static Object first(Object a, Object b, Object dflt) {
        return a != null ? a : b != null ? b : dflt;
    }

    /** Service Charge Income (4150), created with its mapping on first use. */
    public String incomeAccount() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "revenue", ACCOUNT_MAPPING);
    }

    private String defaultSalesTax() {
        String id = resolver.resolveString("accounting.defaultSalesTaxId", SettingContext.EMPTY);
        return id == null || id.isBlank() ? null : id;
    }
}
