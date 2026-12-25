package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesReportKit.AS_OF;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.CHANNEL;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.ITEM_TYPE;
import static com.inventoryerp.sales.application.SalesReportKit.NONE;
import static com.inventoryerp.sales.application.SalesReportKit.PAYMENT_MODE;
import static com.inventoryerp.sales.application.SalesReportKit.PERIOD;
import static com.inventoryerp.sales.application.SalesReportKit.PRODUCT;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.SEARCH;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Option;
import com.inventoryerp.sales.application.SalesReportKit.Param;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** A group of report-center reports (ADR-S057); every bean is picked up by {@link SalesReportingService}. */
interface SalesReportSet {

    /** Filters of the reports that read the sales fact ({@link SalesReportFacts}). */
    List<String> STD = List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, PRODUCT, CATEGORY,
            ITEM_TYPE, CHANNEL, PAYMENT_MODE, SEARCH);

    /** Filters of the reports that list the orders, quotations, deliveries or returns of a period. */
    List<String> DOC = List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, PRODUCT, CATEGORY,
            SEARCH);

    /** {@link #DOC} for the ones that are open now. */
    List<String> SNAPSHOT = without(DOC, PERIOD);

    /** Filters of the reports on invoices and till sales. */
    List<String> BILL = List.of(PERIOD, BRANCH, SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, PRODUCT, CATEGORY,
            CHANNEL, PAYMENT_MODE, SEARCH);

    /** {@link #BILL} for the ones that are open on a day. */
    List<String> OPEN_BILL = with(without(BILL, PERIOD), AS_OF);

    /** The controls that work the same in every report that offers them. */
    Map<String, Param> COMMON = common();

    List<Def> definitions();

    static Def def(String key, String category, String title, String description, List<String> filters,
            Function<Filter, Report> run) {
        return def(key, category, title, description, Permissions.SALES__REPORT_READ, filters, run);
    }

    static Def def(String key, String category, String title, String description, String permission,
            List<String> filters, Function<Filter, Report> run) {
        Map<String, Param> params = new LinkedHashMap<>();
        filters.stream().filter(COMMON::containsKey).forEach(f -> params.put(f, COMMON.get(f)));
        return new Def(key, category, title, description, permission, filters, params, run);
    }

    /** {@code base} plus {@code extra} filter keys. */
    static List<String> with(List<String> base, String... extra) {
        List<String> out = new ArrayList<>(base);
        out.addAll(List.of(extra));
        return List.copyOf(out);
    }

    /** {@code base} less {@code left} filter keys. */
    static List<String> without(List<String> base, String... left) {
        List<String> out = new ArrayList<>(base);
        out.removeAll(List.of(left));
        return List.copyOf(out);
    }

    private static Map<String, Param> common() {
        Map<String, Param> m = new LinkedHashMap<>();
        m.put(CHANNEL, new Param(null, null, choices(SalesReportFacts.CHANNELS), null));
        List<Option> modes = new ArrayList<>(choices(SalesReportFacts.PAYMENT_MODES));
        modes.add(new Option(NONE, "Not recorded"));
        m.put(PAYMENT_MODE, new Param(null, null, List.copyOf(modes), null));
        m.put(ITEM_TYPE, new Param(null, null, choices(SalesReportFacts.ITEM_TYPES), null));
        m.put("groupBy", new Param(null, Bucket.MONTH.id(), SalesReportKit.options("day|Day", "week|Week",
                "month|Month", "quarter|Quarter", "year|Year"), null));
        m.put("compare", new Param(null, "previous", SalesReportKit.options("previous|Previous period",
                "previous_year|Same period last year"), null));
        return Map.copyOf(m);
    }

    private static List<Option> choices(Map<String, String> names) {
        return names.entrySet().stream().map(e -> new Option(e.getKey(), e.getValue())).toList();
    }
}
