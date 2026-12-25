package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.pct;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Column;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Option;
import com.inventoryerp.sales.application.SalesReportKit.Param;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.web.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.WorkbookUtil;
import org.apache.poi.util.TempFile;
import org.apache.poi.util.TempFileCreationStrategy;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The sales report center (ADR-S057): the catalog of every sales report, running one with the shared filter,
 * exporting it (Excel / CSV; PDF and print are rendered by the web viewer), the executive dashboard and the filter
 * lookups. All reports are read-only and tenant-scoped through {@link SalesDb}.
 *
 * <p>The catalog says which filters a report has, with their choices and defaults, and a result says which were applied:
 * a client builds its controls from the first and shows the second, so no filter is offered that does nothing and none
 * applies unseen.
 */
@Service
public class SalesReportingService {

    /** Report categories in menu order: key, title, description. */
    static final String[][] CATEGORIES = {
        {"performance", "Sales Performance", "Summary, period sales, comparisons, targets, trends, branches,"
            + " salespeople and channels."},
        {"customers", "Customer Sales", "Customer sales, purchase history, top and inactive customers, growth,"
            + " frequency and preferences."},
        {"products", "Product & Item Sales", "Product and category sales, top, slow and non-moving items, trends"
            + " and quantities by unit."},
        {"orders", "Sales Orders", "Order register, open, pending, overdue and cancelled orders, backorders,"
            + " fulfilment and cycle time."},
        {"quotations", "Quotations & Pipeline", "Quotation register, conversion, follow-up, lost opportunities and"
            + " the CRM pipeline."},
        {"deliveries", "Delivery & Fulfilment", "Delivery register, pending and late deliveries, delivery notes,"
            + " vehicles, drivers and routes."},
        {"invoices", "Invoices & Billing", "Invoice register, paid / unpaid / overdue, aging, credit and cash sales,"
            + " tax and billing."},
        {"collections", "Collections & Payments", "Receipts, payment methods, balances, receivables, deposits,"
            + " allocations and refunds."},
        {"discounts", "Discounts & Returns", "Discounts by customer, product and salesperson, approvals, returns and"
            + " net sales."},
        {"team", "Salesperson & Team", "Performance, targets, ranking, acquisition, retention, quotations,"
            + " collections, commission and activity."},
        {"profitability", "Profitability", "Gross profit by product, customer, branch and salesperson, margins,"
            + " cost, discount and return impact."},
        {"forecasting", "Forecasting & Planning", "Forecast, projection, targets, growth, demand, seasonality and"
            + " budget vs actual."},
        {"reconciliation", "Ledger Reconciliation", "Sales reports against the general ledger: revenue, POS, output"
            + " VAT, receipts, cost of sales and billing to recognised revenue."}};

    /** Filters of the overview; it is described like a report and is not one. */
    private static final Def OVERVIEW = SalesReportSet.def("overview", "overview", "Sales overview", "", List.of(
            SalesReportKit.PERIOD, SalesReportKit.BRANCH, SalesReportKit.SALESPERSON, SalesReportKit.TEAM,
            SalesReportKit.CUSTOMER, SalesReportKit.CUSTOMER_CATEGORY, SalesReportKit.PRODUCT, SalesReportKit.CATEGORY,
            SalesReportKit.ITEM_TYPE, SalesReportKit.CHANNEL, SalesReportKit.PAYMENT_MODE), f -> new Report());

    /** Controls a report cannot run without a value for. */
    private static final Set<String> NEED_DEFAULT = Set.of("limit", "days", "threshold", "measure", "dimension");

    private final Map<String, Def> defs = new LinkedHashMap<>();
    private final SalesReportFacts facts;
    private final SalesDocumentReports documents;
    private final SalesPlanningReports planning;
    private final SalesDb db;
    private final SalesAccess access;

    public SalesReportingService(List<SalesReportSet> sets, SalesReportFacts facts, SalesDocumentReports documents,
            SalesPlanningReports planning, SalesDb db, SalesAccess access) {
        this.facts = facts;
        this.documents = documents;
        this.planning = planning;
        this.db = db;
        this.access = access;
        for (SalesReportSet s : sets) {
            for (Def d : s.definitions()) {
                if (defs.put(d.key(), d) != null) {
                    throw new IllegalStateException("Duplicate sales report key " + d.key());
                }
                for (String f : d.filters()) {
                    if (NEED_DEFAULT.contains(f) && d.param(f).fallback() == null
                            || SalesReportKit.STATUS.equals(f) && d.param(f).options().isEmpty()) {
                        throw new IllegalStateException("Sales report " + d.key() + " says nothing about its filter " + f);
                    }
                }
            }
        }
    }

    /** Every report the caller may run, grouped by category, with the filters of each and of the overview. */
    @Transactional(readOnly = true)
    public Map<String, Object> catalog() {
        List<Map<String, Object>> cats = new ArrayList<>();
        int count = 0;
        for (String[] c : CATEGORIES) {
            List<Map<String, Object>> reports = defs.values().stream()
                    .filter(d -> d.category().equals(c[0]) && allowed(d)).map(d -> visible(d).describe()).toList();
            count += reports.size();
            cats.add(Obj.of("key", c[0], "title", c[1], "description", c[2], "reports", reports));
        }
        return Obj.of("categories", cats, "count", count, "overview", OVERVIEW.describe());
    }

    /** {@code d} without the choices that show cost to somebody who may not see it. */
    private Def visible(Def d) {
        if (!d.offers("measure") || access.canSeeCost()) {
            return d;
        }
        Param m = d.param("measure");
        return d.set("measure", new Param(m.label(), m.fallback(), m.options().stream()
                .filter(o -> !SalesAccess.isCostField(o.id())).toList(), m.max()));
    }

    private boolean allowed(Def d) {
        if (SalesRevenueReports.PROFIT.equals(d.category()) && !access.canSeeCost()) {
            return false;
        }
        if (!d.offers(SalesReportKit.BRANCH) && access.scope().restricted()) {
            return false;
        }
        return Permissions.SALES__REPORT_READ.equals(d.permission()) || TenantContext.has(d.permission());
    }

    /** The filter report {@code d} runs with, narrowed to the caller's branches. */
    private Filter scoped(Def d, Map<String, String> params) {
        Filter f = Filter.parse(params).forReport(d);
        if (f.measure() != null && SalesAccess.isCostField(f.measure())) {
            access.assertCost();
        }
        var s = access.scope();
        return s.restricted() ? f.inScope(s.branchIds()) : f;
    }

    private Report guarded(Report r) {
        return (access.canSeeCost() ? r : r.stripCost()).finish();
    }

    Def def(String key) {
        Def d = defs.get(key);
        if (d == null) {
            throw ApiException.notFound("Sales report not found: " + key);
        }
        if (!allowed(d)) {
            throw ApiException.forbidden("You do not have permission to run this report");
        }
        return d;
    }

    /** Runs report {@code key} with the shared filter in {@code params}. */
    @Transactional(readOnly = true)
    public Map<String, Object> run(String key, Map<String, String> params) {
        Def d = def(key);
        Filter f = scoped(d, params);
        db.forReports();
        Map<String, Object> out = guarded(d.run().apply(f)).toMap(d, f);
        out.put("applied", facts.applied(d, f, access.scope().restricted()));
        return out;
    }

    /** Report keys (tests and tooling). */
    public List<String> keys() {
        return List.copyOf(defs.keySet());
    }

    // ------------------------------------------------------------------ export

    /** Rendered export. */
    public record Export(String filename, String contentType, byte[] content) {}

    @Transactional(readOnly = true)
    public Export export(String key, Map<String, String> params) {
        Map<String, String> p = new LinkedHashMap<>(params == null ? Map.of() : params);
        String format = p.remove("format");
        format = format == null ? "xlsx" : format;
        if (!Set.of("xlsx", "csv").contains(format)) {
            throw ApiException.badRequest("format must be one of: xlsx, csv");
        }
        Def d = def(key);
        Filter f = scoped(d, p).forFile();
        db.forReports();
        Report r = guarded(d.run().apply(f));
        List<String> head = head(d, f, r);
        String base = key + "_" + (d.offers(SalesReportKit.PERIOD) ? f.from() + "_" + f.to() : f.asOf());
        return "csv".equals(format) ? new Export(base + ".csv", "text/csv", csv(d, head, r)) : new Export(base + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx(d, head, r));
    }

    /** The lines under the title of a file: what it covers, so that a file on its own can still be trusted. */
    private List<String> head(Def d, Filter f, Report r) {
        List<String> out = new ArrayList<>();
        out.add(d.offers(SalesReportKit.PERIOD) ? "Period " + f.from() + " – " + f.to() : "As of " + f.asOf());
        for (Map<String, Object> a : facts.applied(d, f, access.scope().restricted())) {
            out.add(a.get("label") + ": " + String.join(", ", ((List<?>) a.get("values")).stream()
                    .map(v -> String.valueOf(((Map<?, ?>) v).get("name"))).toList()));
        }
        if (r.compared != null) {
            out.add("Compared with " + r.compared.get("from") + " – " + r.compared.get("to"));
        }
        if (r.cutNote() != null) {
            out.add(r.cutNote());
        }
        return out;
    }

    /** A value as a file shows it: plain digits (never 4.2E7), and "not set" in the words of the screen. */
    private static String text(Object v) {
        return v == null ? "" : v instanceof Double n ? BigDecimal.valueOf(n).stripTrailingZeros().toPlainString()
                : SalesReportKit.heading(v.toString());
    }

    static byte[] csv(Def d, List<String> head, Report r) {
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append(field(d.title())).append('\n');
        head.forEach(h -> sb.append(field(h)).append('\n'));
        sb.append('\n');
        List<Column> cols = r.columns;
        sb.append(String.join(",", cols.stream().map(c -> field(c.label())).toList())).append('\n');
        for (Map<String, Object> row : r.rows) {
            sb.append(String.join(",", cols.stream().map(c -> field(text(row.get(c.key())))).toList())).append('\n');
        }
        if (!r.totals.isEmpty()) {
            sb.append(String.join(",", cols.stream().map(c -> field(text(r.totals.get(c.key())))).toList()))
                    .append('\n');
        }
        r.notes.forEach(n -> sb.append('\n').append(field(n)));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String field(String s) {
        String v = s == null ? "" : s;
        if (!v.isEmpty() && "=+-@".indexOf(v.charAt(0)) >= 0 && !v.matches("-?[0-9.]+")) {
            v = "'" + v;
        }
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    static {
        // The library keeps its temporary files in one folder for the whole machine, /tmp/poifiles. If another user of
        // the machine made it, this program cannot write there and no export works: each file gets a place of its own.
        TempFile.setTempFileCreationStrategy(new TempFileCreationStrategy() {
            @Override
            public File createTempFile(String prefix, String suffix) throws IOException {
                return Files.createTempFile(prefix, suffix).toFile();
            }

            @Override
            public File createTempDirectory(String prefix) throws IOException {
                return Files.createTempDirectory(prefix).toFile();
            }
        });
    }

    static byte[] xlsx(Def d, List<String> head, Report r) {
        // rows are written out as they come: a file holds up to 20,000 of them
        try (SXSSFWorkbook wb = new SXSSFWorkbook(200); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sh = wb.createSheet(WorkbookUtil.createSafeSheetName(d.title()));
            Font bold = wb.createFont();
            bold.setBold(true);
            CellStyle headStyle = wb.createCellStyle();
            headStyle.setFont(bold);
            CellStyle moneyStyle = wb.createCellStyle();
            moneyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));
            CellStyle qtyStyle = wb.createCellStyle();
            qtyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.###"));
            CellStyle dayStyle = wb.createCellStyle();
            dayStyle.setDataFormat(wb.createDataFormat().getFormat("yyyy-mm-dd"));
            dayStyle.setAlignment(HorizontalAlignment.LEFT);
            CellStyle totalMoney = wb.createCellStyle();
            totalMoney.cloneStyleFrom(moneyStyle);
            totalMoney.setFont(bold);
            int rn = 0;
            Row t = sh.createRow(rn++);
            t.createCell(0).setCellValue(d.title());
            t.getCell(0).setCellStyle(headStyle);
            for (String line : head) {
                sh.createRow(rn++).createCell(0).setCellValue(line);
            }
            for (SalesReportKit.Kpi k : r.kpis) {
                Row kr = sh.createRow(rn++);
                kr.createCell(0).setCellValue(k.label());
                put(kr.createCell(1), k.value(), k.type(), moneyStyle, qtyStyle, dayStyle);
            }
            rn++;
            Row h = sh.createRow(rn++);
            for (int i = 0; i < r.columns.size(); i++) {
                Cell c = h.createCell(i);
                c.setCellValue(r.columns.get(i).label());
                c.setCellStyle(headStyle);
            }
            for (Map<String, Object> row : r.rows) {
                Row x = sh.createRow(rn++);
                for (int i = 0; i < r.columns.size(); i++) {
                    Column c = r.columns.get(i);
                    put(x.createCell(i), row.get(c.key()), "auto".equals(c.type()) ? text(row.get("type")) : c.type(),
                            moneyStyle, qtyStyle, dayStyle);
                }
            }
            if (!r.totals.isEmpty()) {
                Row x = sh.createRow(rn++);
                for (int i = 0; i < r.columns.size(); i++) {
                    Column c = r.columns.get(i);
                    Object v = r.totals.get(c.key());
                    put(x.createCell(i), v, c.type(), totalMoney, totalMoney, dayStyle);
                    if (!(v instanceof Number)) {
                        x.getCell(i).setCellStyle(headStyle);
                    }
                }
            }
            for (String n : r.notes) {
                sh.createRow(++rn).createCell(0).setCellValue(n);
            }
            for (int i = 0; i < r.columns.size(); i++) {
                sh.setColumnWidth(i, width(r, r.columns.get(i)) * 256);
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Characters a column needs: its heading and its longest value (of the first rows, a file may hold 20,000). */
    private static int width(Report r, Column c) {
        int most = c.label().length() + 2;
        for (Map<String, Object> row : r.rows.subList(0, Math.min(r.rows.size(), 500))) {
            Object v = row.get(c.key());
            most = Math.max(most, (v instanceof Number n ? String.format("%,.2f", n.doubleValue()) : text(v)).length() + 1);
        }
        Object total = r.totals.get(c.key());
        most = Math.max(most, (total instanceof Number n ? String.format("%,.2f", n.doubleValue()) : text(total)).length() + 2);
        return Math.min(50, Math.max(10, most));
    }

    private static void put(Cell cell, Object v, String type, CellStyle money, CellStyle qty, CellStyle day) {
        if (v == null) {
            cell.setBlank();
        } else if (v instanceof Number n && !"text".equals(type)) {
            cell.setCellValue(n.doubleValue());
            if ("money".equals(type)) {
                cell.setCellStyle(money);
            } else if ("qty".equals(type) || "number".equals(type)) {
                cell.setCellStyle(qty);
            }
        } else if ("date".equals(type) && v.toString().matches("\\d{4}-\\d{2}-\\d{2}")) {
            cell.setCellValue(LocalDate.parse(v.toString()));
            cell.setCellStyle(day);
        } else {
            cell.setCellValue(text(v));
        }
    }

    // ------------------------------------------------------------------ dashboard

    /**
     * Executive sales overview for the filter period (default: year to date). Every figure follows the filter; the ones
     * marked {@code now} are what is open today, whatever the period. {@code ignores} names the filters a figure has no
     * use for (an order has no payment mode), so that the page can say so.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> dashboard(Map<String, String> params) {
        Filter f = scoped(OVERVIEW, params);
        db.forReports();
        Bucket bucket = f.trend();
        Dim trendDim = Dim.valueOf(bucket.name());
        Map<Dim, List<Map<String, Object>>> sold = facts.aggregateEach(f, Dim.CUSTOMER, Dim.PRODUCT, Dim.SALESPERSON,
                Dim.BRANCH, Dim.CATEGORY, Dim.CHANNEL, trendDim);
        Map<String, Object> cur = sold.get(null).getFirst();
        Map<String, Object> prev = facts.totals(f.previous());
        BigDecimal rev = dec(cur.get("revenue"));
        BigDecimal prevRev = dec(prev.get("revenue"));
        Map<String, Object> ar = SalesBills.receivable(db, f);
        Map<String, Object> orders = documents.orderFigures(f);
        Map<String, Object> quotes = documents.quoteFigures(f);
        BigDecimal target = planning.overviewTarget(f);
        List<Map<String, Object>> kpis = new ArrayList<>(List.of(
                kpi("revenue", "Net sales", cur.get("revenue"), "money", pct(rev.subtract(prevRev), prevRev.abs()),
                        "monthly-sales"),
                kpi("margin", "Gross profit", cur.get("margin"), "money", cur.get("marginPercent"), "gross-profit"),
                now(kpi("outstanding", "Outstanding", ar.get("outstanding"), "money", null, "outstanding-invoices"), f,
                        SalesBills.SCOPE::knows),
                now(kpi("overdue", "Overdue invoices", ar.get("overdue"), "money", ar.get("overdueCount"),
                        "overdue-invoices"), f, SalesBills.SCOPE::knows),
                limited(kpi("orders", "Sales orders", orders.get("period"), "count", null, "order-register"), f,
                        SalesDocumentReports.ORDER_SCOPE::knows),
                kpi("aov", "Average order value", cur.get("aov"), "money", null, "sales-summary"),
                now(kpi("quotations", "Pending quotations", quotes.get("count"), "count", quotes.get("value"),
                        "pending-quotations"), f, SalesDocumentReports.QUOTE_SCOPE::knows),
                now(kpi("toDeliver", "Awaiting delivery", orders.get("toDeliver"), "count", orders.get("toDeliverValue"),
                        "pending-deliveries"), f, SalesDocumentReports.ORDER_SCOPE::knows),
                now(kpi("pendingOrders", "Pending orders", orders.get("pending"), "count", null, "pending-orders"), f,
                        SalesDocumentReports.ORDER_SCOPE::knows),
                kpi("target", "Target achievement", target == null || target.signum() == 0 ? null : pct(rev, target),
                        "percent", target == null ? null : money(target), "target-vs-actual")));
        if (!access.canSeeCost()) {
            kpis.removeIf(k -> SalesAccess.isCostField(String.valueOf(k.get("key"))));
        }
        LocalDate trendFrom = f.to().withDayOfMonth(1).minusMonths(11);
        Map<String, Object> out = Obj.of("from", f.from(), "to", f.to(), "previousFrom", f.previous().from(), "previousTo",
                f.previous().to(), "applied", facts.applied(OVERVIEW, f, access.scope().restricted()), "kpis", kpis);
        out.put("trend", points(SalesReportFacts.fill(facts.aggregate(f.withPeriod(trendFrom, f.to()), Dim.MONTH),
                Bucket.MONTH, trendFrom, f.to())));
        out.put("periodTrend", Obj.of("bucket", bucket.id(), "points", points(SalesReportFacts.fill(sold.get(trendDim),
                bucket, f.from(), f.to()))));
        out.put("topCustomers", top(sold, Dim.CUSTOMER, 5));
        out.put("topProducts", top(sold, Dim.PRODUCT, 5));
        out.put("topSalespeople", top(sold, Dim.SALESPERSON, 5));
        out.put("byBranch", top(sold, Dim.BRANCH, 10));
        out.put("byCategory", top(sold, Dim.CATEGORY, 8));
        out.put("byChannel", top(sold, Dim.CHANNEL, 12));
        out.put("generatedAt", java.time.Instant.now());
        return out;
    }

    private List<Map<String, Object>> points(List<Map<String, Object>> rows) {
        boolean cost = access.canSeeCost();
        return rows.stream().map(r -> {
            Map<String, Object> m = Obj.of("label", r.get("label"), "revenue", r.get("revenue"), "discount",
                    r.get("discount"));
            if (cost) {
                m.put("margin", r.get("margin"));
            }
            return m;
        }).toList();
    }

    private static Map<String, Object> kpi(String key, String label, Object value, String type, Object sub,
            String report) {
        return Obj.of("key", key, "label", label, "value", value, "type", type, "sub", sub, "report", report);
    }

    /** Marks a figure of today, whatever the period. */
    private static Map<String, Object> now(Map<String, Object> kpi, Filter f, java.util.function.Predicate<String> knows) {
        kpi.put("now", true);
        return limited(kpi, f, knows);
    }

    /** Names the chosen filters that mean nothing for this figure. */
    private static Map<String, Object> limited(Map<String, Object> kpi, Filter f,
            java.util.function.Predicate<String> knows) {
        List<String> ignored = f.picks().keySet().stream().filter(k -> !knows.test(k)).toList();
        if (!ignored.isEmpty()) {
            kpi.put("ignores", ignored);
        }
        return kpi;
    }

    private List<Map<String, Object>> top(Map<Dim, List<Map<String, Object>>> sold, Dim dim, int n) {
        boolean cost = access.canSeeCost();
        List<Map<String, Object>> rows = sold.get(dim);
        rows.sort(SalesReportKit.byDesc("revenue"));
        return rows.stream().limit(n).map(r -> {
            Map<String, Object> m = Obj.of("id", r.get("k0"), "label", r.get("label"), "revenue", r.get("revenue"),
                    "quantity", r.get("baseQty"));
            if (cost) {
                m.put("margin", r.get("margin"));
            }
            SalesReportFacts.drillFor(m, dim, r.get("k0") == null ? null : r.get("k0").toString());
            return m;
        }).toList();
    }

    // ------------------------------------------------------------------ lookups

    /** Customers and products are too many for one list: the first ones, and the rest by search. */
    private static final int LOOKUP_ROWS = 200;

    private static final int SEARCH_ROWS = 50;

    /** Options for the filter controls. */
    @Transactional(readOnly = true)
    public Map<String, Object> lookups() {
        List<Map<String, Object>> customers = customers(null, LOOKUP_ROWS + 1);
        List<Map<String, Object>> products = products(null, LOOKUP_ROWS + 1);
        return Obj.of("branches", branches(), "salespeople", salespeople(), "teams", db.rows("SELECT id, name || CASE WHEN"
                        + " \"isActive\" THEN '' ELSE ' (inactive)' END AS name FROM \"CrmTeam\" WHERE \"organizationId\" = ?"
                        + " ORDER BY \"isActive\" DESC, name", org()),
                "customers", SalesReportKit.top(customers, LOOKUP_ROWS), "products", SalesReportKit.top(products,
                        LOOKUP_ROWS), "categories", categories(), "customerCategories", db.rows("SELECT id, name FROM"
                        + " \"PartnerCategory\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY name", org()),
                "channels", options(SalesReportFacts.CHANNELS), "paymentModes", options(SalesReportFacts.PAYMENT_MODES),
                "itemTypes", options(SalesReportFacts.ITEM_TYPES), "more", Stream.of(
                        customers.size() > LOOKUP_ROWS ? "customers" : null, products.size() > LOOKUP_ROWS ? "products" : null)
                        .filter(x -> x != null).toList());
    }

    /** Customers or products whose name or code holds every word of {@code search}. */
    @Transactional(readOnly = true)
    public Map<String, Object> search(String kind, String search) {
        List<Map<String, Object>> rows = switch (kind == null ? "" : kind) {
            case "customers" -> customers(search, SEARCH_ROWS + 1);
            case "products" -> products(search, SEARCH_ROWS + 1);
            default -> throw ApiException.badRequest("kind must be one of: customers, products");
        };
        return Obj.of("items", SalesReportKit.top(rows, SEARCH_ROWS), "more", rows.size() > SEARCH_ROWS);
    }

    private static String words(String search) {
        String s = search == null ? "" : search.trim().replaceAll("\\s+", " ");
        return s.isEmpty() ? null : s.substring(0, Math.min(100, s.length()));
    }

    private List<Map<String, Object>> customers(String search, int limit) {
        Sql s = new Sql("SELECT p.id, p.name FROM \"Partner\" p WHERE p.\"organizationId\" = ? AND p.\"isCustomer\" AND"
                + " p.\"deletedAt\" IS NULL", org()).search(words(search), List.of("p.name", "p.code", "p.phone"))
                .add(" ORDER BY p.name, p.id LIMIT ?", limit);
        return db.rows(s.toString(), s.params);
    }

    /** Products, and the items of the till's menu. */
    private List<Map<String, Object>> products(String search, int limit) {
        Sql s = new Sql("SELECT x.id, x.name FROM (SELECT id, COALESCE(NULLIF(code, '') || ' · ', '') || name AS name, name"
                + " AS label FROM \"Product\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL UNION ALL SELECT id,"
                + " COALESCE(NULLIF(code, '') || ' · ', '') || name || ' (menu)', name FROM \"MenuItem\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL) x WHERE 1 = 1", org(), org())
                .search(words(search), List.of("x.name")).add(" ORDER BY x.label, x.id LIMIT ?", limit);
        return db.rows(s.toString(), s.params);
    }

    private List<Map<String, Object>> branches() {
        List<Object> p = new ArrayList<>(List.of(org()));
        String scope = access.branchClause("id", p);
        return db.rows("SELECT id, name FROM \"Branch\" WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL" + scope
                + " ORDER BY name", p);
    }

    /** The people who sell: every active user, and whoever left or has no login but is named on a sale. */
    private List<Map<String, Object>> salespeople() {
        String o = org();
        return db.rows("WITH used AS (SELECT \"salespersonId\" AS id FROM \"Document\" WHERE \"organizationId\" = ? UNION"
                + " SELECT \"ownerId\" FROM \"SalesOrder\" WHERE \"organizationId\" = ? UNION SELECT \"waiterId\" FROM"
                + " \"Invoice\" WHERE \"organizationId\" = ?) SELECT id, name || CASE WHEN active THEN '' ELSE ' (inactive)'"
                + " END AS name FROM (SELECT id, trim(\"firstName\" || ' ' || COALESCE(\"lastName\", '')) AS name,"
                + " \"isActive\" AND \"deletedAt\" IS NULL AS active, true AS login FROM \"User\" WHERE \"organizationId\" = ?"
                + " UNION ALL SELECT id, trim(\"firstName\" || ' ' || COALESCE(\"lastName\", '')), \"isActive\" AND"
                + " \"deletedAt\" IS NULL, false FROM \"HrEmployee\" WHERE \"organizationId\" = ?) x WHERE x.active AND"
                + " x.login OR x.id IN (SELECT id FROM used WHERE id IS NOT NULL) ORDER BY x.active DESC, x.name", o, o, o,
                o, o);
    }

    /** Product categories, and those of the till's menu. */
    private List<Map<String, Object>> categories() {
        return db.rows("SELECT id, name FROM (SELECT id, name, 0 AS menu FROM \"ProductCategory\" WHERE \"organizationId\" ="
                + " ? AND \"deletedAt\" IS NULL UNION ALL SELECT id, name || ' (menu)', 1 FROM \"MenuCategory\" WHERE"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL) x ORDER BY menu, name", org(), org());
    }

    private static List<Option> options(Map<String, String> names) {
        return names.entrySet().stream().map(e -> new Option(e.getKey(), e.getValue())).toList();
    }
}
