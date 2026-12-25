package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.AS_OF;
import static com.inventoryerp.sales.application.SalesReportKit.BRANCH;
import static com.inventoryerp.sales.application.SalesReportKit.CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.CHANNEL;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER;
import static com.inventoryerp.sales.application.SalesReportKit.CUSTOMER_CATEGORY;
import static com.inventoryerp.sales.application.SalesReportKit.ITEM_TYPE;
import static com.inventoryerp.sales.application.SalesReportKit.PAYMENT_MODE;
import static com.inventoryerp.sales.application.SalesReportKit.PERIOD;
import static com.inventoryerp.sales.application.SalesReportKit.PRODUCT;
import static com.inventoryerp.sales.application.SalesReportKit.SALESPERSON;
import static com.inventoryerp.sales.application.SalesReportKit.SEARCH;
import static com.inventoryerp.sales.application.SalesReportKit.STATUS;
import static com.inventoryerp.sales.application.SalesReportKit.TEAM;
import static com.inventoryerp.sales.application.SalesReportKit.bar;
import static com.inventoryerp.sales.application.SalesReportKit.drill;
import static com.inventoryerp.sales.application.SalesReportKit.line;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.num;
import static com.inventoryerp.sales.application.SalesReportKit.pct;
import static com.inventoryerp.sales.application.SalesReportKit.route;
import static com.inventoryerp.sales.application.SalesReportKit.table;
import static com.inventoryerp.sales.application.SalesReportSet.DOC;
import static com.inventoryerp.sales.application.SalesReportSet.SNAPSHOT;
import static com.inventoryerp.sales.application.SalesReportSet.def;
import static com.inventoryerp.sales.application.SalesReportSet.with;

import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportFacts.Dim;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Listing;
import com.inventoryerp.sales.application.SalesReportKit.Param;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Document reports of the report center (ADR-S057): sales orders, order lines, quotations, the CRM pipeline, deliveries
 * (fleet loads of customer delivery orders) and the customer views that read documents rather than revenue (purchase
 * history, new and inactive customers, open orders, non-moving products). Values of orders, quotations and deals in a
 * foreign currency are converted as {@link SalesReportFacts#offerRate} says.
 */
@Component
@Order(2)
class SalesDocumentReports implements SalesReportSet {

    static final String ORD = "orders";
    static final String QUO = "quotations";
    static final String DEL = "deliveries";
    static final String CUST = SalesRevenueReports.CUST;
    static final String PROD = SalesRevenueReports.PROD;
    static final String TEAMS = SalesRevenueReports.TEAMS;

    // ------------------------------------------------------------------ orders: rows and filters

    /** An order belongs to the day it was confirmed, a draft to the day it was made. */
    private static final String ORDER_AT = "COALESCE(o.\"confirmedAt\", o.\"createdAt\")";

    private static final String ORDER_RATE = SalesReportFacts.offerRate("o", "company_day(" + ORDER_AT + ")");

    private static final String STAGE = SalesOrderService.STAGE_SQL.formatted("o");

    /** What of order line {@code l} the customer still waits for; nothing of a cancelled order {@code o}. */
    private static final String REMAINING = "CASE WHEN o.status = 'cancelled' THEN 0 ELSE GREATEST(l.quantity"
            + " - l.\"qtyCancelled\" - l.\"qtyDelivered\" + l.\"qtyRedeliver\", 0) END";

    /** Value of {@link #REMAINING} on a confirmed order, tax included like the order's own value. */
    private static final String OPEN_VALUE = "CASE WHEN o.status = 'confirmed' AND l.quantity > 0 THEN l.\"lineTotal\" * "
            + REMAINING + " / l.quantity ELSE 0 END";

    /** The lines {@code l} of an order {@code o} with their products {@code p}, as {@link SalesOrderService#BILLABLE} asks. */
    private static final String BILLED_LINES = "\"SalesOrderLine\" l LEFT JOIN \"Product\" p ON p.id = l.\"productId\"";

    /** What of an order line can be invoiced now: billable, and on no posted invoice yet. */
    private static final String TO_INVOICE_QTY = "GREATEST(" + SalesOrderService.BILLABLE
            + " - l.\"qtyInvoiced\" + l.\"qtyCredited\", 0)";

    /** Value of {@link #TO_INVOICE_QTY} on a confirmed order, tax included like the order's own value. */
    private static final String TO_INVOICE_VALUE = "CASE WHEN o.status = 'confirmed' AND l.quantity > 0 THEN l.\"lineTotal\" * "
            + TO_INVOICE_QTY + " / l.quantity ELSE 0 END";

    /** Quantities of an order add up in each product's base unit. */
    private static final String ORDERS = """
            SELECT o.id, o.number, o.status, {stage} AS stage, o."saleType",
                   CASE WHEN o."saleType" = 'direct' THEN 'Direct sale' ELSE 'Sales order' END AS kind,
                   company_day({at}) AS date, company_day(o."cancelledAt") AS "cancelledOn", o."deliveryStatus",
                   o."invoiceStatus", o."partnerId", p.name AS customer, {seller} AS salesperson,
                   (SELECT b.name FROM "Branch" b WHERE b.id = o."branchId") AS branch,
                   COALESCE(o."commitmentDate", o."requestedDate") AS "dueDate", NULLIF(trim(o."cancelReason"), '')
                        AS "cancelReason", array_to_string(o."approvalReasons", ', ') AS "approvalReasons",
                   o."maxDiscountPercent", round(o.total * fx.rate, 6) AS total, ol.ordered, ol.delivered, ol.dispatched,
                   ol.cancelled, ol.remaining, ol."toDispatch", round(ol."openValue" * fx.rate, 6) AS "openValue",
                   round(ol."toInvoice" * fx.rate, 6) AS "toInvoice"
              FROM "SalesOrder" o
              LEFT JOIN "Partner" p ON p.id = o."partnerId"
             CROSS JOIN LATERAL (SELECT {rate} AS rate) fx
             CROSS JOIN LATERAL (
                   SELECT COALESCE(sum(l.quantity * u.f), 0) AS ordered, COALESCE(sum(l."qtyDelivered" * u.f), 0) AS delivered,
                          COALESCE(sum(l."qtyDispatched" * u.f), 0) AS dispatched,
                          COALESCE(sum(l."qtyCancelled" * u.f), 0) AS cancelled,
                          COALESCE(sum({remaining} * u.f), 0) AS remaining,
                          COALESCE(sum(CASE WHEN o.status = 'cancelled' THEN 0 ELSE GREATEST(l.quantity - l."qtyCancelled"
                               - l."qtyDispatched" + l."qtyRedeliver", 0) END * u.f), 0) AS "toDispatch",
                          COALESCE(sum({openValue}), 0) AS "openValue", COALESCE(sum({toInvoice}), 0) AS "toInvoice"
                     FROM {lines} CROSS JOIN LATERAL (SELECT COALESCE(l."uomFactor", 1) AS f) u
                    WHERE l."orderId" = o.id) ol
             WHERE o."organizationId" = ? AND o."deletedAt" IS NULL""".replace("{stage}", STAGE).replace("{at}", ORDER_AT)
            .replace("{rate}", ORDER_RATE).replace("{seller}", SalesReportFacts.personName("o.\"ownerId\""))
            .replace("{remaining}", REMAINING).replace("{openValue}", OPEN_VALUE).replace("{toInvoice}", TO_INVOICE_VALUE)
            .replace("{lines}", BILLED_LINES);

    /** An order or quotation {@code %1$s} that holds a line for which the condition on {@code x} is true. */
    private static String holds(String table, String key, String owner, String join, String column) {
        return "EXISTS (SELECT 1 FROM \"" + table + "\" x" + join + " WHERE x.\"" + key + "\" = " + owner + ".id AND {" + column
                + "})";
    }

    private static final String TO_PRODUCT = " JOIN \"Product\" xp ON xp.id = x.\"productId\"";

    /** An order or a quotation sells products, or a charge without one. */
    private static final String LINE_TYPE = "CASE WHEN x.\"productId\" IS NULL THEN 'charge' ELSE 'product' END";

    private static String products(String table, String key, String owner) {
        return "(SELECT string_agg(concat_ws(' ', xp.code, xp.name, x.description), ' ') FROM \"" + table + "\" x LEFT JOIN"
                + " \"Product\" xp ON xp.id = x.\"productId\" WHERE x.\"" + key + "\" = " + owner + ".id)";
    }

    /** What the shared filter means on an order {@code o}; its status is the stage it is shown at. */
    static final Scope ORDER_SCOPE = new Scope(ORDER_AT).by(BRANCH, "o.\"branchId\"").by(SALESPERSON, "o.\"ownerId\"")
            .by(TEAM, "o.\"teamId\"").by(CUSTOMER, "o.\"partnerId\"").by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .by(PRODUCT, holds("SalesOrderLine", "orderId", "o", "", "x.\"productId\""))
            .by(CATEGORY, holds("SalesOrderLine", "orderId", "o", TO_PRODUCT, "xp.\"categoryId\""))
            .by(ITEM_TYPE, holds("SalesOrderLine", "orderId", "o", "", LINE_TYPE))
            .by(CHANNEL, "CASE WHEN o.\"saleType\" = 'direct' THEN 'direct_sale' ELSE 'order' END")
            .by(PAYMENT_MODE, "o.\"paymentMode\"")
            .by(STATUS, STAGE)
            .search("concat_ws(' ', o.number, o.\"customerRef\", p.name, p.code)",
                    products("SalesOrderLine", "orderId", "o"), SalesReportFacts.personName("o.\"ownerId\""));

    /** The lines {@code l} of orders, in the unit each was sold in; {@code f} converts to the product's base unit. */
    private static final String ORDER_LINES = """
            SELECT l.id, o.id AS "orderId", o."saleType", o.number, company_day({at}) AS date, o.status, {stage} AS stage,
                   p.name AS customer, COALESCE(l."productId", 'charge:other') AS item,
                   COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, l.description) AS product,
                   (SELECT COALESCE(um.symbol, um.name) FROM "UnitOfMeasure" um WHERE um.id = l."uomId") AS unit,
                   l."sortOrder", l.quantity, l."qtyCancelled", l."qtyReserved", l."qtyLoaded", l."qtyDispatched",
                   l."qtyDelivered", l."qtyReceived", l."qtyAccepted", l."qtyInvoiced" - l."qtyCredited" AS invoiced,
                   {remaining} AS remaining, l."qtyDispatched" - l."qtyReceived" AS variance,
                   COALESCE(l."uomFactor", 1) AS f, COALESCE(l."promisedDate", o."commitmentDate", o."requestedDate")
                        AS "promisedDate", round({openValue} * {rate}, 6) AS "openValue"
              FROM "SalesOrderLine" l JOIN "SalesOrder" o ON o.id = l."orderId"
              LEFT JOIN "Partner" p ON p.id = o."partnerId"
              LEFT JOIN "Product" pr ON pr.id = l."productId"
             WHERE o."organizationId" = ? AND o."deletedAt" IS NULL""".replace("{at}", ORDER_AT).replace("{stage}", STAGE)
            .replace("{remaining}", REMAINING).replace("{openValue}", OPEN_VALUE).replace("{rate}", ORDER_RATE);

    private static final Scope LINE_SCOPE = new Scope(ORDER_AT).by(BRANCH, "o.\"branchId\"")
            .by(SALESPERSON, "o.\"ownerId\"").by(TEAM, "o.\"teamId\"").by(CUSTOMER, "o.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"").by(PRODUCT, "l.\"productId\"").by(CATEGORY, "pr.\"categoryId\"")
            .by(CHANNEL, ORDER_SCOPE.columns.get(CHANNEL)).by(PAYMENT_MODE, "o.\"paymentMode\"")
            .search("concat_ws(' ', o.number, o.\"customerRef\", p.name, p.code, pr.code, pr.name, l.description)",
                    SalesReportFacts.personName("o.\"ownerId\""));

    // ------------------------------------------------------------------ quotations: rows and filters

    private static final String QUOTES = """
            SELECT q.id, q.number, q."issueDate" AS date, q."validUntil", q.status, q."partnerId", p.name AS customer,
                   q."ownerId", {seller} AS salesperson, q."branchId", (SELECT b.name FROM "Branch" b WHERE b.id =
                   q."branchId") AS branch, q."teamId", round(q.subtotal * fx.rate, 6) AS subtotal,
                   round(q.total * fx.rate, 6) AS total, q."rejectionReason", q."convertedId", q."convertedNumber",
                   company_day(q."sentAt") AS "sentOn", company_day(q."convertedAt") AS "convertedOn",
                   co.id AS "orderId", co."saleType", co.status AS "orderStatus", round(co.total * co.rate, 6) AS "orderTotal"
              FROM "SalesQuotation" q
              LEFT JOIN "Partner" p ON p.id = q."partnerId"
             CROSS JOIN LATERAL (SELECT {rate} AS rate) fx
              LEFT JOIN LATERAL (SELECT o.id, o."saleType", o.status, o.total, {orderRate} AS rate FROM "SalesOrder" o
                                  WHERE o.id = q."convertedId" AND o."organizationId" = q."organizationId") co ON true
             WHERE q."organizationId" = ? AND q."deletedAt" IS NULL"""
            .replace("{seller}", SalesReportFacts.personName("q.\"ownerId\""))
            .replace("{rate}", SalesReportFacts.offerRate("q", "q.\"issueDate\"")).replace("{orderRate}", ORDER_RATE);

    /** What the shared filter means on a quotation {@code q}. */
    static final Scope QUOTE_SCOPE = new Scope("q.\"issueDate\"::timestamp").by(BRANCH, "q.\"branchId\"")
            .by(SALESPERSON, "q.\"ownerId\"").by(TEAM, "q.\"teamId\"").by(CUSTOMER, "q.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .by(PRODUCT, holds("SalesQuotationLine", "quotationId", "q", "", "x.\"productId\""))
            .by(CATEGORY, holds("SalesQuotationLine", "quotationId", "q", TO_PRODUCT, "xp.\"categoryId\""))
            .by(ITEM_TYPE, holds("SalesQuotationLine", "quotationId", "q", "", LINE_TYPE)).by(STATUS, "q.status")
            .search("concat_ws(' ', q.number, q.\"convertedNumber\", p.name, p.code)",
                    products("SalesQuotationLine", "quotationId", "q"), SalesReportFacts.personName("q.\"ownerId\""));

    /** Waiting for an approval or for the customer's answer. */
    private static final String PENDING_QUOTE = "q.status IN ('pending_approval', 'approved', 'sent')";

    // ------------------------------------------------------------------ deliveries: rows and filters

    private static final String LOADS = """
            SELECT y.*, CASE WHEN y."deliveredOn" > y."dueDate" THEN y."deliveredOn" - y."dueDate" END AS "daysLate",
                   CASE WHEN y."dispatchedOn" IS NULL THEN 'not_dispatched' WHEN y."deliveredOn" IS NULL THEN 'in_transit'
                        WHEN y."dueDate" IS NULL THEN 'no_due_date' WHEN y."deliveredOn" > y."dueDate" THEN 'late'
                        ELSE 'on_time' END AS timing
              FROM (SELECT t.id, t.code, t.status, COALESCE(company_day(t."dispatchedAt"), t."plannedDate") AS date,
                           company_day(t."dispatchedAt") AS "dispatchedOn", company_day(t."deliveredAt") AS "deliveredOn",
                           t."loadedTonnes", CASE WHEN t."deliveredAt" IS NOT NULL
                                THEN COALESCE(t."deliveredTonnes", t."loadedTonnes") END AS tonnes,
                           t."weighedNetQty", t."freightAmount", t."distanceKm", t."deliveryNoteNumber",
                           t."deliveryNotePrints", t.notes,
                           COALESCE(v."registrationPlate", v.name, t."transporterPlate") AS vehicle,
                           COALESCE(NULLIF(trim(e."firstName" || ' ' || COALESCE(e."lastName", '')), ''),
                                    t."transporterDriverName") AS driver, d.id AS "deliveryOrderId",
                           d.code AS "deliveryOrder", d."sourceNumber" AS "orderNumber", d."partnerId", p.name AS customer,
                           s.name AS site, COALESCE(o."commitmentDate", d."requestedDate", o."requestedDate") AS "dueDate"
                      FROM "FleetLoad" t JOIN "FleetDeliveryOrder" d ON d.id = t."deliveryOrderId"
                      LEFT JOIN "SalesOrder" o ON d."sourceType" = 'sales_order' AND o.id = d."sourceId"
                      LEFT JOIN "Partner" p ON p.id = d."partnerId"
                      LEFT JOIN "FleetVehicle" v ON v.id = t."vehicleId"
                      LEFT JOIN "FleetDriver" dr ON dr.id = t."driverId"
                      LEFT JOIN "HrEmployee" e ON e.id = dr."employeeId"
                      LEFT JOIN "FleetCustomerSite" s ON s.id = d."siteId"
                     WHERE t."organizationId" = ? AND t."cancelledAt" IS NULL AND d."partnerId" IS NOT NULL""";

    /** What the shared filter means on a load {@code t}: the salesperson and team are those of its sales order. */
    private static final Scope LOAD_SCOPE = new Scope("COALESCE(t.\"dispatchedAt\", t.\"plannedDate\"::timestamp)")
            .by(BRANCH, "COALESCE(o.\"branchId\", d.\"branchId\")")
            .by(SALESPERSON, "COALESCE(o.\"ownerId\", p.\"salespersonId\")")
            .by(TEAM, "COALESCE(o.\"teamId\", p.\"salesTeamId\")").by(CUSTOMER, "d.\"partnerId\"")
            .by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .by(PRODUCT, holds("FleetLoadLine", "loadId", "t", "", "x.\"productId\""))
            .by(CATEGORY, holds("FleetLoadLine", "loadId", "t", TO_PRODUCT, "xp.\"categoryId\"")).by(STATUS, "t.status")
            .search("concat_ws(' ', t.code, t.\"deliveryNoteNumber\", d.code, d.\"sourceNumber\", p.name, p.code, s.name,"
                    + " v.\"registrationPlate\", v.name, t.\"transporterPlate\", e.\"firstName\", e.\"lastName\","
                    + " t.\"transporterDriverName\")");

    /** Deliveries belong to the day the customer got them. */
    private static final Scope DELIVERED_SCOPE = LOAD_SCOPE.dated("t.\"deliveredAt\"");

    private static final String DISPATCHED = " AND t.\"dispatchedAt\" IS NOT NULL";
    private static final String DELIVERED = " AND t.\"deliveredAt\" IS NOT NULL";

    // ------------------------------------------------------------------ definitions

    private static final List<String> ORDER = with(DOC, CHANNEL, PAYMENT_MODE);
    private static final List<String> OPEN_ORDER = with(SNAPSHOT, CHANNEL, PAYMENT_MODE);
    private static final List<String> DEAL = List.of(SALESPERSON, TEAM, CUSTOMER, CUSTOMER_CATEGORY, SEARCH);
    private static final List<String> CUSTOMERS = List.of(SALESPERSON, TEAM, CUSTOMER_CATEGORY, SEARCH);

    private final SalesDb db;
    private final SalesReportFacts facts;

    SalesDocumentReports(SalesDb db, SalesReportFacts facts) {
        this.db = db;
        this.facts = facts;
    }

    /** A report on orders: its channel filter tells sales orders from direct sales. */
    private static Def orderDef(String key, String category, String title, String description, List<String> filters,
            java.util.function.Function<Filter, Report> run) {
        return def(key, category, title, description, filters, run).set(CHANNEL, new Param("Sale type", null,
                SalesReportKit.options("order|Sales order", "direct_sale|Direct sale"), null));
    }

    @Override
    public List<Def> definitions() {
        List<Def> d = new ArrayList<>();
        // ---- orders
        d.add(orderDef("order-register", ORD, "Sales Order Register", "All sales orders of the period.", with(ORDER, STATUS),
                f -> orders(f, "", true, "register")).choice(STATUS, null, "draft|Draft", "pending_approval|Pending approval",
                        "confirmed|Confirmed", "in_fulfilment|In fulfilment", "done|Done", "cancelled|Cancelled"));
        d.add(orderDef("open-orders", ORD, "Open Sales Orders", "Confirmed orders still being fulfilled.", OPEN_ORDER,
                f -> orders(f, " AND o.status = 'confirmed'", false, "open")));
        d.add(orderDef("pending-orders", ORD, "Pending Sales Orders", "Draft orders and orders awaiting approval.",
                OPEN_ORDER, f -> orders(f, " AND o.status = 'draft'", false, "pending")));
        d.add(orderDef("approved-orders", ORD, "Approved Sales Orders", "Orders confirmed in the period.", ORDER,
                f -> orders(f, " AND o.status IN ('confirmed', 'done')", true, "approved")));
        d.add(orderDef("partially-fulfilled-orders", ORD, "Partially Fulfilled Orders",
                "Orders with some quantity delivered.", OPEN_ORDER,
                f -> orders(f, " AND o.\"deliveryStatus\" = 'partial' AND o.status <> 'cancelled'", false, "open")));
        d.add(orderDef("fully-fulfilled-orders", ORD, "Fully Fulfilled Orders", "Orders with every quantity delivered.",
                ORDER, f -> orders(f, " AND o.\"deliveryStatus\" = 'full'", true, "done")));
        d.add(orderDef("orders-to-invoice", ORD, "Orders to Invoice",
                "Confirmed orders with goods or charges that can be invoiced now.", OPEN_ORDER,
                f -> orders(f, " AND " + TO_INVOICE, false, "invoice")));
        d.add(orderDef("cancelled-orders", ORD, "Cancelled Sales Orders", "Cancelled orders and the reasons given.", ORDER,
                f -> orders(f, " AND o.status = 'cancelled'", true, "cancelled")));
        d.add(orderDef("overdue-orders", ORD, "Overdue Sales Orders",
                "Open orders past their commitment (or requested) date.", with(OPEN_ORDER, AS_OF),
                f -> orders(f, " AND o.status = 'confirmed' AND o.\"deliveryStatus\" <> 'full' AND"
                        + " COALESCE(o.\"commitmentDate\", o.\"requestedDate\") < " + day(f.asOf()), false, "overdue"))
                .asOf("Due before"));
        d.add(orderDef("backorders", ORD, "Backorders", "Ordered quantities not yet delivered on open orders.", OPEN_ORDER,
                this::backorders));
        d.add(orderDef("order-fulfilment", ORD, "Order Fulfilment",
                "Ordered vs delivered vs invoiced vs remaining per line.", ORDER, this::fulfilment));
        d.add(orderDef("order-processing-time", ORD, "Order Processing Time",
                "Days from order creation to confirmation, first dispatch, delivery and completion.", ORDER,
                this::processingTime));
        d.add(orderDef("orders-by-status", ORD, "Orders by Status", "Count and value of orders per status in the period.",
                ORDER, this::ordersByStatus));
        // ---- customer document views
        d.add(def("customer-history", CUST, "Customer Purchase History",
                "Quotations, orders, deliveries, invoices, receipts, credit notes and returns of one customer.",
                List.of(PERIOD, BRANCH, CUSTOMER, STATUS, SEARCH), this::customerHistory).set(STATUS, new Param("Document",
                        null, SalesReportKit.options("quotation|Quotation", "order|Sales order", "delivery|Delivery",
                                "invoice|Invoice", "credit_note|Credit note", "receipt|Receipt", "refund|Refund",
                                "return|Return"), null)));
        d.add(def("new-customers", CUST, "New Customers", "Customers registered in the period and their first purchase.",
                with(CUSTOMERS, PERIOD), this::newCustomers));
        d.add(def("customer-activity", CUST, "Active vs Inactive Customers",
                "Every customer's last purchase: active, at risk or inactive by the days since then.",
                with(CUSTOMERS, STATUS, "days", AS_OF), this::customerActivity).days("Active within (days)", 90)
                .choice(STATUS, null, "active|Active", "at_risk|At risk", "inactive|Inactive", "never|Never bought"));
        d.add(orderDef("customer-open-orders", CUST, "Customer Outstanding Orders",
                "Open order value and undelivered quantity per customer.", OPEN_ORDER, this::customerOpenOrders));
        d.add(def("non-moving-products", PROD, "Non-Moving Products",
                "Active products that did not sell in the period, on their own or in a dish, with stock on hand and its value.",
                List.of(PERIOD, PRODUCT, CATEGORY, SEARCH), this::nonMoving));
        // ---- quotations
        d.add(def("quotation-register", QUO, "Quotation Register", "All quotations issued in the period.",
                with(DOC, STATUS), f -> quotes(f, "", true, "register")).choice(STATUS, null, "draft|Draft",
                        "pending_approval|Pending approval", "approved|Approved", "sent|Sent", "accepted|Accepted",
                        "converted|Converted", "rejected|Rejected", "expired|Expired", "cancelled|Cancelled"));
        d.add(def("pending-quotations", QUO, "Pending Quotations", "Quotations awaiting approval or customer response.",
                SNAPSHOT, f -> quotes(f, " AND " + PENDING_QUOTE, false, "pending")));
        d.add(def("approved-quotations", QUO, "Approved Quotations", "Quotations approved or accepted in the period.",
                DOC, f -> quotes(f, " AND (q.status IN ('approved', 'accepted') OR q.\"approvedAt\" IS NOT NULL)", true,
                        "approved")));
        d.add(def("rejected-quotations", QUO, "Rejected Quotations", "Rejected quotations and the reasons.", DOC,
                f -> quotes(f, " AND q.status = 'rejected'", true, "rejected")));
        d.add(def("expired-quotations", QUO, "Expired Quotations", "Quotations past their validity date.",
                with(DOC, AS_OF), f -> quotes(f, " AND (q.status IN ('expired', 'draft', 'pending_approval', 'approved',"
                        + " 'sent') AND q.\"validUntil\" < " + day(f.asOf()) + " OR q.status = 'expired' AND"
                        + " q.\"validUntil\" IS NULL)", true, "expired")).asOf("Expired by"));
        d.add(def("quotation-conversion", QUO, "Quotation Conversion",
                "Quotations converted into sales orders and the days it took.", DOC, this::conversions));
        d.add(def("quotation-conversion-rate", QUO, "Quotation Conversion Rate",
                "Converted ÷ eligible quotations by salesperson, customer, branch or month.", with(DOC, "dimension"),
                f -> conversionRate(f, f.dimension())).choice("dimension", "salesperson", "salesperson|Salesperson",
                        "team|Sales team", "customer|Customer", "branch|Branch", "month|Month"));
        d.add(def("quotation-followup", QUO, "Quotation Follow-up",
                "Quotations without an answer after some days, or about to expire.", with(SNAPSHOT, "days", AS_OF),
                this::followUp).days("After (days)", 7).asOf("Reference date"));
        d.add(def("quotation-value", QUO, "Quotation Value Analysis", "Quotation count and value by status and month.",
                DOC, this::quotationValue));
        d.add(def("lost-opportunities", QUO, "Lost Sales Opportunities", "Deals lost in the period and the reasons.",
                with(DEAL, PERIOD), this::lostDeals));
        d.add(def("sales-pipeline", QUO, "Sales Pipeline", "Open deals by stage: count, value and weighted value.", DEAL,
                this::pipeline));
        d.add(def("opportunity-forecast", QUO, "Sales Opportunity Forecast",
                "Open deal value and probability-weighted value by expected close month.", DEAL,
                this::opportunityForecast));
        d.add(def("quotation-performance", TEAMS, "Salesperson Quotation Performance",
                "Quotations issued, value and conversion per representative.", DOC, f -> conversionRate(f, "salesperson")));
        d.add(def("sales-activity", TEAMS, "Sales Activity",
                "Calls, meetings, emails, tasks and notes logged per representative.", List.of(PERIOD, SALESPERSON),
                this::activity));
        // ---- deliveries
        String[] trip = {"planned|Planned", "loading|Loading", "weighed|Weighed", "dispatched|Dispatched",
            "in_transit|In transit", "delivered|Delivered", "closed|Closed", "returned|Returned"};
        d.add(def("delivery-register", DEL, "Sales Delivery Register",
                "Every load for customers, planned, on the road or delivered, with vehicle, driver and quantities.",
                with(DOC, STATUS), f -> loads(f, "", LOAD_SCOPE, "register")).choice(STATUS, null, trip));
        d.add(orderDef("pending-deliveries", DEL, "Pending Deliveries",
                "Open orders not yet delivered in full, with the quantity still to dispatch.", OPEN_ORDER,
                f -> orders(f, " AND " + TO_DELIVER, false, "dispatch")));
        d.add(orderDef("partial-deliveries", DEL, "Partial Deliveries", "Orders delivered in part.", OPEN_ORDER,
                f -> orders(f, " AND o.\"deliveryStatus\" = 'partial' AND o.status <> 'cancelled'", false, "open")));
        d.add(orderDef("completed-deliveries", DEL, "Completed Deliveries", "Fully delivered orders.", ORDER,
                f -> orders(f, " AND o.\"deliveryStatus\" = 'full'", true, "done")));
        d.add(orderDef("undelivered-orders", DEL, "Undelivered Orders", "Confirmed orders with nothing delivered yet.",
                OPEN_ORDER, f -> orders(f, " AND o.status = 'confirmed' AND o.\"deliveryStatus\" = 'none'", false,
                        "dispatch")));
        d.add(def("delivery-performance", DEL, "Delivery Performance", "On-time vs late deliveries by period.",
                with(DOC, "groupBy"), this::deliveryPerformance));
        d.add(def("delivery-delays", DEL, "Delivery Delay Report", "Loads delivered after the due date and the notes.",
                DOC, f -> loads(f, DELIVERED + " AND company_day(t.\"deliveredAt\") > COALESCE(o.\"commitmentDate\","
                        + " d.\"requestedDate\", o.\"requestedDate\")", DELIVERED_SCOPE, "late")));
        d.add(def("delivery-notes", DEL, "Delivery Note Register", "Delivery notes issued.", with(DOC, STATUS),
                f -> loads(f, " AND t.\"deliveryNoteNumber\" IS NOT NULL", LOAD_SCOPE, "notes")).choice(STATUS, null, trip));
        d.add(orderDef("delivered-vs-ordered", DEL, "Delivered vs Ordered Quantity",
                "Ordered, loaded, dispatched, received and accepted quantities per order line.", ORDER,
                this::deliveredVsOrdered));
        d.add(def("delivery-by-vehicle", DEL, "Delivery by Vehicle", "Trips, tonnes and freight per vehicle.", DOC,
                f -> loadGroup(f, "x.vehicle", "Vehicle")));
        d.add(def("delivery-by-driver", DEL, "Delivery by Driver", "Trips, tonnes and on-time rate per driver.", DOC,
                f -> loadGroup(f, "x.driver", "Driver")));
        d.add(def("customer-deliveries", DEL, "Customer Delivery History",
                "Trips, tonnes per trip, freight and on-time rate per customer.", DOC,
                f -> loadGroup(f, "x.\"partnerId\"", "Customer")));
        d.add(def("delivery-by-route", DEL, "Delivery by Route / Site", "Trips, tonnes, distance and freight per"
                + " delivery site.", DOC, f -> loadGroup(f, "x.site", "Delivery site")));
        return d;
    }

    private static String day(LocalDate d) {
        return "DATE '" + d + "'";
    }

    private static long count(Map<String, Object> totals) {
        return dec(totals.get("count")).longValue();
    }

    private static Object average(Object total, long count) {
        return count == 0 ? null : money(dec(total).divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP));
    }

    // ------------------------------------------------------------------ orders

    /** Confirmed, and the customer does not have all of it. */
    static final String TO_DELIVER = "o.status = 'confirmed' AND o.\"deliveryStatus\" <> 'full'";

    /** Confirmed, and something of it can be invoiced now. */
    private static final String TO_INVOICE = "o.status = 'confirmed' AND EXISTS (SELECT 1 FROM " + BILLED_LINES
            + " WHERE l.\"orderId\" = o.id AND " + TO_INVOICE_QTY + " > 0)";

    /** The overview's figures on orders: those of the period, and what is open now, over the filters an order knows. */
    Map<String, Object> orderFigures(Filter f) {
        Sql s = new Sql("SELECT count(*) FILTER (WHERE o.status <> 'cancelled' AND company_between(" + ORDER_AT + ", ?, ?)) AS"
                + " period, count(*) FILTER (WHERE o.status = 'draft') AS pending, count(*) FILTER (WHERE " + TO_DELIVER
                + ") AS \"toDeliver\", COALESCE(sum(round(o.total * " + ORDER_RATE + ", 6)) FILTER (WHERE " + TO_DELIVER
                + "), 0) AS \"toDeliverValue\", count(*) FILTER (WHERE " + TO_INVOICE + ") AS \"toInvoice\", COALESCE(sum(round((SELECT"
                + " sum(" + TO_INVOICE_VALUE + ") FROM " + BILLED_LINES + " WHERE l.\"orderId\" = o.id) * " + ORDER_RATE
                + ", 6)) FILTER (WHERE o.status = 'confirmed'), 0) AS \"toInvoiceValue\" FROM \"SalesOrder\" o LEFT JOIN"
                + " \"Partner\" p ON p.id = o.\"partnerId\" WHERE o.\"organizationId\" = ? AND o.\"deletedAt\" IS NULL", f.from(), f.to().plusDays(1), org());
        SalesReportKit.apply(s, f.within(ORDER_SCOPE), ORDER_SCOPE, false);
        return db.rows(s.toString(), s.params).getFirst();
    }

    /** The overview's pending quotations. */
    Map<String, Object> quoteFigures(Filter f) {
        return new Listing(db, quoteQuery(f.within(QUOTE_SCOPE), " AND " + PENDING_QUOTE, false))
                .totals("value|COALESCE(sum(x.subtotal), 0)");
    }

    /** Orders confirmed in the period and not cancelled since: {@code count, total}. */
    Map<String, Object> ordersConfirmed(Filter f) {
        return new Listing(db, orderQuery(f, " AND o.status IN ('confirmed', 'done')", true)).totals("total");
    }

    /** Quotations issued in the period: {@code count, total, converted}. */
    Map<String, Object> quotesIssued(Filter f) {
        return new Listing(db, quoteQuery(f, " AND q.status NOT IN ('draft', 'cancelled')", true)).totals("total",
                "converted|count(*) FILTER (WHERE x.status = 'converted')");
    }

    /** The day a quotation was lost: declined, or the day after the last one it was valid on. */
    private static final String QUOTE_LOST_AT = "CASE WHEN q.status = 'expired' AND q.\"validUntil\" IS NOT NULL THEN"
            + " (q.\"validUntil\" + 1)::timestamp ELSE COALESCE(q.\"declinedAt\", q.\"updatedAt\") END";

    /** Orders cancelled and quotations rejected or expired in the period: {@code kind, number, customer, value, reason, date}. */
    private Listing lostBusiness(Filter f) {
        Sql s = new Sql("SELECT 'order' AS kind, y.number, y.customer, y.total AS value, y.\"cancelReason\" AS reason,"
                + " y.\"cancelledOn\" AS date FROM (" + ORDERS + " AND o.status = 'cancelled'", org());
        SalesReportKit.apply(s, f.within(ORDER_SCOPE), ORDER_SCOPE.dated("o.\"cancelledAt\""), true);
        s.add(") y UNION ALL SELECT 'quotation', q.number, p.name, round(q.total * " + SalesReportFacts.offerRate("q",
                "q.\"issueDate\"") + ", 6), COALESCE(NULLIF(trim(q.\"rejectionReason\"), ''), CASE q.status WHEN 'expired' THEN"
                + " 'Quotation expired' END), company_day(" + QUOTE_LOST_AT + ") FROM \"SalesQuotation\" q LEFT JOIN \"Partner\" p"
                + " ON p.id = q.\"partnerId\" WHERE q.\"organizationId\" = ? AND q.\"deletedAt\" IS NULL AND q.status IN"
                + " ('rejected', 'expired')", org());
        SalesReportKit.apply(s, f.within(QUOTE_SCOPE), QUOTE_SCOPE.dated(QUOTE_LOST_AT), true);
        return new Listing(db, s);
    }

    /** {@code count, value, orders, quotations} lost in the period. */
    Map<String, Object> lostFigures(Filter f) {
        return lostBusiness(f).totals("value", "orders|count(*) FILTER (WHERE x.kind = 'order')",
                "quotations|count(*) FILTER (WHERE x.kind = 'quotation')");
    }

    /** The {@code n} largest of the orders and quotations lost in the period. */
    List<Map<String, Object>> lost(Filter f, int n) {
        return lostBusiness(f).rows("x.value DESC NULLS LAST, x.number", n);
    }

    private static Sql orderQuery(Filter f, String where, boolean period) {
        Sql s = new Sql(ORDERS, org());
        SalesReportKit.apply(s, f, ORDER_SCOPE, period);
        return s.add(where);
    }

    private static Map<String, Object> openOrder(Map<String, Object> r, String id) {
        return route(r, ("direct".equals(r.get("saleType")) ? "/sales/direct/" : "/sales/orders/") + r.get(id));
    }

    /**
     * A list of orders. {@code variant}: {@code register}, {@code approved} and {@code done} (all of one kind), {@code open},
     * {@code pending}, {@code cancelled}, {@code overdue}, {@code dispatch} (what is still to go out) or {@code invoice}
     * (what no invoice holds yet).
     */
    private Report orders(Filter f, String where, boolean period, String variant) {
        boolean waiting = "overdue".equals(variant) || "dispatch".equals(variant);
        boolean billing = "invoice".equals(variant);
        Listing all = new Listing(db, orderQuery(f, where, period));
        String late = day(f.asOf()) + " - x.\"dueDate\"";
        Map<String, Object> t = all.totals("total", "openValue", "ordered", "delivered", "remaining", "dispatched",
                "toDispatch", "toInvoice", "avgLate|round(avg(" + late + ") FILTER (WHERE " + late + " > 0), 1)");
        long count = count(t);
        List<Map<String, Object>> rows = all.rows(waiting ? "x.\"dueDate\" NULLS LAST, x.number, x.id"
                : billing ? "x.date, x.number, x.id" : "x.date DESC, x.number DESC, x.id", f.cap());
        for (Map<String, Object> r : rows) {
            r.put("fulfilment", pct(dec(r.get("delivered")), dec(r.get("ordered")).subtract(dec(r.get("cancelled")))));
            Long overdue = SalesReportKit.daysBetween(r.get("dueDate"), f.asOf());
            r.put("daysOverdue", overdue != null && overdue > 0 ? overdue : null);
            r.put("age", SalesReportKit.daysBetween(r.get("date"), f.asOf()));
            openOrder(r, "id");
        }
        List<String> spec = new ArrayList<>(List.of("number|Order|text", "date|Date|date", "kind|Sale type|status",
                "customer|Customer|text", "salesperson|Salesperson|text", "branch|Branch|text", "stage|Status|status"));
        spec.addAll(switch (variant) {
            case "cancelled" -> List.of("cancelledOn|Cancelled|date", "cancelReason|Reason|text", "total|Order value|money");
            case "pending" -> List.of("age|Age (days)|days", "approvalReasons|Approval reasons|text",
                    "maxDiscountPercent|Max disc %|percent", "total|Order value|money");
            case "overdue" -> List.of("dueDate|Due|date", "daysOverdue|Days overdue|days", "deliveryStatus|Delivery|status",
                    "remaining|Qty remaining|qty", "total|Order value|money", "openValue|Open value|money");
            case "dispatch" -> List.of("dueDate|Due|date", "daysOverdue|Days overdue|days", "ordered|Ordered|qty",
                    "dispatched|Dispatched|qty", "toDispatch|To dispatch|qty", "total|Order value|money",
                    "openValue|Open value|money");
            case "invoice" -> List.of("age|Age (days)|days", "deliveryStatus|Delivery|status", "ordered|Ordered|qty",
                    "delivered|Delivered|qty", "total|Order value|money", "toInvoice|To invoice|money");
            default -> List.of("deliveryStatus|Delivery|status", "invoiceStatus|Invoicing|status", "dueDate|Due|date",
                    "ordered|Ordered|qty", "delivered|Delivered|qty", "remaining|Remaining|qty",
                    "fulfilment|Fulfilled %|percent", "total|Order value|money", "openValue|Open value|money");
        });
        Report rep = table(rows, spec.toArray(String[]::new)).total("number", "Total").totals(t, "total", "openValue",
                "ordered", "delivered", "remaining", "dispatched", "toDispatch", "toInvoice");
        rep = waiting || billing ? rep.first(rows.size(), count) : rep.latest(rows.size(), count);
        rep.kpi("count", "Orders", count, "count").kpi("value", "Order value", t.get("total"), "money");
        if (billing) {
            rep.kpi("toInvoice", "To invoice", t.get("toInvoice"), "money").note("An invoice counts from the moment it is"
                    + " posted: an order whose invoice is still a draft stays in this list.");
        } else if (!"cancelled".equals(variant) && !"pending".equals(variant)) {
            rep.kpi("open", "Open value", t.get("openValue"), "money");
        }
        rep = "overdue".equals(variant) ? rep.kpi("avgLate", "Avg days overdue", t.get("avgLate"), "days")
                : rep.kpi("avg", "Average order", average(t.get("total"), count), "money");
        switch (variant) {
            case "register" -> rep.chart("pie", "label", bar("total", "Order value")).chartData(named(all.by("x.stage",
                    "total")));
            case "open" -> rep.chart("pie", "label", bar("total", "Order value")).chartData(named(all.by(
                    "x.\"deliveryStatus\"", "total")));
            case "cancelled" -> rep.chart("hbar", "label", bar("total", "Order value")).chartTop(all.by(
                    "COALESCE(x.\"cancelReason\", '(none)')", "total"), "total", 15);
            case "approved", "done" -> rep.chart("combo", "label", bar("total", "Order value"), line("count", "Orders"))
                    .chartData(all.by(f.trend(), "x.date", f, "total"));
            default -> {
                String key = "pending".equals(variant) ? "total" : billing ? "toInvoice" : "openValue";
                rep.chart("hbar", "label", bar(key, "pending".equals(variant) ? "Order value" : billing ? "To invoice"
                        : "Open value")).chartTop(all.by("COALESCE(x.customer, '(none)')", key), key, 15);
            }
        }
        return whole(f, rep);
    }

    /** Groups labelled by a status in plain words. */
    private static List<Map<String, Object>> named(List<Map<String, Object>> groups) {
        groups.forEach(r -> r.put("label", SalesReportKit.label(str(r.get("label")))));
        return groups;
    }

    /** Documents are listed whole, also when they were chosen by one of the things on them. */
    private static Report whole(Filter f, Report rep) {
        return f.picked(PRODUCT) || f.picked(CATEGORY) ? rep.note("Amounts are of the whole document, also when only one of"
                + " its products matches the filter.") : rep;
    }

    private Report ordersByStatus(Filter f) {
        Listing all = new Listing(db, orderQuery(f, "", true));
        Map<String, Object> t = all.totals("total", "openValue");
        List<Map<String, Object>> rows = all.by("x.stage", "total", "openValue");
        rows.forEach(r -> drill(r, "order-register", "status", r.get("label")));
        Report rep = table(named(rows), "label|Status|status", "count|Orders|count", "total|Order value|money",
                "openValue|Open value|money").total("label", "Total").totals(t, "count", "total", "openValue");
        rep.kpi("count", "Orders", t.get("count"), "count").kpi("value", "Order value", t.get("total"), "money")
                .kpi("open", "Open value", t.get("openValue"), "money");
        return whole(f, rep.chart("combo", "label", bar("total", "Order value"), line("count", "Orders"))
                .chartData(all.by(f.trend(), "x.date", f, "total")));
    }

    private Listing lineList(Filter f, String where, boolean period) {
        Sql s = new Sql(ORDER_LINES, org());
        SalesReportKit.apply(s, f, LINE_SCOPE, period);
        return new Listing(db, s.add(where));
    }

    private static List<Map<String, Object>> lineRows(Listing all, String order, Filter f) {
        List<Map<String, Object>> rows = all.rows(order, f.cap());
        for (Map<String, Object> r : rows) {
            r.put("fulfilment", pct(dec(r.get("qtyDelivered")), dec(r.get("quantity")).subtract(dec(r.get(
                    "qtyCancelled")))));
            Long late = SalesReportKit.daysBetween(r.get("promisedDate"), f.asOf());
            r.put("daysLate", late != null && late > 0 ? late : null);
            openOrder(r, "orderId");
        }
        return rows;
    }

    private static final String LATEST_LINES = "x.date DESC, x.number DESC, x.\"sortOrder\", x.id";

    /** Order lines per product; quantities in the product's base unit. */
    private static List<Map<String, Object>> byProduct(Listing all, String... quantities) {
        List<String> sums = new ArrayList<>(List.of("product|min(x.product)"));
        for (String q : quantities) {
            sums.add(q + "|COALESCE(sum(x.\"" + q + "\" * x.f), 0)");
        }
        List<Map<String, Object>> rows = all.by("x.item", sums.toArray(String[]::new));
        rows.forEach(r -> r.put("label", r.get("product")));
        return rows;
    }

    private Report backorders(Filter f) {
        Listing all = lineList(f, " AND o.status = 'confirmed' AND " + REMAINING + " > 0", false);
        Map<String, Object> t = all.totals("openValue", "late|count(*) FILTER (WHERE x.\"promisedDate\" < " + day(f.asOf())
                + ")");
        List<Map<String, Object>> rows = lineRows(all, "x.\"promisedDate\" NULLS LAST, x.number, x.\"sortOrder\", x.id", f);
        Report rep = table(rows, "number|Order|text", "date|Date|date", "customer|Customer|text", "product|Product|text",
                "unit|Unit|text", "quantity|Ordered|qty", "qtyReserved|Reserved|qty", "qtyDelivered|Delivered|qty",
                "remaining|Backordered|qty", "promisedDate|Promised|date", "daysLate|Days late|days",
                "openValue|Open value|money").total("number", "Total").totals(t, "openValue").first(rows.size(), count(t));
        rep.kpi("lines", "Backordered lines", t.get("count"), "count").kpi("value", "Backorder value", t.get("openValue"),
                "money").kpi("late", "Past promise date", t.get("late"), "count");
        List<Map<String, Object>> products = all.by("x.product", "openValue");
        return rep.chart("hbar", "label", bar("openValue", "Open value")).chartTop(products, "openValue", 15);
    }

    private Report fulfilment(Filter f) {
        Listing all = lineList(f, " AND o.status <> 'cancelled'", true);
        Map<String, Object> t = all.totals("full|count(*) FILTER (WHERE x.remaining = 0)");
        List<Map<String, Object>> rows = lineRows(all, LATEST_LINES, f);
        Report rep = table(rows, "number|Order|text", "date|Date|date", "customer|Customer|text", "product|Product|text",
                "unit|Unit|text", "quantity|Ordered|qty", "qtyCancelled|Cancelled|qty", "qtyDelivered|Delivered|qty",
                "invoiced|Invoiced|qty", "remaining|Remaining|qty", "fulfilment|Fulfilled %|percent",
                "stage|Order status|status").latest(rows.size(), count(t));
        rep.kpi("lines", "Order lines", t.get("count"), "count").kpi("full", "Fully delivered", t.get("full"), "count")
                .kpi("rate", "Line fill rate", pct(dec(t.get("full")), dec(t.get("count"))), "percent");
        return rep.stacked("hbar", "label", bar("qtyDelivered", "Delivered"), bar("remaining", "Remaining"))
                .chartTop(byProduct(all, "quantity", "qtyDelivered", "remaining"), "quantity", 15);
    }

    private Report deliveredVsOrdered(Filter f) {
        Listing all = lineList(f, " AND o.status <> 'cancelled'", true);
        Map<String, Object> t = all.totals("differs|count(*) FILTER (WHERE x.variance <> 0)");
        List<Map<String, Object>> rows = lineRows(all, LATEST_LINES, f);
        Report rep = table(rows, "number|Order|text", "date|Date|date", "customer|Customer|text", "product|Product|text",
                "unit|Unit|text", "quantity|Ordered|qty", "qtyLoaded|Loaded|qty", "qtyDispatched|Dispatched|qty",
                "qtyReceived|Received|qty", "qtyAccepted|Accepted|qty", "variance|Dispatched − received|qty",
                "remaining|Remaining|qty").latest(rows.size(), count(t));
        rep.kpi("lines", "Order lines", t.get("count"), "count").kpi("variance", "Lines with transit variance",
                t.get("differs"), "count");
        return rep.chart("bar", "label", bar("quantity", "Ordered"), bar("qtyDispatched", "Dispatched"),
                bar("qtyReceived", "Received")).chartTop(byProduct(all, "quantity", "qtyDispatched", "qtyReceived"),
                        "quantity", 12);
    }

    /** Days between two timestamps, with one decimal. */
    private static String days(String from, String to) {
        return "round((extract(epoch FROM (" + to + " - " + from + ")) / 86400)::numeric, 1)";
    }

    private Report processingTime(Filter f) {
        String trips = "SELECT d.\"sourceId\", min(t.\"dispatchedAt\") AS sent, max(t.\"deliveredAt\") AS got FROM"
                + " \"FleetLoad\" t JOIN \"FleetDeliveryOrder\" d ON d.id = t.\"deliveryOrderId\" WHERE d.\"organizationId\" = ?"
                + " AND d.\"sourceType\" = 'sales_order' AND t.\"cancelledAt\" IS NULL GROUP BY 1";
        Sql s = new Sql("SELECT o.id, o.\"saleType\", o.number, company_day(o.\"createdAt\") AS date, p.name AS customer, "
                + SalesReportFacts.personName("o.\"ownerId\"") + " AS salesperson, " + days("o.\"createdAt\"",
                        "o.\"confirmedAt\"") + " AS \"toConfirm\", " + days("o.\"confirmedAt\"", "g.sent")
                + " AS \"toDispatch\", " + days("o.\"confirmedAt\"", "g.got") + " AS \"toDeliver\", " + days("o.\"createdAt\"",
                        "o.\"doneAt\"") + " AS cycle FROM \"SalesOrder\" o LEFT JOIN \"Partner\" p ON p.id = o.\"partnerId\""
                + " LEFT JOIN (" + trips + ") g ON g.\"sourceId\" = o.id WHERE o.\"organizationId\" = ? AND"
                + " o.\"deletedAt\" IS NULL AND o.status <> 'cancelled'", org(), org());
        SalesReportKit.apply(s, f, ORDER_SCOPE.dated("o.\"createdAt\""), true);
        Listing all = new Listing(db, s);
        String[] averages = java.util.stream.Stream.of("toConfirm", "toDispatch", "toDeliver", "cycle")
                .map(k -> k + "|round(avg(x.\"" + k + "\"), 1)").toArray(String[]::new);
        Map<String, Object> t = all.totals(averages);
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        rows.forEach(r -> openOrder(r, "id"));
        Report rep = table(rows, "number|Order|text", "date|Created|date", "customer|Customer|text",
                "salesperson|Salesperson|text", "toConfirm|Create → confirm (days)|number",
                "toDispatch|Confirm → first dispatch (days)|number", "toDeliver|Confirm → delivered (days)|number",
                "cycle|Create → done (days)|number").total("number", "Average").totals(t, "toConfirm", "toDispatch",
                        "toDeliver", "cycle").latest(rows.size(), count(t));
        rep.kpi("orders", "Orders", t.get("count"), "count").kpi("confirm", "Avg days to confirm", t.get("toConfirm"),
                "days").kpi("dispatch", "Avg days to dispatch", t.get("toDispatch"), "days")
                .kpi("deliver", "Avg days to deliver", t.get("toDeliver"), "days")
                .kpi("total", "Avg order cycle", t.get("cycle"), "days");
        return rep.chart("line", "label", line("toConfirm", "To confirm"), line("toDispatch", "To dispatch"),
                line("toDeliver", "To deliver")).chartData(all.by(f.trend(), "x.date", f, averages));
    }

    // ------------------------------------------------------------------ customers

    /** Everything that happened with customers, one row per document; its parameters are all the organization. */
    private static final String HISTORY = """
            (SELECT q.id, 'quotation' AS kind, 'Quotation' AS type, q.number, q."issueDate"::timestamp AS at, q.status,
                    q.total * {quoteRate} AS amount, NULL::numeric AS balance, 'valid until ' || q."validUntil" AS detail,
                    q."partnerId", q."branchId", '/crm/quotations/' || q.id AS path,
                    q.status NOT IN ('draft', 'cancelled') AS counts
               FROM "SalesQuotation" q WHERE q."organizationId" = ? AND q."deletedAt" IS NULL
             UNION ALL
             SELECT o.id, 'order', CASE WHEN o."saleType" = 'direct' THEN 'Direct sale' ELSE 'Sales order' END, o.number,
                    {orderAt}, {stage}, o.total * {orderRate}, NULL, 'delivery ' || replace(o."deliveryStatus", '_', ' ')
                    || ', invoicing ' || replace(o."invoiceStatus", '_', ' '), o."partnerId", o."branchId",
                    CASE WHEN o."saleType" = 'direct' THEN '/sales/direct/' ELSE '/sales/orders/' END || o.id,
                    o.status <> 'cancelled'
               FROM "SalesOrder" o WHERE o."organizationId" = ? AND o."deletedAt" IS NULL
             UNION ALL
             SELECT t.id, 'delivery', 'Delivery', t.code, COALESCE(t."dispatchedAt", t."plannedDate"::timestamp), t.status,
                    NULL, NULL, concat_ws(' · ', COALESCE(t."deliveredTonnes", t."loadedTonnes") || ' t',
                    COALESCE(t."deliveryNoteNumber", d.code)), d."partnerId", COALESCE(so."branchId", d."branchId"),
                    '/fleet/delivery-orders/' || d.id, true
               FROM "FleetLoad" t JOIN "FleetDeliveryOrder" d ON d.id = t."deliveryOrderId"
               LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
              WHERE t."organizationId" = ? AND t."cancelledAt" IS NULL
             UNION ALL
             SELECT b.id, CASE b.type WHEN 'credit_note' THEN 'credit_note' ELSE 'invoice' END,
                    CASE WHEN b.source = 'pos' THEN CASE b.type WHEN 'credit_note' THEN 'POS refund' ELSE 'POS sale' END
                         WHEN b.type = 'credit_note' THEN 'Credit note' WHEN b."oldBalance" THEN 'Opening balance'
                         ELSE 'Invoice' END, b.number, b.at, b.status,
                    CASE b.type WHEN 'credit_note' THEN -1 ELSE 1 END * b."totalAmount", b."amountResidual",
                    COALESCE('against ' || b.against, 'old invoice ' || b."oldNumber", b.notes), b."partnerId", b."branchId",
                    CASE WHEN b.source = 'pos' THEN '/pos/receipts/' || b."saleId"
                         WHEN b.type = 'credit_note' THEN '/credit-notes/' || b.id ELSE '/invoices/' || b.id END,
                    NOT b."oldBalance"
               FROM {bills} b WHERE b.live
             UNION ALL
             SELECT m.id, CASE WHEN m.received THEN 'receipt' ELSE 'refund' END,
                    CASE WHEN m.deposit THEN CASE WHEN m.received THEN 'Deposit' ELSE 'Deposit refund' END
                         WHEN m.received THEN 'Receipt' ELSE 'Refund' END, m.number, m.at, m.status,
                    CASE WHEN m.received THEN 1 ELSE -1 END * m.amount, NULL, replace(m.method, '_', ' '), m."partnerId",
                    m."branchId", m.page, true
               FROM {payments} m WHERE m.received OR m.refunded
             UNION ALL
             SELECT r.id, 'return', 'Return', r.number, r."createdAt", r.status, NULL, NULL, replace(r.reason, '_', ' '),
                    r."partnerId", so."branchId", '/sales/returns/' || r.id, true
               FROM "SalesReturn" r LEFT JOIN "SalesOrder" so ON so.id = r."orderId" WHERE r."organizationId" = ?)"""
            .replace("{quoteRate}", SalesReportFacts.offerRate("q", "q.\"issueDate\"")).replace("{orderAt}", ORDER_AT)
            .replace("{stage}", STAGE).replace("{orderRate}", ORDER_RATE).replace("{bills}", SalesBills.view(null))
            .replace("{payments}", SalesBillingReports.PAYMENTS);

    private static final Scope HISTORY_SCOPE = new Scope("y.at").by(BRANCH, "y.\"branchId\"")
            .by(CUSTOMER, "y.\"partnerId\"").by(STATUS, "y.kind").search("concat_ws(' ', y.number, y.type, y.detail)",
                    "(SELECT concat_ws(' ', p.name, p.code) FROM \"Partner\" p WHERE p.id = y.\"partnerId\")");

    /**
     * The customers and what they bought; everything that happened with one of them, or the documents of the chosen kinds
     * with all of them.
     */
    private Report customerHistory(Filter f) {
        boolean one = f.only(CUSTOMER) != null;
        if (!one && !f.picked(STATUS)) {
            return facts.breakdown(f.withLimit(50), Dim.CUSTOMER, false)
                    .note("Choose one customer, or click a row, to see everything that happened with them.");
        }
        Sql s = Sql.ofOrganization("SELECT y.*, company_day(y.at) AS date, (SELECT p.name FROM \"Partner\" p WHERE p.id ="
                + " y.\"partnerId\") AS customer FROM " + HISTORY + " y WHERE 1 = 1");
        SalesReportKit.apply(s, f, HISTORY_SCOPE, true);
        Listing all = new Listing(db, s);
        // a draft or cancelled quotation or order is listed, and nothing was quoted or ordered with it; a balance taken
        // over from other books is listed, and was not invoiced here
        String sum = "COALESCE(sum(x.amount) FILTER (WHERE x.counts AND x.kind IN (%s)), 0)";
        Map<String, Object> t = all.totals("quoted|" + sum.formatted("'quotation'"), "ordered|" + sum.formatted("'order'"),
                "invoiced|" + sum.formatted("'invoice'"), "credited|-" + sum.formatted("'credit_note'"),
                "paid|" + sum.formatted("'receipt', 'refund'"));
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.at DESC, x.number DESC, x.id", f.cap());
        rows.forEach(r -> route(r, str(r.get("path"))));
        Report rep = table(rows, "date|Date|date", "customer|Customer|text", "type|Document|status", "number|Number|text",
                "status|Status|status", "amount|Amount|money", "balance|Outstanding|money", "detail|Details|text")
                .latest(rows.size(), count(t));
        if (one) {
            rep.columns.removeIf(c -> "customer".equals(c.key()));
        }
        Map<String, Object> owed = SalesBills.receivable(db, f.without(STATUS).withoutSearch());
        rep.kpi("quoted", "Quoted", t.get("quoted"), "money").kpi("ordered", "Ordered", t.get("ordered"), "money")
                .kpi("invoiced", "Invoiced", t.get("invoiced"), "money")
                .kpi("credited", "Credited", t.get("credited"), "money")
                .kpi("paid", "Received less refunds", t.get("paid"), "money")
                .kpi("outstanding", "Outstanding now", owed.get("outstanding"), "money")
                .kpi("overdue", "Overdue now", owed.get("overdue"), "money");
        return rep.chart("bar", "label", bar("invoiced", "Invoiced"), bar("paid", "Received less refunds"))
                .chartData(all.by(f.trend(), "x.date", f, "invoiced|" + sum.formatted("'invoice'"), "paid|"
                        + sum.formatted("'receipt', 'refund'")));
    }

    private Report newCustomers(Filter f) {
        Sql s = new Sql("WITH " + SalesReportFacts.FIRST_SALES + " SELECT p.id, p.code, p.name, (SELECT c.name FROM"
                + " \"PartnerCategory\" c WHERE c.id = p.\"categoryId\") AS category, " + SalesReportFacts.personName(
                        "p.\"salespersonId\"") + " AS salesperson, company_day(p.\"createdAt\") AS created, company_day(f.at) AS"
                + " \"firstInvoice\", CASE WHEN f.at IS NOT NULL THEN GREATEST(company_day(f.at) - company_day("
                + "p.\"createdAt\"), 0) END AS \"daysToFirst\","
                + " COALESCE((SELECT d.subtotal * " + SalesReportFacts.docRate("d") + " FROM \"Document\" d WHERE d.id = f.id),"
                + " (SELECT v.subtotal * " + SalesReportFacts.posRate("v") + " FROM \"Invoice\" v WHERE v.id = f.id)) AS"
                + " \"firstValue\" FROM \"Partner\" p LEFT JOIN first f ON f.\"partnerId\" = p.id WHERE p.\"organizationId\" ="
                + " ? AND p.\"isCustomer\" AND p.\"deletedAt\" IS NULL", org(), org(), org());
        SalesReportKit.apply(s, f, SalesBillingReports.CUSTOMER_SCOPE.dated("p.\"createdAt\""), true);
        Listing all = new Listing(db, s);
        Map<String, Object> t = all.totals("buying|count(x.\"firstInvoice\")", "firstValue");
        List<Map<String, Object>> rows = all.rows("x.created DESC, x.code DESC, x.id", ALL_CUSTOMERS);
        Map<String, Map<String, Object>> sold = new HashMap<>();
        facts.aggregate(Filter.of(f.from(), f.to()), Dim.CUSTOMER).forEach(r -> sold.put(str(r.get("k0")), r));
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = sold.getOrDefault(str(r.get("id")), Map.of());
            r.put("invoices", m.getOrDefault("documents", 0));
            r.put("revenue", m.getOrDefault("revenue", 0));
            route(r, "/customers/" + r.get("id"));
        }
        Report rep = table(rows, "code|Code|text", "name|Customer|text", "category|Type|text",
                "salesperson|Salesperson|text", "created|Registered|date", "firstInvoice|First purchase|date",
                "daysToFirst|Days to first sale|days", "firstValue|First purchase value|money",
                "invoices|Invoices in period|count", "revenue|Net sales in period|money").sumTotals("invoices", "revenue")
                .total("code", "Total").totals(t, "firstValue");
        rep.kpi("new", "Registered", t.get("count"), "count").kpi("buying", "Already bought", t.get("buying"), "count")
                .kpi("conversion", "Converted to buyers", pct(dec(t.get("buying")), dec(t.get("count"))), "percent")
                .kpi("revenue", "Their net sales", rep.totals.get("revenue"), "money");
        return latestOnly(rep, f).chart("bar", "label", bar("count", "Customers registered")).chartData(all.by(f.trend(),
                "x.created", f));
    }

    /** A list of customers is read whole, for the sums that come from the sales. */
    private static final int ALL_CUSTOMERS = 1_000_000;

    private static Report latestOnly(Report rep, Filter f) {
        int all = rep.rows.size();
        List<Map<String, Object>> shown = List.copyOf(SalesReportKit.top(rep.rows, f.cap()));
        rep.rows.clear();
        rep.rows.addAll(shown);
        return rep.latest(shown.size(), all);
    }

    private Report customerActivity(Filter f) {
        int days = f.days();
        LocalDate on = f.asOf();
        Sql base = new Sql("WITH " + SalesReportFacts.FIRST_SALES + ", act AS (SELECT s.\"partnerId\", max(company_day(s.at)) AS"
                + " last, count(*) AS invoices FROM sale s WHERE company_day(s.at) <= " + day(on) + " GROUP BY 1) SELECT p.id,"
                + " p.code, p.name, (SELECT c.name FROM \"PartnerCategory\" c WHERE c.id = p.\"categoryId\") AS category, "
                + SalesReportFacts.personName("p.\"salespersonId\"") + " AS salesperson, a.last AS \"lastPurchase\","
                + " COALESCE(a.invoices, 0) AS invoices, " + day(on) + " - a.last AS \"daysSince\", CASE WHEN a.last IS NULL"
                + " THEN 'never' WHEN " + day(on) + " - a.last <= " + days + " THEN 'active' WHEN " + day(on) + " - a.last <= "
                + 2L * days + " THEN 'at_risk' ELSE 'inactive' END AS status FROM \"Partner\" p LEFT JOIN act a ON"
                + " a.\"partnerId\" = p.id WHERE p.\"organizationId\" = ? AND p.\"isCustomer\" AND p.\"deletedAt\" IS NULL AND"
                + " company_day(p.\"createdAt\") <= " + day(on), org(), org(), org());
        SalesReportKit.apply(base, f.without(STATUS), SalesBillingReports.CUSTOMER_SCOPE, false);
        Listing all = new Listing(db, new Sql("SELECT y.* FROM (").add(base).add(") y WHERE 1 = 1").in("y.status",
                f.pick(STATUS)));
        List<Map<String, Object>> rows = all.rows("x.\"lastPurchase\" DESC NULLS LAST, x.name, x.id", ALL_CUSTOMERS);
        Map<String, Object> year = new HashMap<>();
        facts.aggregate(Filter.of(on.minusMonths(12).plusDays(1), on), Dim.CUSTOMER).forEach(r -> year.put(str(r.get(
                "k0")), r.get("revenue")));
        rows.forEach(r -> {
            r.put("revenue", year.getOrDefault(str(r.get("id")), 0));
            route(r, "/customers/" + r.get("id"));
        });
        Report rep = table(rows, "code|Code|text", "name|Customer|text", "category|Type|text",
                "salesperson|Salesperson|text", "lastPurchase|Last purchase|date", "daysSince|Days since|days",
                "invoices|Invoices (all time)|count", "revenue|Net sales last 12 months|money", "status|Status|status")
                .sumTotals("invoices", "revenue").total("code", "Total");
        List<Map<String, Object>> chart = new ArrayList<>();
        String[][] states = {{"active", "Active"}, {"at_risk", "At risk"}, {"inactive", "Inactive"},
            {"never", "Never bought"}};
        for (String[] s : states) {
            long n = rows.stream().filter(r -> s[0].equals(r.get("status"))).count();
            rep.kpi(s[0], s[1], n, "count");
            chart.add(Obj.of("label", s[1], "count", n));
        }
        return latestOnly(rep, f).chart("pie", "label", bar("count", "Customers")).chartData(chart)
                .note("At risk: twice as many days without a purchase as an active customer.");
    }

    private Report customerOpenOrders(Filter f) {
        Listing all = new Listing(db, orderQuery(f, " AND " + TO_DELIVER, false));
        String overdue = "overdue|count(*) FILTER (WHERE x.\"dueDate\" < " + day(f.asOf()) + ")";
        Map<String, Object> t = all.totals("total", "openValue", "remaining", overdue);
        List<Map<String, Object>> rows = all.by("x.\"partnerId\"", "customer|min(x.customer)", overdue, "remaining", "total",
                "openValue", "oldest|min(x.date)");
        rows.sort(SalesReportKit.byDesc("openValue"));
        rows.forEach(r -> {
            drill(r, "pending-deliveries", "partnerId", r.get("label") == null ? SalesReportKit.NONE : r.get("label"));
            r.put("customer", r.get("customer") == null ? "(none)" : r.get("customer"));
        });
        List<Map<String, Object>> shown = SalesReportKit.top(rows, f.cap());
        Report rep = table(shown, "customer|Customer|text", "count|Open orders|count", "overdue|Overdue|count",
                "remaining|Undelivered qty|qty", "total|Order value|money", "openValue|Open value|money",
                "oldest|Oldest order|date").total("customer", "Total").totals(t, "count", "overdue", "remaining", "total",
                        "openValue").top(shown.size(), rows.size());
        rep.kpi("customers", "Customers waiting", rows.size(), "count").kpi("orders", "Open orders", t.get("count"),
                "count").kpi("overdue", "Overdue", t.get("overdue"), "count")
                .kpi("value", "Open value", t.get("openValue"), "money");
        return whole(f, rep.chart("hbar", "customer", bar("openValue", "Open value")).chartTop(rows, "openValue", 15));
    }

    /** Stock used up by the till: what was sold there, and the ingredients of the dishes. */
    private static final String TILL_USE = "('pos_invoice', 'pos_order', 'menu_recipe', 'pos_invoice_combo',"
            + " 'pos_invoice_extra')";

    private static final Scope STOCK_SCOPE = new Scope(null).by(PRODUCT, "pr.id").by(CATEGORY, "pr.\"categoryId\"")
            .search("pr.code", "pr.name");

    private Report nonMoving(Filter f) {
        LocalDate until = f.to().plusDays(1);
        // "stockCost" is hidden from people who may not see cost
        Sql s = new Sql("""
                SELECT pr.id, pr.code, pr.name, (SELECT c.name FROM "ProductCategory" c WHERE c.id = pr."categoryId") AS category,
                       (SELECT COALESCE(um.symbol, um.name) FROM "UnitOfMeasure" um WHERE um.id = pr."uomId") AS unit,
                       GREATEST((SELECT company_day(max(d."issueDate")) FROM "DocumentLine" l JOIN "Document" d ON d.id =
                                     l."documentId" WHERE l."productId" = pr.id AND d."documentType" = 'sales_invoice'
                                    AND d.status IN ('posted', 'paid')),
                                (SELECT company_day(max(il."createdAt")) FROM "InventoryLedger" il WHERE il."productId" = pr.id
                                    AND il."quantityChange" < 0 AND il."referenceType" IN {till}),
                                (SELECT company_day(max(v."issueDate")) FROM "InvoiceItem" i JOIN "Invoice" v ON v.id =
                                     i."invoiceId" WHERE i."productId" = pr.id
                                    AND v.status IN ('posted', 'paid', 'refunded'))) AS "lastSale",
                       st.qty AS "onHand", st.value AS "stockCost"
                  FROM "Product" pr
                 CROSS JOIN LATERAL (SELECT COALESCE(sum(si.quantity), 0) AS qty,
                                            COALESCE(sum(si.quantity * COALESCE(si."runningAverageCost", 0)), 0) AS value
                         FROM "StockItem" si WHERE si."productId" = pr.id) st
                 WHERE pr."organizationId" = ? AND pr."deletedAt" IS NULL AND pr."isActive" AND pr."canBeSold"
                   AND pr."productType" <> 'service'
                   AND NOT EXISTS (SELECT 1 FROM "DocumentLine" l JOIN "Document" d ON d.id = l."documentId"
                         WHERE l."productId" = pr.id AND d."documentType" = 'sales_invoice'
                           AND d.status IN ('posted', 'paid') AND company_between(d."issueDate", ?, ?))
                   AND NOT EXISTS (SELECT 1 FROM "InvoiceItem" i JOIN "Invoice" v ON v.id = i."invoiceId"
                         WHERE i."productId" = pr.id AND v.status IN ('posted', 'paid', 'refunded')
                           AND company_between(v."issueDate", ?, ?))
                   AND NOT EXISTS (SELECT 1 FROM "InventoryLedger" il WHERE il."productId" = pr.id
                           AND il."quantityChange" < 0 AND il."referenceType" IN {till}
                           AND company_between(il."createdAt", ?, ?))""".replace("{till}", TILL_USE), org(), f.from(), until,
                f.from(), until, f.from(), until);
        SalesReportKit.apply(s, f, STOCK_SCOPE, false);
        Listing all = new Listing(db, s);
        Map<String, Object> t = all.totals("stockCost", "never|count(*) FILTER (WHERE x.\"lastSale\" IS NULL)",
                "stocked|count(*) FILTER (WHERE x.\"onHand\" > 0)");
        List<Map<String, Object>> rows = all.rows("x.\"stockCost\" DESC, x.name, x.id", f.cap());
        rows.forEach(r -> {
            // until today, like the stock beside it: the last sale may be later than a period in the past
            r.put("daysSince", SalesReportKit.daysBetween(r.get("lastSale"), BusinessZone.today()));
            route(r, "/products/" + r.get("id") + "/edit");
        });
        Report rep = table(rows, "code|Code|text", "name|Product|text", "category|Category|text", "unit|Unit|text",
                "lastSale|Last sale (ever)|date", "daysSince|Days since|days", "onHand|On hand|qty",
                "stockCost|Stock value|money").total("code", "Total").totals(t, "stockCost").first(rows.size(), count(t));
        rep.kpi("count", "Non-moving products", t.get("count"), "count").kpi("never", "Never sold", t.get("never"), "count")
                .kpi("stocked", "With stock on hand", t.get("stocked"), "count")
                .kpi("stockCost", "Stock value tied up", t.get("stockCost"), "money");
        List<Map<String, Object>> byCategory = all.by("COALESCE(x.category, '(none)')", "stockCost");
        return rep.chart("hbar", "label", bar("stockCost", "Stock value"), bar("count", "Products"))
                .chartTop(byCategory, "stockCost", 15).note("Stock on hand and its value are those of today.");
    }

    // ------------------------------------------------------------------ quotations & pipeline

    private static Sql quoteQuery(Filter f, String where, boolean period) {
        Sql s = new Sql(QUOTES, org());
        SalesReportKit.apply(s, f, QUOTE_SCOPE, period);
        return s.add(where);
    }

    /** A list of quotations: {@code register}, {@code approved}, {@code rejected}, {@code expired} or {@code pending}. */
    private Report quotes(Filter f, String where, boolean period, String variant) {
        Listing all = new Listing(db, quoteQuery(f, where, period));
        Map<String, Object> t = all.totals("subtotal", "total", "converted|count(*) FILTER (WHERE x.status = 'converted')",
                "eligible|count(*) FILTER (WHERE x.status NOT IN ('draft', 'cancelled'))");
        long count = count(t);
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        for (Map<String, Object> r : rows) {
            r.put("age", SalesReportKit.daysBetween(r.get("date"), f.asOf()));
            r.put("daysToExpiry", SalesReportKit.daysBetween(f.asOf(), r.get("validUntil")));
            route(r, "/crm/quotations/" + r.get("id"));
        }
        List<String> spec = new ArrayList<>(List.of("number|Quotation|text", "date|Date|date", "customer|Customer|text",
                "salesperson|Salesperson|text", "branch|Branch|text", "status|Status|status"));
        spec.addAll(switch (variant) {
            case "rejected" -> List.of("rejectionReason|Reason|text");
            case "expired" -> List.of("validUntil|Valid until|date");
            case "pending" -> List.of("age|Age (days)|days", "validUntil|Valid until|date", "daysToExpiry|Days to expiry|days");
            default -> List.of("validUntil|Valid until|date", "convertedNumber|Converted to|text");
        });
        spec.addAll(List.of("subtotal|Value (excl. tax)|money", "total|Total|money"));
        Report rep = table(rows, spec.toArray(String[]::new)).total("number", "Total").totals(t, "subtotal", "total")
                .latest(rows.size(), count);
        rep.kpi("count", "Quotations", count, "count").kpi("value", "Value (excl. tax)", t.get("subtotal"), "money")
                .kpi("avg", "Average value", average(t.get("subtotal"), count), "money");
        if ("register".equals(variant)) {
            rep.kpi("rate", "Conversion rate", pct(dec(t.get("converted")), dec(t.get("eligible"))), "percent");
        }
        rep = switch (variant) {
            case "rejected" -> rep.chart("hbar", "label", bar("subtotal", "Value (excl. tax)")).chartTop(all.by(
                    "COALESCE(NULLIF(trim(x.\"rejectionReason\"), ''), '(none)')", "subtotal"), "subtotal", 15);
            case "expired", "approved" -> rep.chart("hbar", "label", bar("subtotal", "Value (excl. tax)")).chartTop(all.by(
                    "COALESCE(x.customer, '(none)')", "subtotal"), "subtotal", 15);
            default -> rep.chart("pie", "label", bar("subtotal", "Value (excl. tax)")).chartData(named(all.by("x.status",
                    "subtotal")));
        };
        return whole(f, rep);
    }

    private Report conversions(Filter f) {
        Listing all = new Listing(db, quoteQuery(f, " AND q.status = 'converted'", true));
        String wait = "x.\"convertedOn\" - x.date";
        Map<String, Object> t = all.totals("total", "orderTotal", "days|round(avg(" + wait + "), 1)");
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.number DESC, x.id", f.cap());
        for (Map<String, Object> r : rows) {
            r.put("daysToConvert", SalesReportKit.daysBetween(r.get("date"), r.get("convertedOn")));
            if (r.get("orderId") == null) {
                route(r, "/crm/quotations/" + r.get("id"));
            } else {
                openOrder(r, "orderId");
            }
        }
        Report rep = table(rows, "number|Quotation|text", "date|Quoted|date", "customer|Customer|text",
                "salesperson|Salesperson|text", "total|Quoted value|money", "convertedNumber|Order|text",
                "convertedOn|Converted|date", "daysToConvert|Days to convert|days", "orderTotal|Order value|money",
                "orderStatus|Order status|status").total("number", "Total").totals(t, "total", "orderTotal")
                .latest(rows.size(), count(t));
        rep.kpi("count", "Converted quotations", t.get("count"), "count").kpi("value", "Quoted value", t.get("total"),
                "money").kpi("ordered", "Order value", t.get("orderTotal"), "money")
                .kpi("days", "Avg days to convert", t.get("days"), "days");
        return whole(f, rep.chart("combo", "label", bar("total", "Quoted value"), line("count", "Quotations"))
                .chartData(all.by(f.trend(), "x.date", f, "total")));
    }

    /** A draft is not offered yet and a cancelled quotation no longer: neither counts for a conversion rate. */
    private static final String ELIGIBLE = "pending_approval,approved,sent,accepted,converted,rejected,expired";

    private Report conversionRate(Filter f, String dimension) {
        Listing all = new Listing(db, quoteQuery(f, " AND q.status IN ('" + ELIGIBLE.replace(",", "', '") + "')", true));
        String[] sums = {"converted|count(*) FILTER (WHERE x.status = 'converted')",
            "lost|count(*) FILTER (WHERE x.status IN ('rejected', 'expired'))",
            "open|count(*) FILTER (WHERE x.status NOT IN ('converted', 'rejected', 'expired'))", "subtotal",
            "convertedValue|COALESCE(sum(x.subtotal) FILTER (WHERE x.status = 'converted'), 0)"};
        Map<String, Object> t = all.totals(sums);
        Dim dim = Dim.of(dimension, Dim.SALESPERSON);
        List<Map<String, Object>> rows;
        if (dim == Dim.MONTH) {
            rows = all.by(Bucket.MONTH, "x.date", f, sums);
        } else {
            rows = all.by(switch (dim) {
                case CUSTOMER -> "x.\"partnerId\"";
                case BRANCH -> "x.\"branchId\"";
                case TEAM -> "x.\"teamId\"";
                default -> "x.\"ownerId\"";
            }, sums);
            Map<String, String> names = facts.names(dim, rows.stream().map(r -> str(r.get("label"))).toList());
            String param = Filter.PICKS.get(dimension);
            rows.forEach(r -> {
                String id = str(r.get("label"));
                drill(r, "quotation-register", param, id == null ? SalesReportKit.NONE : id, "status", ELIGIBLE);
                r.put("label", id == null ? "(none)" : names.getOrDefault(id, id));
            });
        }
        rows.forEach(SalesDocumentReports::rates);
        List<Map<String, Object>> shown = SalesReportKit.top(rows, f.cap());
        Report rep = table(shown, "label|" + (dim == Dim.MONTH ? "Month" : dim.title()) + "|text", "count|Issued|count",
                "converted|Converted|count", "open|Open|count", "lost|Rejected / expired|count", "rate|Conversion %|percent",
                "subtotal|Quoted value|money", "convertedValue|Converted value|money", "valueRate|Value conversion %|percent")
                .total("label", "Total").totals(rates(t), "count", "converted", "open", "lost", "rate", "subtotal",
                        "convertedValue", "valueRate").top(shown.size(), rows.size());
        rep.kpi("issued", "Eligible quotations", t.get("count"), "count").kpi("converted", "Converted", t.get("converted"),
                "count").kpi("rate", "Conversion rate", t.get("rate"), "percent", "Converted ÷ eligible × 100")
                .kpi("valueRate", "Value conversion", t.get("valueRate"), "percent");
        rep.stacked("bar", "label", bar("converted", "Converted"), bar("open", "Open"), bar("lost", "Rejected / expired"));
        if (dim == Dim.MONTH) {
            rep.per(Bucket.MONTH);
        } else {
            rep.chartTop(rows, "count", 15);
        }
        return rep.note("Eligible quotations exclude drafts and cancelled quotations.");
    }

    private static Map<String, Object> rates(Map<String, Object> r) {
        r.put("rate", pct(dec(r.get("converted")), dec(r.get("count"))));
        r.put("valueRate", pct(dec(r.get("convertedValue")), dec(r.get("subtotal"))));
        return r;
    }

    private Report followUp(Filter f) {
        int days = f.days();
        LocalDate on = f.asOf();
        Listing all = new Listing(db, quoteQuery(f, " AND q.status IN ('approved', 'sent') AND (company_day(q.\"sentAt\") <= "
                + day(on.minusDays(days)) + " OR q.\"validUntil\" <= " + day(on.plusDays(days)) + ")", false));
        Map<String, Object> t = all.totals("subtotal", "expired|count(*) FILTER (WHERE x.\"validUntil\" < " + day(on) + ")");
        List<Map<String, Object>> rows = all.rows("x.\"validUntil\" NULLS LAST, x.date, x.id", f.cap());
        for (Map<String, Object> r : rows) {
            Long left = SalesReportKit.daysBetween(on, r.get("validUntil"));
            r.put("daysToExpiry", left);
            r.put("sentDays", SalesReportKit.daysBetween(r.get("sentOn"), on));
            r.put("action", left != null && left < 0 ? "Expired — renew or close" : left != null && left <= days
                    ? "Expiring — call customer" : "No response — follow up");
            route(r, "/crm/quotations/" + r.get("id"));
        }
        Report rep = table(rows, "number|Quotation|text", "date|Date|date", "customer|Customer|text",
                "salesperson|Salesperson|text", "status|Status|status", "sentDays|Days since sent|days",
                "validUntil|Valid until|date", "daysToExpiry|Days to expiry|days", "subtotal|Value (excl. tax)|money",
                "action|Next step|status").total("number", "Total").totals(t, "subtotal").first(rows.size(), count(t));
        rep.kpi("count", "Need follow-up", t.get("count"), "count").kpi("expired", "Expired", t.get("expired"), "count")
                .kpi("value", "Value at stake", t.get("subtotal"), "money");
        return whole(f, rep.chart("hbar", "label", bar("subtotal", "Value (excl. tax)")).chartTop(all.by(
                "COALESCE(x.salesperson, '(none)')", "subtotal"), "subtotal", 15));
    }

    private Report quotationValue(Filter f) {
        Listing all = new Listing(db, quoteQuery(f, "", true));
        Map<String, Object> t = all.totals("subtotal", "total");
        List<Map<String, Object>> rows = all.by("x.status", "subtotal", "total");
        rows.forEach(r -> {
            drill(r, "quotation-register", "status", r.get("label"));
            r.put("avg", average(r.get("subtotal"), count(r)));
            r.put("share", pct(dec(r.get("subtotal")), dec(t.get("subtotal"))));
        });
        t.put("avg", average(t.get("subtotal"), count(t)));
        Report rep = table(named(rows), "label|Status|status", "count|Quotations|count", "subtotal|Value (excl. tax)|money",
                "total|Value incl. tax|money", "avg|Average|money", "share|Share %|percent").total("label", "Total")
                .totals(t, "count", "subtotal", "total", "avg");
        rep.kpi("count", "Quotations", t.get("count"), "count").kpi("value", "Total quoted", t.get("subtotal"), "money")
                .kpi("avg", "Average value", t.get("avg"), "money");
        return whole(f, rep.chart("combo", "label", bar("subtotal", "Quoted value"), line("count", "Quotations"))
                .chartData(all.by(f.trend(), "x.date", f, "subtotal")));
    }

    /** Chance of deal {@code dl} at stage {@code st}, in percent, as the CRM pipeline weighs it. */
    private static final String CHANCE = "COALESCE(dl.probability, st.probability, 0)";

    private static final String DEALS = """
            SELECT dl.id, dl.name, dl.kind, round(dl.amount * fx.rate, 6) AS amount, {chance} AS probability,
                   round(dl.amount * fx.rate * {chance} / 100, 6) AS weighted, dl."expectedClose",
                   company_day(dl."lostAt") AS "lostOn", dl."lostNote",
                   COALESCE(p.name, dl."companyName", dl."contactName") AS customer, {seller} AS salesperson,
                   st.name AS stage, st.sequence AS "stageSequence", COALESCE(lr.name, 'Not recorded') AS "lostReason"
              FROM "Deal" dl
             CROSS JOIN LATERAL (SELECT {rate} AS rate) fx
              LEFT JOIN "Partner" p ON p.id = dl."partnerId"
              LEFT JOIN "CrmStage" st ON st.id = dl."stageId"
              LEFT JOIN "CrmLostReason" lr ON lr.id = dl."lostReasonId"
             WHERE dl."organizationId" = ? AND dl."deletedAt" IS NULL""".replace("{chance}", CHANCE)
            .replace("{seller}", SalesReportFacts.personName("dl.\"ownerId\"")).replace("{rate}", SalesReportFacts.dealRate(
                    "dl", "COALESCE(company_day(dl.\"wonAt\"), company_day(dl.\"lostAt\"), company_today())"));

    private static final Scope DEAL_SCOPE = new Scope(null).by(SALESPERSON, "dl.\"ownerId\"")
            .by(TEAM, "dl.\"teamId\"").by(CUSTOMER, "dl.\"partnerId\"").by(CUSTOMER_CATEGORY, "p.\"categoryId\"")
            .search("concat_ws(' ', dl.name, p.name, p.code, dl.\"companyName\", dl.\"contactName\")",
                    SalesReportFacts.personName("dl.\"ownerId\""));

    /** An open opportunity; a lead is not one yet. */
    static final String OPEN_DEAL = " AND dl.status = 'open' AND dl.kind = 'opportunity'";

    /** The deals {@code where} takes, dated by {@code at} in the period; whatever their date without it. */
    Listing deals(Filter f, String where, String at) {
        Sql s = new Sql(DEALS, org());
        SalesReportKit.apply(s, f, DEAL_SCOPE.dated(at), at != null);
        return new Listing(db, s.add(where));
    }

    private Report lostDeals(Filter f) {
        Listing all = deals(f, " AND dl.status = 'lost'", "dl.\"lostAt\"");
        Map<String, Object> t = all.totals("amount");
        List<Map<String, Object>> rows = all.rows("x.\"lostOn\" DESC, x.amount DESC NULLS LAST, x.id", f.cap());
        rows.forEach(r -> route(r, "/crm/deals/" + r.get("id")));
        Report rep = table(rows, "name|Opportunity|text", "customer|Customer|text", "salesperson|Salesperson|text",
                "stage|Stage when lost|text", "amount|Value|money", "lostOn|Lost on|date", "lostReason|Reason|text",
                "lostNote|Note|text").total("name", "Total").totals(t, "amount").latest(rows.size(), count(t));
        rep.kpi("count", "Lost opportunities", t.get("count"), "count").kpi("value", "Value lost", t.get("amount"),
                "money").kpi("avg", "Average value", average(t.get("amount"), count(t)), "money");
        return rep.chart("pie", "label", bar("amount", "Value lost"), bar("count", "Deals")).chartData(all.by(
                "x.\"lostReason\"", "amount"));
    }

    private Report pipeline(Filter f) {
        Listing all = deals(f, OPEN_DEAL, null);
        Map<String, Object> t = all.totals("amount", "weighted");
        List<Map<String, Object>> rows = all.by("COALESCE(x.stage, '(no stage)')", "sequence|min(x.\"stageSequence\")",
                "amount", "weighted", "probability|round(avg(x.probability), 1)");
        rows.sort(Comparator.comparing(r -> r.get("sequence") == null ? BigDecimal.valueOf(-1) : dec(r.get("sequence"))));
        rows.forEach(r -> route(r, "/crm/pipeline"));
        Report rep = table(rows, "label|Stage|text", "count|Deals|count", "amount|Pipeline value|money",
                "probability|Avg probability %|percent", "weighted|Weighted value|money").total("label", "Total")
                .totals(t, "count", "amount", "weighted");
        rep.kpi("deals", "Open deals", t.get("count"), "count").kpi("amount", "Pipeline value", t.get("amount"), "money")
                .kpi("weighted", "Weighted value", t.get("weighted"), "money");
        return rep.chart("bar", "label", bar("amount", "Pipeline value"), bar("weighted", "Weighted value"));
    }

    private Report opportunityForecast(Filter f) {
        LocalDate first = BusinessZone.today().withDayOfMonth(1);
        Listing all = deals(f, OPEN_DEAL, null);
        String close = "company_day(x.\"expectedClose\")";
        List<Map<String, Object>> groups = all.by("CASE WHEN x.\"expectedClose\" IS NULL OR " + close + " < " + day(first)
                + " THEN 'overdue' WHEN " + close + " >= " + day(first.plusMonths(12)) + " THEN 'later' ELSE "
                + Bucket.MONTH.sql(close) + " END", "amount", "weighted");
        Map<String, Map<String, Object>> known = new LinkedHashMap<>();
        groups.forEach(r -> known.put(str(r.get("label")), r));
        List<String> keys = new ArrayList<>(List.of("overdue"));
        keys.addAll(Bucket.MONTH.keys(first, first.plusMonths(11)));
        keys.add("later");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String k : keys) {
            Map<String, Object> r = known.getOrDefault(k, Obj.of("count", 0, "amount", 0, "weighted", 0));
            r.put("label", "overdue".equals(k) ? "Overdue / no date" : "later".equals(k) ? "Later" : k);
            rows.add(r);
        }
        Map<String, Object> t = all.totals("amount", "weighted");
        Report rep = table(rows, "label|Expected close|text", "count|Deals|count", "amount|Value|money",
                "weighted|Weighted value|money").total("label", "Total").totals(t, "count", "amount", "weighted");
        rep.kpi("deals", "Open deals", t.get("count"), "count").kpi("amount", "Open opportunity value", t.get("amount"),
                "money").kpi("weighted", "Probability-weighted", t.get("weighted"), "money");
        return rep.chart("combo", "label", bar("amount", "Value"), line("weighted", "Weighted value"));
    }

    private Report activity(Filter f) {
        String who = "COALESCE(a.\"assignedToId\", a.\"createdById\")";
        Sql s = new Sql("SELECT " + who + " AS uid, " + SalesReportFacts.personName(who) + " AS salesperson, a.type::text AS"
                + " type, a.completed FROM \"Activity\" a WHERE a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL AND a.type"
                + " <> 'deal_stage_change'", org());
        SalesReportKit.apply(s, f, new Scope("COALESCE(a.\"occurredAt\", a.\"createdAt\")").by(SALESPERSON, who), true);
        List<String> types = List.of("call", "meeting", "email", "task", "note");
        List<String> sums = new ArrayList<>(List.of("salesperson|min(x.salesperson)",
                "completed|count(*) FILTER (WHERE x.completed)", "other|count(*) FILTER (WHERE x.type NOT IN ('"
                        + String.join("', '", types) + "'))"));
        types.forEach(k -> sums.add(k + "|count(*) FILTER (WHERE x.type = '" + k + "')"));
        Listing all = new Listing(db, s);
        Map<String, Object> t = all.totals(sums.toArray(String[]::new));
        List<Map<String, Object>> rows = all.by("x.uid", sums.toArray(String[]::new));
        java.util.stream.Stream.concat(rows.stream(), java.util.stream.Stream.of(t)).forEach(r -> {
            r.put("completion", pct(dec(r.get("completed")), dec(r.get("count"))));
            r.put("salesperson", r == t ? "Total" : r.get("salesperson") == null ? "(none)" : r.get("salesperson"));
        });
        Report rep = table(rows, "salesperson|Salesperson|text", "call|Calls|count", "meeting|Meetings|count",
                "email|Emails|count", "task|Tasks|count", "note|Notes|count", "other|Other|count", "count|Total|count",
                "completion|Completed %|percent").totals(t, "salesperson", "call", "meeting", "email", "task", "note",
                        "other", "count", "completion");
        rep.kpi("total", "Activities", t.get("count"), "count").kpi("calls", "Calls", t.get("call"), "count")
                .kpi("meetings", "Meetings / visits", t.get("meeting"), "count")
                .kpi("completion", "Completed", t.get("completion"), "percent");
        return rep.stacked("bar", "salesperson", bar("call", "Calls"), bar("meeting", "Meetings"), bar("email", "Emails"),
                bar("task", "Tasks"), bar("note", "Notes"), bar("other", "Other"));
    }

    // ------------------------------------------------------------------ deliveries

    private Listing loadList(Filter f, String where, Scope scope) {
        Sql s = new Sql(LOADS, org());
        SalesReportKit.apply(s, f, scope, true);
        return new Listing(db, s.add(where).add(") y"));
    }

    private static final String ON_TIME = "onTime|count(*) FILTER (WHERE x.timing = 'on_time')";
    private static final String LATE = "late|count(*) FILTER (WHERE x.timing = 'late')";
    private static final String TRIPS = "trips|count(x.\"dispatchedOn\")";

    /** Share of the deliveries with a due date that came in time. */
    private static Object onTimeRate(Map<String, Object> r) {
        return pct(dec(r.get("onTime")), dec(r.get("onTime")).add(dec(r.get("late"))));
    }

    private Report loads(Filter f, String where, Scope scope, String variant) {
        Listing all = loadList(f, where, scope);
        Map<String, Object> t = all.totals("loadedTonnes", "tonnes", "freightAmount", "weighedNetQty", ON_TIME, LATE, TRIPS,
                "avgLate|round(avg(x.\"daysLate\"), 1)");
        List<Map<String, Object>> rows = all.rows("x.date DESC, x.code DESC, x.id", f.cap());
        rows.forEach(r -> route(r, "/fleet/delivery-orders/" + r.get("deliveryOrderId")));
        List<String> spec = new ArrayList<>(List.of("code|Load|text", "date|Date|date",
                "deliveryOrder|Delivery order|text", "orderNumber|Sales order|text", "customer|Customer|text",
                "site|Site|text", "vehicle|Vehicle|text", "driver|Driver|text"));
        spec.addAll(switch (variant) {
            case "late" -> List.of("dueDate|Due|date", "deliveredOn|Delivered|date", "daysLate|Days late|days",
                    "tonnes|Tonnes|qty", "notes|Notes|text");
            case "notes" -> List.of("deliveryNoteNumber|Delivery note|text", "deliveryNotePrints|Prints|count",
                    "loadedTonnes|Loaded t|qty", "status|Status|status");
            default -> List.of("loadedTonnes|Loaded t|qty", "tonnes|Delivered t|qty", "weighedNetQty|Weighed net|qty",
                    "freightAmount|Freight|money", "deliveredOn|Delivered|date", "timing|On time?|status",
                    "status|Status|status");
        });
        Report rep = table(rows, spec.toArray(String[]::new)).total("code", "Total").totals(t, "loadedTonnes", "tonnes",
                "freightAmount", "weighedNetQty").latest(rows.size(), count(t));
        if ("late".equals(variant)) {
            return rep.kpi("late", "Late loads", t.get("count"), "count").kpi("avgLate", "Avg days late", t.get("avgLate"),
                    "days").kpi("tonnes", "Tonnes delivered", t.get("tonnes"), "qty").chart("hbar", "label", bar("count",
                            "Late loads")).chartTop(all.by("COALESCE(x.customer, '(none)')"), "count", 15);
        }
        rep.kpi("loads", "Loads", t.get("count"), "count").kpi("trips", "Trips made", t.get("trips"), "count")
                .kpi("tonnes", "Tonnes delivered", t.get("tonnes"), "qty")
                .kpi("perTrip", "Tonnes loaded per trip", perTrip(t, "loadedTonnes"), "qty")
                .kpi("onTime", "On time", onTimeRate(t), "percent");
        return rep.chart("combo", "label", bar("loadedTonnes", "Tonnes loaded"), line("count", "Loads"))
                .chartData(all.by(f.trend(), "x.date", f, "loadedTonnes"));
    }

    private static Object perTrip(Map<String, Object> r, String key) {
        BigDecimal trips = dec(r.get("trips"));
        return trips.signum() == 0 ? null : num(dec(r.get(key)).divide(trips, 3, RoundingMode.HALF_UP));
    }

    private Report deliveryPerformance(Filter f) {
        Listing all = loadList(f, DELIVERED, DELIVERED_SCOPE);
        String[] sums = {ON_TIME, LATE, "noDue|count(*) FILTER (WHERE x.timing = 'no_due_date')", "tonnes"};
        Map<String, Object> t = all.totals(java.util.stream.Stream.concat(java.util.stream.Stream.of(sums),
                java.util.stream.Stream.of("avgLate|round(avg(x.\"daysLate\"), 1)")).toArray(String[]::new));
        List<Map<String, Object>> rows = all.by(f.bucket(), "x.\"deliveredOn\"", f, sums);
        rows.forEach(r -> r.put("onTimeRate", onTimeRate(r)));
        t.put("onTimeRate", onTimeRate(t));
        Report rep = table(rows, "label|Period|text", "count|Delivered loads|count", "onTime|On time|count",
                "late|Late|count", "noDue|No due date|count", "onTimeRate|On-time %|percent", "tonnes|Tonnes|qty")
                .total("label", "Total").totals(t, "count", "onTime", "late", "noDue", "onTimeRate", "tonnes");
        rep.kpi("delivered", "Delivered loads", t.get("count"), "count").kpi("onTime", "On-time rate", t.get("onTimeRate"),
                "percent").kpi("late", "Late loads", t.get("late"), "count")
                .kpi("avgLate", "Avg days late", t.get("avgLate"), "days");
        return rep.per(f.bucket()).stacked("bar", "label", bar("onTime", "On time"), bar("late", "Late"), bar("noDue",
                "No due date"));
    }

    /** Trips made per vehicle, driver, customer or site. */
    private Report loadGroup(Filter f, String key, String title) {
        Listing all = loadList(f, DISPATCHED, LOAD_SCOPE);
        String[] sums = {"customers|count(DISTINCT x.\"partnerId\")", TRIPS, "loadedTonnes", "tonnes", "freightAmount",
            "distanceKm", ON_TIME, LATE, "customer|min(x.customer)"};
        Map<String, Object> t = all.totals(sums);
        List<Map<String, Object>> rows = all.by(key, sums);
        boolean customers = "Customer".equals(title);
        for (Map<String, Object> r : rows) {
            String k = str(r.get("label"));
            if (k != null) {
                drill(r, "delivery-register", customers ? "partnerId" : "search", k);
            }
            r.put("label", k == null ? "(none)" : customers ? r.get("customer") : k);
        }
        java.util.stream.Stream.concat(rows.stream(), java.util.stream.Stream.of(t)).forEach(r -> {
            r.put("perTrip", perTrip(r, "loadedTonnes"));
            BigDecimal tonnes = dec(r.get("loadedTonnes"));
            r.put("freightPerTonne", tonnes.signum() == 0 ? null : money(dec(r.get("freightAmount")).divide(tonnes, 2,
                    RoundingMode.HALF_UP)));
            r.put("onTimeRate", onTimeRate(r));
        });
        rows.sort(SalesReportKit.byDesc("loadedTonnes").thenComparing(SalesReportKit.byDesc("trips")));
        List<Map<String, Object>> shown = SalesReportKit.top(rows, f.cap());
        List<String> spec = new ArrayList<>(List.of("label|" + title + "|text", "trips|Trips|count"));
        if (!customers) {
            spec.add("customers|Customers|count");
        }
        spec.addAll(List.of("loadedTonnes|Loaded t|qty", "tonnes|Delivered t|qty", "perTrip|Tonnes / trip|qty",
                "distanceKm|Distance km|number", "freightAmount|Freight|money", "freightPerTonne|Freight / t|money",
                "onTimeRate|On-time %|percent"));
        Report rep = table(shown, spec.toArray(String[]::new)).total("label", "Total").totals(t, "trips", "customers",
                "loadedTonnes", "tonnes", "perTrip", "distanceKm", "freightAmount", "freightPerTonne", "onTimeRate")
                .top(shown.size(), rows.size());
        rep.kpi("trips", "Trips made", t.get("trips"), "count").kpi("tonnes", "Tonnes delivered", t.get("tonnes"), "qty")
                .kpi("freight", "Freight", t.get("freightAmount"), "money").kpi("onTime", "On time", t.get("onTimeRate"),
                        "percent");
        return rep.chart("hbar", "label", bar("loadedTonnes", "Loaded t"), bar("trips", "Trips")).chartTop(rows, "trips",
                15);
    }
}
