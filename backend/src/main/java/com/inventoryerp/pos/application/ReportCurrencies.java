package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;

import com.inventoryerp.accounting.application.ForeignCash;
import com.inventoryerp.kernel.common.Obj;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The currencies the POS reports can be read in (owner request 2026-12-27; no Nest counterpart): the company's own and
 * each one it has a rate for. A report is converted as a whole at one rate, that of its last day, so that its rows still
 * add up to its totals. The books stay in the company's currency.
 */
@Service
public class ReportCurrencies {

    private final JdbcClient jdbc;
    private final ReceiptEquivalent rates;

    public ReportCurrencies(JdbcClient jdbc, ReceiptEquivalent rates) {
        this.jdbc = jdbc;
        this.rates = rates;
    }

    private record Known(String code, String name, int decimals) {}

    /**
     * {@code rate}: units of the company's currency for 1 of the other, in force when the trading day {@code toDate}
     * ended, or now when it has not. {@code current}: there was none yet at that time, so it is the one in force now.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> list(String toDate) {
        String org = org();
        String base = ForeignCash.functional(jdbc, org);
        Instant now = Instant.now();
        Instant end = PosReportsService.tradingRange(PosReportsService.parseRange(toDate, toDate)).end();
        Instant at = end.isBefore(now) ? end : now;
        List<Known> known = jdbc.sql("SELECT c.code, c.name, c.\"decimalPlaces\" FROM \"Currency\" c WHERE c.\"isActive\""
                        + " AND c.code <> ? AND EXISTS (SELECT 1 FROM \"CurrencyRate\" r WHERE (r.\"organizationId\" = ? OR"
                        + " r.\"organizationId\" IS NULL) AND ((r.\"fromCode\" = c.code AND r.\"toCode\" = ?) OR"
                        + " (r.\"fromCode\" = ? AND r.\"toCode\" = c.code))) ORDER BY c.code")
                .params(base, org, base, base)
                .query((rs, n) -> new Known(rs.getString(1), rs.getString(2), rs.getInt(3))).list();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Known c : known) {
            BigDecimal then = rates.rateOf(c.code(), base, at);
            BigDecimal rate = then != null ? then : rates.rateOf(c.code(), base, now);
            if (rate != null) {
                out.add(Obj.of("code", c.code(), "name", c.name(), "decimals", c.decimals(), "rate",
                        rate.stripTrailingZeros().toPlainString(), "current", then == null));
            }
        }
        return Obj.of("baseCurrency", base, "currencies", out);
    }
}
