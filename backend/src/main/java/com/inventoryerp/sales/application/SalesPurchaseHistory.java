package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.org;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * What each customer bought, for the audiences and follow-ups of the CRM (ADR-S109). It reads the same invoices and till
 * sales, days and rates as the report center ({@link SalesReportFacts}), so "last purchase" and "amount spent" here are the
 * figures the sales reports show.
 *
 * <p>Each answer is one statement of its own, of the organization of the caller and inside their transaction. Joined into one
 * statement, Postgres expects next to nothing to meet two conditions on such sums and works out the third again for each
 * customer that does: with 100,000 invoices it did not come to an end.
 */
@Component
public class SalesPurchaseHistory {

    /** The day of a customer's last purchase and the number of purchases. */
    public record Visits(LocalDate last, long count) {}

    /** Earlier and later than any sale. */
    private static final LocalDate EVER = LocalDate.of(1970, 1, 1);
    public static final LocalDate NEVER = LocalDate.of(9999, 1, 1);

    private final SalesReportFacts facts;
    private final SalesDb db;

    public SalesPurchaseHistory(SalesReportFacts facts, SalesDb db) {
        this.facts = facts;
        this.db = db;
    }

    /**
     * By customer: what they bought from {@code since} on ({@code null}: ever). Whoever bought nothing is not in it, and a
     * balance taken over from another system is no purchase.
     */
    public Map<String, Visits> visits(LocalDate since) {
        Map<String, Visits> out = new HashMap<>();
        read(new Sql("WITH " + SalesReportFacts.SALES + " SELECT s.\"partnerId\", max(company_day(s.at)) AS last, count(*) AS n"
                + " FROM sale s WHERE company_between(s.at, ?, ?) GROUP BY 1", org(), org(), since == null ? EVER : since, NEVER))
                .forEach(r -> out.put(customer(r), new Visits(day(r, "last"), ((Number) r.get("n")).longValue())));
        return out;
    }

    /** By customer: the days from {@code from} to {@code to} at which each of {@code partnerIds} bought something. */
    public Map<String, Set<LocalDate>> days(Collection<String> partnerIds, LocalDate from, LocalDate to) {
        Map<String, Set<LocalDate>> out = new HashMap<>();
        read(daysOf(partnerIds, from, to)).forEach(r -> out.computeIfAbsent(customer(r), k -> new HashSet<>()).add(day(r,
                "day")));
        return out;
    }

    static Sql daysOf(Collection<String> partnerIds, LocalDate from, LocalDate to) {
        return new Sql("WITH " + SalesReportFacts.SALES + " SELECT DISTINCT s.\"partnerId\", company_day(s.at) AS day FROM sale s"
                + " WHERE company_between(s.at, ?, ?) AND s.\"partnerId\" = ANY(?::text[])", org(), org(), from,
                NEVER.equals(to) ? to : to.plusDays(1), partnerIds);
    }

    /**
     * By customer: net sales (after discounts and returns, without tax) in the company's currency from {@code since} on
     * ({@code null}: ever).
     */
    public Map<String, BigDecimal> spent(LocalDate since) {
        Map<String, BigDecimal> out = new HashMap<>();
        read(facts.plain(period(since), "SELECT f.\"partnerId\", sum(f.revenue)::text AS spent")
                .add(" AND f.\"partnerId\" IS NOT NULL GROUP BY 1")).forEach(r -> out.put(customer(r), SalesDb.dec(r.get(
                        "spent"))));
        return out;
    }

    /** Everybody who bought one of these products or categories from {@code since} on ({@code null}: ever). */
    public Set<String> buyersOf(List<String> productIds, List<String> categoryIds, LocalDate since) {
        Set<String> out = new HashSet<>();
        read(facts.plain(period(since), "SELECT DISTINCT f.\"partnerId\"").add(" AND f.type = 'sales_invoice' AND"
                + " f.\"partnerId\" IS NOT NULL AND (f.\"productId\" = ANY(?::text[]) OR f.\"categoryId\" = ANY(?::text[]))",
                productIds, categoryIds)).forEach(r -> out.add(customer(r)));
        return out;
    }

    private List<Map<String, Object>> read(Sql s) {
        return db.rowsInTime(s.toString(), s.params);
    }

    private static String customer(Map<String, Object> row) {
        return (String) row.get("partnerId");
    }

    private static LocalDate day(Map<String, Object> row, String column) {
        return SalesReportKit.asDate(row.get(column));
    }

    private static Filter period(LocalDate since) {
        return Filter.of(since == null ? EVER : since, BusinessZone.today());
    }

    /**
     * Rate converting the amount of deal {@code alias} to the company's currency: the official rate of the day it was won or
     * lost, today's while it is open. As in the pipeline reports of Sales.
     */
    public static String dealRate(String alias) {
        return SalesReportFacts.dealRate(alias, "COALESCE(company_day(%1$s.\"wonAt\"), company_day(%1$s.\"lostAt\"),"
                .formatted(alias) + " company_today())");
    }

    /** Code of the customer that stands for everybody who buys without a name; it is nobody to write to. */
    public static String walkInCode() {
        return SalesOrderService.WALK_IN_CODE;
    }
}
