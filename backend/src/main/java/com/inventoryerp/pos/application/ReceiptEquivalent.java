package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.accounting.application.TillCurrencyService;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.settings.CompanySettingsService;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The total of a receipt or bill in a second currency (owner request 2026-12-26; no Nest counterpart). The company
 * chooses the currency in Company Settings; none is chosen by default and nothing is printed. The figure is only
 * information for the customer: it is not stored and books nothing.
 */
@Component
public class ReceiptEquivalent {

    /** {@code rate}: units of the company's currency for 1 unit of {@code currency}. */
    public record Rate(String currency, BigDecimal rate, int decimals) {

        /** The row's label: {@code "In USD (at 4,500):"}. */
        String label() {
            BigDecimal shown = rate.round(new MathContext(8, RoundingMode.HALF_UP)).stripTrailingZeros();
            return "In " + currency + " (at " + fixed(shown, Math.max(0, shown.scale())) + "):";
        }

        /** {@code amount} of the company's currency in this one ({@code "USD 20.00"}), or null when it comes to nothing. */
        String text(BigDecimal amount) {
            BigDecimal value = amount.divide(rate, decimals, RoundingMode.HALF_UP);
            return value.signum() == 0 ? null : currency + " " + fixed(value, decimals);
        }

        private static String fixed(BigDecimal n, int scale) {
            return String.format(Locale.US, "%,." + scale + "f", n);
        }
    }

    private final JdbcClient jdbc;
    private final ReceiptHeader settings;
    private final TillCurrencyService tills;
    private final CurrencyService currencies;

    public ReceiptEquivalent(JdbcClient jdbc, ReceiptHeader settings, TillCurrencyService tills,
            CurrencyService currencies) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.tills = tills;
        this.currencies = currencies;
    }

    /**
     * The chosen currency with its rate at {@code at}, or {@code null} when none is chosen, it is the company's own, or
     * it has no rate yet. The rate at which the tills take the currency comes first, so that the paper and the till
     * agree; a currency the tills do not take uses the company's exchange rate for sales.
     */
    public Rate at(Instant at) {
        Object chosen = settings.settingValue(CompanySettingsService.RECEIPT_CURRENCY);
        String base = ForeignCash.functional(jdbc, org());
        if (!(chosen instanceof String code) || code.isBlank() || code.equals(base)) {
            return null;
        }
        BigDecimal rate = rateOf(code, base, at);
        if (rate == null) {
            return null;
        }
        int decimals = jdbc.sql("SELECT coalesce((SELECT \"decimalPlaces\" FROM \"Currency\" WHERE code = ?), 2)")
                .param(code).query(Integer.class).single();
        return new Rate(code, rate, decimals);
    }

    /**
     * Units of {@code base} for 1 {@code code} at {@code at}: the rate at which the tills take it, else the company's
     * exchange rate for sales; {@code null} when there is none.
     */
    BigDecimal rateOf(String code, String base, Instant at) {
        BigDecimal rate = tills.takingRate(code, at);
        if (rate == null) {
            CurrencyService.Policy p = currencies.policy("sales");
            rate = currencies.findRate(code, base, at, p.rateType(), p.requireApprovedRate());
        }
        return rate == null || rate.signum() <= 0 ? null : rate;
    }

    /** What a till that prints by itself needs, kept on the device with the head and foot; {@code null}: print none. */
    public Map<String, Object> forTill() {
        Rate r = at(Instant.now());
        return r == null ? null : Obj.of("currency", r.currency(), "rate", PosSql.js(r.rate()), "decimals", r.decimals());
    }
}
