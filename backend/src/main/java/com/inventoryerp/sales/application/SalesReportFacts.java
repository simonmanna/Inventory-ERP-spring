package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.dec;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesReportKit.bar;
import static com.inventoryerp.sales.application.SalesReportKit.line;
import static com.inventoryerp.sales.application.SalesReportKit.money;
import static com.inventoryerp.sales.application.SalesReportKit.num;
import static com.inventoryerp.sales.application.SalesReportKit.pct;

import com.inventoryerp.accounting.application.OrgDates;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Def;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Param;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import com.inventoryerp.sales.application.SalesReportKit.Scope;
import com.inventoryerp.sales.application.SalesReportKit.Sql;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The sales fact of the report center (ADR-S057): one row per line of a posted sales invoice or credit note (credit
 * notes negative) that posts to a revenue account, with its customer, branch, salesperson, team, channel, item, category
 * and unit, and gross / discount / net revenue / tax / cost. Cost is the actual issue cost from the inventory ledger —
 * the invoice's own issue, the delivery trips of the sales order or the till's issue for that very line — and falls back
 * to the product's cost price only where no issue exists ({@code actualCost = false}). A return takes back the cost of the
 * goods that came back to stock, as the ledger does; what the customer kept or was thrown away stays cost of sales. Every
 * report that shows revenue reads this one query, so the dashboard and the detailed reports always agree.
 *
 * <p>ADR-S094 C7 (§9): POS sales are part of the fact — each line of a posted POS invoice on its date, and each refunded
 * or voided line negative on the refund date (a write-off is a bad debt, not a sale), and each item returned at the till
 * without a receipt ({@code saleId} null: no sale is known). The channel comes from the document's source
 * ({@link #channelSql}); {@code source} tells a POS row from a document row.
 *
 * <p>§9.4: a line is a sale when it has no account of its own (it posts to its product's income account) or posts to a
 * revenue account. So menu items, the service charge and invoice lines without a product count, and advances
 * (liability) and cash rounding (expense) do not: net sales equal the ledger's sales revenue. A balance taken over from
 * other books is no sale of this company ({@link OpeningDocument}). The item of a line is its product, its menu item,
 * or a charge.
 */
@Component
public class SalesReportFacts {

    /** Grouping dimensions of the fact. */
    enum Dim {
        CUSTOMER("\"partnerId\""), PRODUCT("\"itemId\""), CATEGORY("\"categoryId\""), ITEM_TYPE("\"itemType\""),
        CUSTOMER_CATEGORY("\"customerCategoryId\""), BRANCH("\"branchId\""), SALESPERSON("\"salespersonId\""),
        TEAM("\"teamId\""), CHANNEL("channel"), PAYMENT_MODE("\"paymentMode\""), UOM("\"uomId\""),
        DOCUMENT("\"documentId\""), DAY(null), WEEK(null), MONTH(null), QUARTER(null), YEAR(null);

        final String column;

        Dim(String column) {
            this.column = column;
        }

        Bucket bucket() {
            return column == null ? Bucket.valueOf(name()) : null;
        }

        String sql() {
            return column == null ? bucket().sql("f.date") : "f." + column;
        }

        static Dim of(String v, Dim fallback) {
            if (v == null) {
                return fallback;
            }
            String n = v.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(java.util.Locale.ROOT);
            try {
                return valueOf(n);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("dimension must be one of: customer, product, category, itemType,"
                        + " customerCategory, branch, salesperson, team, channel, paymentMode, uom, day, week, month,"
                        + " quarter, year");
            }
        }

        String title() {
            return switch (this) {
                case CUSTOMER -> "Customer";
                case PRODUCT -> "Product";
                case CATEGORY -> "Product category";
                case ITEM_TYPE -> "Item type";
                case CUSTOMER_CATEGORY -> "Customer type";
                case BRANCH -> "Branch";
                case SALESPERSON -> "Salesperson";
                case TEAM -> "Sales team";
                case CHANNEL -> "Sales channel";
                case PAYMENT_MODE -> "Payment mode";
                case UOM -> "Unit";
                case DOCUMENT -> "Invoice";
                default -> "Period";
            };
        }
    }

    /** Sales channels of the measures (ADR-S094 §9.1), in display order. */
    static final Map<String, String> CHANNELS = new LinkedHashMap<>();

    static {
        CHANNELS.put("order", "Sales order");
        CHANNELS.put("direct_sale", "Direct sale"); // V852
        CHANNELS.put("pos", "Point of sale");
        CHANNELS.put("fleet", "Fleet delivery");
        CHANNELS.put("project", "Project billing");
        CHANNELS.put("fee", "Collection fee");
        CHANNELS.put("recurring", "Recurring invoice");
        CHANNELS.put("intercompany", "Intercompany");
        CHANNELS.put("counterpart", "Reversal or reissue");
        CHANNELS.put("opening", "Opening balance");
        CHANNELS.put("manual", "Manual invoice");
        CHANNELS.put("direct", "Direct invoice");
    }

    /** What was sold: goods, dishes of the till's menu, or a charge (service charge, a line without a product). */
    static final Map<String, String> ITEM_TYPES = new LinkedHashMap<>();

    /** How an invoice or a till sale is paid; {@code null} on invoices made before the mode was recorded. */
    static final Map<String, String> PAYMENT_MODES = new LinkedHashMap<>();

    static {
        ITEM_TYPES.put("product", "Products");
        ITEM_TYPES.put("menu", "Menu items");
        ITEM_TYPES.put("charge", "Charges");
        PAYMENT_MODES.put("cash", "Cash");
        PAYMENT_MODES.put("card", "Card");
        PAYMENT_MODES.put("mobile_money", "Mobile money");
        PAYMENT_MODES.put("mixed", "Mixed");
        PAYMENT_MODES.put("credit", "On credit");
    }

    /** Usual names of the pickers. */
    private static final Map<String, String> FILTER_NAMES = Map.ofEntries(Map.entry(SalesReportKit.BRANCH, "Branch"),
            Map.entry(SalesReportKit.SALESPERSON, "Salesperson"), Map.entry(SalesReportKit.TEAM, "Sales team"),
            Map.entry(SalesReportKit.CUSTOMER, "Customer"), Map.entry(SalesReportKit.CUSTOMER_CATEGORY, "Customer type"),
            Map.entry(SalesReportKit.PRODUCT, "Product"), Map.entry(SalesReportKit.CATEGORY, "Product category"),
            Map.entry(SalesReportKit.ITEM_TYPE, "Item type"), Map.entry(SalesReportKit.CHANNEL, "Sales channel"),
            Map.entry(SalesReportKit.PAYMENT_MODE, "Payment mode"), Map.entry(SalesReportKit.STATUS, "Status"));

    /** Prefix of the item key of a line that sells neither a product nor a menu item. */
    static final String CHARGE = "charge:";

    /** Branch of till sale {@code v}: its own, else that of the till session it was rung up in. */
    static final String POS_BRANCH = "COALESCE(v.\"branchId\", (SELECT cs.\"branchId\" FROM \"CashSession\" cs WHERE cs.id ="
            + " v.\"cashSessionId\"))";

    /** Till sale {@code v} was made; one that was refunded since is still a sale, its refund a line of its own. */
    static final String POS_SOLD = "v.status IN ('posted', 'paid', 'refunded')";

    /** Salesperson of till sale {@code v} to customer {@code p}: who served it, else the customer's. */
    static final String POS_SELLER = "COALESCE((SELECT u.id FROM \"User\" u WHERE u.id = v.\"waiterId\"),"
            + " p.\"salespersonId\")";

    /** Channel keys of the report center before ADR-S094 C7, still accepted in a filter. */
    static final Map<String, String> CHANNEL_ALIASES = Map.of("sales_order", "order");

    /**
     * Rate converting posted sales document {@code a} (alias of "Document") to the functional currency: its carrying
     * rate (ADR-S054, {@code DocumentFxRates}), Σ base ÷ Σ transaction amount of its live invoice or credit-note
     * journal, else its stated rate. A document created through the API stores rate 1 when no rate is stated and
     * posts at the rate table's rate, so the stated rate alone misstates it (ADR-S094 C7, R5a).
     */
    static String docRate(String a) {
        return carrying(a, a + ".id", "'invoice', 'credit_note'", a + ".\"exchangeRate\"");
    }

    /** {@link #docRate} for POS invoice {@code a} (alias of "Invoice"), from its {@code pos_invoice} journal. */
    static String posRate(String a) {
        return carrying(a, a + ".id", "'pos_invoice'", a + ".\"exchangeRate\"");
    }

    /** {@link #docRate} for POS refund {@code r} of invoice {@code v}: its own {@code pos_refund} journal, else the invoice's. */
    static String refundRate(String r, String v) {
        return carrying(v, r + ".id", "'pos_refund'", posRate(v));
    }

    private static String carrying(String a, String id, String sources, String fallback) {
        return ("(CASE WHEN %1$s.\"currencyId\" IS NULL AND %1$s.\"exchangeRate\" = 1 THEN 1 ELSE COALESCE((SELECT"
                + " sum(fj.\"baseDebit\" + fj.\"baseCredit\") / NULLIF(sum(fj.debit + fj.credit), 0) FROM \"JournalEntry\" fe"
                + " JOIN \"JournalLine\" fj ON fj.\"journalEntryId\" = fe.id WHERE fe.\"sourceType\" IN (%3$s)"
                + " AND fe.\"sourceId\" = %2$s AND fe.\"reversedEntryId\" IS NULL), %4$s) END)")
                .formatted(a, id, sources, fallback);
    }

    /**
     * Rate converting sales order or quotation {@code a} of {@code day} (a date) to the functional currency, as its
     * invoice will be: the rate it states, else the rate table's official one of that day (a stored 1 on a foreign
     * currency means none was stated, SF-14).
     */
    static String offerRate(String a, String day) {
        return tableRate(a, day, "COALESCE(" + a + ".\"exchangeRate\", 1)");
    }

    /** {@link #offerRate} for deal {@code a}, which has a currency and never a rate. */
    static String dealRate(String a, String day) {
        return tableRate(a, day, "1");
    }

    private static String tableRate(String a, String day, String stated) {
        return """
                (SELECT CASE WHEN %1$s."currencyCode" IS NULL OR %1$s."currencyCode" = og."currencyCode" THEN 1
                             WHEN %3$s <> 1 THEN %3$s
                             ELSE COALESCE((SELECT CASE WHEN cr."fromCode" = %1$s."currencyCode" THEN cr.rate ELSE 1 / cr.rate END
                                    FROM "CurrencyRate" cr
                                   WHERE (cr."organizationId" = og.id OR cr."organizationId" IS NULL) AND cr.rate > 0
                                     AND cr."rateType" = 'official' AND cr.status <> 'rejected' AND cr."asOf" < %2$s + 1
                                     AND (cr."fromCode" = %1$s."currencyCode" AND cr."toCode" = og."currencyCode"
                                          OR cr."fromCode" = og."currencyCode" AND cr."toCode" = %1$s."currencyCode")
                                   ORDER BY cr."fromCode" = %1$s."currencyCode" DESC, cr."organizationId" IS NULL,
                                            cr."asOf" DESC LIMIT 1), 1) END
                   FROM "Organization" og WHERE og.id = %1$s."organizationId")""".formatted(a, day, stated);
    }

    /** {@code sql} with each stated rate {@code d."exchangeRate"} of a sales document read as its {@link #docRate}. */
    static String atCarryingRate(String sql) {
        return atCarryingRate(sql, "d", docRate("d"));
    }

    /** {@code sql} with each {@code <alias>."exchangeRate"} (the whole alias, not a longer one) replaced by {@code rate}. */
    static String atCarryingRate(String sql, String alias, String rate) {
        return sql.replaceAll("(?<![\\w\"])" + alias + "\\.\"exchangeRate\"",
                java.util.regex.Matcher.quoteReplacement(rate));
    }

    /**
     * The channel of a sales invoice or credit note {@code d} (ADR-S094 §9.1). A credit note belongs to the channel of
     * the invoice it credits ({@code r}: that invoice's alias, joined on {@code reversedDocumentId}). Otherwise the
     * document's source decides: a Sale is {@code order}, a module source its module, a document with no module source is
     * manual (intercompany when it was mirrored to a group company), and {@code direct} is kept for a row no source was
     * ever recorded for.
     */
    static String channelSql(String d, String r) {
        return "CASE WHEN " + r + ".id IS NOT NULL THEN " + kindChannel(r) + " ELSE " + kindChannel(d) + " END";
    }

    private static String kindChannel(String a) {
        return """
                (CASE WHEN %1$s."sourceKind" = 'sale' AND EXISTS (SELECT 1 FROM "SalesOrder" so
                                WHERE so.id = %1$s."sourceId" AND so."saleType" = 'direct')
                           THEN 'direct_sale'
                      WHEN %1$s."sourceKind" IN ('sale', 'sale_down_payment', 'sale_milestone')
                           THEN 'order'
                      WHEN %1$s."sourceKind" IN ('fleet_delivery', 'fleet_charges') THEN 'fleet'
                      WHEN %1$s."sourceKind" = 'project_contract' THEN 'project'
                      WHEN %1$s."sourceKind" = 'collections_fee' THEN 'fee'
                      WHEN %1$s."sourceKind" = 'recurring' THEN 'recurring'
                      WHEN %1$s."sourceKind" = 'counterpart' THEN 'counterpart'
                      WHEN %1$s."sourceKind" = 'opening_balance' THEN 'opening'
                      WHEN EXISTS (SELECT 1 FROM "IntercompanyTransaction" x WHERE x."sourceDocumentId" = %1$s.id)
                           THEN 'intercompany'
                      WHEN %1$s."tableId" IS NOT NULL OR %1$s."sourceType" LIKE 'pos%%' THEN 'pos'
                      WHEN %1$s."sourceKind" IS NULL THEN 'direct'
                      ELSE 'manual' END)""".formatted(a);
    }

    /** Name of the person {@code id} (an SQL expression): a user, or an employee without a login. */
    static String personName(String id) {
        return "(SELECT trim(x.\"firstName\" || ' ' || COALESCE(x.\"lastName\", '')) FROM (SELECT id, \"firstName\","
                + " \"lastName\" FROM \"User\" UNION ALL SELECT id, \"firstName\", \"lastName\" FROM \"HrEmployee\") x"
                + " WHERE x.id = " + id + " LIMIT 1)";
    }

    /** Stock issues of till sales; what a void or a cancel put back is taken off the issue it reverses. */
    private static final String TILL_ISSUES = "('pos_invoice', 'pos_order', 'menu_recipe', 'pos_invoice_combo',"
            + " 'pos_invoice_extra')";

    /** {@code income}: the revenue accounts. */
    private static final String INCOME = """
            WITH income AS (SELECT a.id FROM "Account" a JOIN "AccountCategory" c ON c.id = a."categoryId"
                             WHERE a."organizationId" = ? AND c.classification = 'revenue'),
            """;

    /**
     * Issue costs: {@code ic} per invoice and product, {@code tc} per sales order
     * and product (delivery trips), {@code pl} per till line (order line or invoice line; its recipe, combo parts and
     * extras included), {@code pc} per till sale and product, for issues made before they named their line. {@code cb},
     * {@code pb} and {@code nb}: value of the goods a credit note, a till refund and a return without a receipt brought back
     * to stock, less what was thrown away there. {@code iq}: what the orders with a credit note were invoiced for.
     * {@code cq}: base quantity credited without goods coming back, by the credit notes before a line on the same invoice
     * ({@code inv}) and order ({@code ord}).
     *
     * <p>Each is MATERIALIZED, so worked out once: where Postgres expects one line and finds a thousand it would work it
     * out for each of them.
     */
    private static final String COST_CTES = """
                 ic AS MATERIALIZED (SELECT "referenceId" AS ref, "productId", sum("totalValue") / NULLIF(-sum("quantityChange"), 0)
                          AS unit, -sum("quantityChange") AS qty FROM "InventoryLedger" WHERE "organizationId" = ?
                           AND "referenceType" = 'sales_invoice' AND "quantityChange" < 0 GROUP BY 1, 2),
                 tc AS MATERIALIZED (SELECT o."sourceId" AS ref, il."productId",
                               sum(il."totalValue") FILTER (WHERE il."quantityChange" < 0)
                                   / NULLIF(-sum(il."quantityChange") FILTER (WHERE il."quantityChange" < 0), 0) AS unit,
                               -sum(il."quantityChange") AS qty
                          FROM "InventoryLedger" il JOIN "FleetLoad" t ON t.id = il."referenceId"
                          JOIN "FleetDeliveryOrder" o ON o.id = t."deliveryOrderId" AND o."sourceType" = 'sales_order'
                         WHERE il."organizationId" = ? AND il."referenceType" IN ('fleet_trip', 'fleet_trip_return')
                         GROUP BY 1, 2),
                 iq AS MATERIALIZED (SELECT y."sourceId" AS ref, x."productId", sum(x.quantity * COALESCE(x."uomFactor", 1)) AS qty
                          FROM "Document" y JOIN "DocumentLine" x ON x."documentId" = y.id AND x."productId" IS NOT NULL
                         WHERE y."organizationId" = ? AND y."documentType" = 'sales_invoice'
                           AND y."sourceType" = 'sales_order' AND y.status IN ('posted', 'paid')
                           AND y."sourceId" IN (SELECT r."sourceId" FROM "Document" c
                                                  JOIN "Document" r ON r.id = c."reversedDocumentId"
                                                 WHERE c."organizationId" = ? AND c."documentType" = 'credit_note')
                         GROUP BY 1, 2),
                 back AS MATERIALIZED (SELECT il."referenceType" AS type, il."referenceId" AS ref, il."sourceLineId" AS line,
                                 il."productId", sum(sign(il."quantityChange") * il."totalValue") AS value
                            FROM "InventoryLedger" il
                           WHERE il."organizationId" = ? AND il."referenceType" IN ('credit_note', 'sales_return', 'pos_refund',
                                 'pos_no_receipt_return')
                           GROUP BY 1, 2, 3, 4),
                 cb AS MATERIALIZED (SELECT x.doc, x."productId", sum(x.value) AS value
                          FROM (SELECT ref AS doc, "productId", value FROM back WHERE type = 'credit_note'
                                UNION ALL
                                SELECT r."creditNoteId", b."productId", b.value
                                  FROM back b JOIN "SalesReturn" r ON r.id = b.ref WHERE b.type = 'sales_return') x
                         GROUP BY 1, 2),
                 cq AS MATERIALIZED (SELECT x.id AS line, COALESCE(sum(x.quantity * COALESCE(x."uomFactor", 1)) OVER i, 0) AS inv,
                               COALESCE(sum(x.quantity * COALESCE(x."uomFactor", 1)) OVER o, 0) AS ord
                          FROM "Document" c JOIN "Document" r ON r.id = c."reversedDocumentId"
                          JOIN "DocumentLine" x ON x."documentId" = c.id AND x."productId" IS NOT NULL
                         WHERE c."organizationId" = ? AND c."documentType" = 'credit_note' AND c.status IN ('posted', 'paid')
                           AND NOT EXISTS (SELECT 1 FROM cb WHERE cb.doc = c.id AND cb."productId" = x."productId")
                        WINDOW i AS (PARTITION BY r.id, x."productId" ORDER BY c."issueDate", c."createdAt", c.id, x.id
                                     ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING),
                               o AS (PARTITION BY r."sourceId", x."productId" ORDER BY c."issueDate", c."createdAt", c.id, x.id
                                     ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING)),
                 pb AS MATERIALIZED (SELECT ref, line, sum(value) AS value FROM back WHERE type = 'pos_refund' GROUP BY 1, 2),
                 nb AS MATERIALIZED (SELECT ref, "productId", sum(value) AS value FROM back WHERE type = 'pos_no_receipt_return'
                         GROUP BY 1, 2),
                 pl AS MATERIALIZED (SELECT x.line, sum(x.cost) AS cost
                          FROM (SELECT COALESCE(il."sourceLineId", CASE WHEN il."referenceType" IN ('pos_invoice_combo',
                                                'pos_invoice_extra') THEN split_part(il."referenceId", ':', 1) END) AS line,
                                       il."totalValue" - COALESCE((SELECT sum(b."totalValue") FROM "InventoryLedger" b
                                           WHERE b."organizationId" = il."organizationId" AND b."reversesLedgerId" = il.id
                                             AND b."referenceType" IN ('pos_order_void', 'pos_order_cancel')), 0) AS cost
                                  FROM "InventoryLedger" il
                                 WHERE il."organizationId" = ? AND il."referenceType" IN %1$s
                                   AND il."quantityChange" < 0) x
                         WHERE x.line IS NOT NULL GROUP BY 1),
                 pc AS MATERIALIZED (SELECT x.ref, x."productId", sum(x.value) / NULLIF(sum(x.qty), 0) AS unit
                          FROM (SELECT il."referenceId" AS ref, il."productId", il."totalValue" AS value,
                                       -il."quantityChange" AS qty
                                  FROM "InventoryLedger" il
                                 WHERE il."organizationId" = ? AND il."referenceType" = 'pos_invoice'
                                   AND il."quantityChange" < 0
                                UNION ALL
                                SELECT v.id, il."productId", il."totalValue", -il."quantityChange"
                                  FROM "InventoryLedger" il JOIN "Invoice" v ON v."orderId" = il."referenceId"
                                 WHERE il."organizationId" = ? AND il."referenceType" = 'pos_order'
                                   AND il."quantityChange" < 0) x
                         GROUP BY 1, 2),
            """.formatted(TILL_ISSUES);

    /** Line {@code %1$s} posts to revenue: on its own account, or on its product's income account when it has none. */
    private static String isSale(String line) {
        return "(%1$s.\"accountId\" IS NULL OR %1$s.\"accountId\" IN (SELECT id FROM income))".formatted(line);
    }

    /**
     * Discount of line {@code l}, net of tax: from its net amount {@code net} and discount %. A line given away in full
     * has no net amount, so its discount is its price ({@code quantity} × unit price, less the tax inside it).
     */
    private static String discount(String l, String net, String quantity) {
        return """
                (CASE WHEN %1$s."discountPercent" > 0 AND %1$s."discountPercent" < 100
                           THEN %2$s * %1$s."discountPercent" / (100 - %1$s."discountPercent")
                      WHEN %1$s."discountPercent" >= 100
                           THEN %3$s * %1$s."unitPrice" / (1 + CASE WHEN %1$s."taxInclusive" THEN COALESCE((SELECT tx.rate
                                    FROM "Tax" tx WHERE tx.id = %1$s."taxId"), 0) / 100 ELSE 0 END)
                      ELSE 0 END)""".formatted(l, net, quantity);
    }

    /** Issue cost of one sold unit of till line {@code i} of sale {@code v}. */
    private static final String POS_COST = "COALESCE(pl.cost / NULLIF(i.quantity, 0), pi.cost / NULLIF(i.quantity, 0),"
            + " pc.unit * COALESCE(i.\"uomFactor\", 1), pr.\"costPrice\" * COALESCE(i.\"uomFactor\", 1), 0)";

    private static final String POS_ISSUED = "(pl.line IS NOT NULL OR pi.line IS NOT NULL OR pc.unit IS NOT NULL)";

    /** The issue cost is known; a charge has none to know. */
    private static final String POS_COSTED = "(" + POS_ISSUED + " OR (i.\"productId\" IS NULL AND i.\"menuItemId\" IS"
            + " NULL))";

    /**
     * Cost of document line {@code l} of base quantity {@code bq.n}, and whether it is the issue's own. A credit note takes
     * back the value of the goods that came back for it. When none did, the customer kept them and their cost stays, but
     * for what was invoiced and never left stock, which the first credit notes take back.
     */
    private static final String DOC_COST = """
            (CASE WHEN sg.s > 0 THEN bq.n * COALESCE(ic.unit, tc.unit, pr."costPrice", 0)
                 WHEN cb.value IS NOT NULL THEN -cb.value * bq.n / NULLIF((SELECT sum(x.quantity
                      * COALESCE(x."uomFactor", 1)) FROM "DocumentLine" x WHERE x."documentId" = d.id
                        AND x."productId" = l."productId"), 0)
                 WHEN ic.unit IS NULL AND tc.unit IS NULL AND (rd.id IS NOT NULL OR pr."trackInventory" IS NOT TRUE)
                      THEN -bq.n * COALESCE(pr."costPrice", 0)
                 ELSE -COALESCE(ic.unit, tc.unit, 0) * LEAST(bq.n, GREATEST(0, CASE WHEN ic.unit IS NOT NULL
                      THEN (SELECT sum(x.quantity * COALESCE(x."uomFactor", 1)) FROM "DocumentLine" x
                             WHERE x."documentId" = rd.id AND x."productId" = l."productId") - ic.qty - COALESCE(cq.inv, 0)
                      ELSE iq.qty - tc.qty - COALESCE(cq.ord, 0) END)) END) AS cost,
                   (ic.unit IS NOT NULL OR tc.unit IS NOT NULL OR sg.s < 0 AND cb.value IS NOT NULL
                        OR (l."productId" IS NULL AND l."menuItemId" IS NULL)) AS "actualCost",""";

    /** {@link #DOC_COST} of till line {@code i}. */
    private static final String TILL_COST = "i.quantity * " + POS_COST + ", " + POS_COSTED + ",";

    /** {@link #DOC_COST} of a till refund {@code r}: the goods that came back to stock. */
    private static final String REFUND_COST = "-(CASE WHEN " + POS_ISSUED + " OR r.\"stockDisposition\" <> 'restock' THEN"
            + " COALESCE(pb.value, 0) ELSE rq.qty * " + POS_COST + " END), (" + POS_COSTED
            + " OR r.\"stockDisposition\" <> 'restock'),";

    /** {@link #DOC_COST} of a return without a receipt {@code n}. */
    private static final String NO_RECEIPT_COST = "-COALESCE(nb.value * n.\"baseQty\" / NULLIF(sum(n.\"baseQty\") OVER"
            + " (PARTITION BY n.id, n.\"productId\"), 0), 0), true,";

    /** Base units in one {@code uom} of product {@code pr}: its own pack size, else what the two units measure. */
    private static String perUnit(String uom) {
        return ("COALESCE((SELECT pu.factor FROM \"ProductUom\" pu WHERE pu.\"organizationId\" = pr.\"organizationId\" AND"
                + " pu.\"productId\" = pr.id AND pu.\"uomId\" = %1$s), (SELECT su.factor / NULLIF(bu.factor, 0) FROM"
                + " \"UnitOfMeasure\" su JOIN \"UnitOfMeasure\" bu ON bu.id = pr.\"uomId\" WHERE su.id = %1$s), 1)")
                .formatted(uom);
    }

    /**
     * Items returned at the till without a receipt, one row each: {@code id, number, at, "partnerId", "branchId", "refundTo",
     * reason, "productId", description, "uomId", qty, "baseQty", restocked, price, net, tax}. No sale is known, so none is
     * reversed.
     */
    static final String NO_RECEIPT = """
            (SELECT n.id, n."organizationId", n.number, n."createdAt" AS at, n."partnerId", cs."branchId", n."refundTo",
                    n.reason, e ->> 'productId' AS "productId", e ->> 'description' AS description, e ->> 'uomId' AS "uomId",
                    (e ->> 'quantity')::numeric AS qty, (e ->> 'quantity')::numeric * {perUnit} AS "baseQty",
                    n."stockDisposition" = 'restock' AS restocked, (e ->> 'unitPrice')::numeric AS price,
                    COALESCE((e ->> 'net')::numeric, 0) AS net, COALESCE((e ->> 'tax')::numeric, 0) AS tax
               FROM "PosNoReceiptReturn" n CROSS JOIN LATERAL jsonb_array_elements(n.items) e
               LEFT JOIN "CashSession" cs ON cs.id = n."cashSessionId"
               LEFT JOIN "Product" pr ON pr.id = e ->> 'productId')""".replace("{perUnit}", perUnit("e ->> 'uomId'"));

    /** Item, category and unit columns of line {@code l} with product {@code pr} and menu item {@code mi}. */
    private static String item(String l, String kind) {
        return """
                %1$s."productId", COALESCE(%1$s."productId", %1$s."menuItemId", '%3$s' || %2$s) AS "itemId",
                CASE WHEN %1$s."productId" IS NOT NULL THEN 'product' WHEN %1$s."menuItemId" IS NOT NULL THEN 'menu'
                     ELSE 'charge' END AS "itemType",
                COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, mi.name, NULLIF(%1$s.description, ''),
                    'Charge') AS "itemName",
                COALESCE(pr."categoryId", mi."categoryId") AS "categoryId",
                COALESCE(%1$s."uomId", pr."salesUomId", pr."uomId") AS "uomId\"""".formatted(l, kind, CHARGE);
    }

    /**
     * Joins of till line {@code i} of sale {@code v}: customer, till session, who served, item and issue costs.
     * {@link #POS_BRANCH} and {@link #POS_SELLER} would look the session and the person up again for each line.
     */
    private static final String POS_JOINS = """
              LEFT JOIN "Partner" p ON p.id = v."partnerId"
              LEFT JOIN "CashSession" vs ON vs.id = v."cashSessionId"
              LEFT JOIN "User" vu ON vu.id = v."waiterId"
              LEFT JOIN "Product" pr ON pr.id = i."productId"
              LEFT JOIN "MenuItem" mi ON mi.id = i."menuItemId"
              LEFT JOIN pl ON pl.line = i."orderItemId"
              LEFT JOIN pl pi ON pi.line = i.id
              LEFT JOIN pc ON pc.ref = v.id AND pc."productId" = i."productId"
            """;

    private static final String POS_TEXT = "concat_ws(' ', v.\"invoiceNumber\", v.reference, p.name, p.code, pr.code, pr.name,"
            + " mi.name, i.description)";

    private static final String NO_RECEIPT_TEXT = "concat_ws(' ', n.number, p.name, p.code, pr.code, pr.name,"
            + " n.description)";

    /** Base quantity of a line; a charge is not a quantity of anything. */
    private static String baseQty(String l, String quantity) {
        return ("(CASE WHEN %1$s.\"productId\" IS NULL AND %1$s.\"menuItemId\" IS NULL THEN 0"
                + " ELSE %2$s * COALESCE(%1$s.\"uomFactor\", 1) END)").formatted(l, quantity);
    }

    /** A join with one of the {@link #COST_CTES}, on a line of its own. */
    private static final Pattern COST_JOIN = Pattern.compile("(?m)^ *LEFT JOIN (ic|tc|iq|cb|cq|pl|pc|pb|nb) .*\\R");

    /**
     * The four kinds of line. Their columns have the same types in each of them, literals included ({@code 0::numeric}):
     * only then does Postgres leave out the columns and joins a query has no use for, which halves its time.
     */
    private static final String FACT = " fact AS (\n" + """
            SELECT d.id AS "documentId", d.id AS "saleId", d."documentNumber" AS number, d."documentType" AS type,
                   company_day(d."issueDate") AS date, d."partnerId", p."categoryId" AS "customerCategoryId",
                   COALESCE(d."branchId", rd."branchId", so."branchId", rso."branchId") AS "branchId",
                   COALESCE(d."salespersonId", so."ownerId", rd."salespersonId", rso."ownerId", p."salespersonId")
                        AS "salespersonId",
                   COALESCE(so."teamId", rso."teamId", p."salesTeamId") AS "teamId", COALESCE(so.id, rso.id) AS "orderId",
                   {docItem},
                   {channel} AS channel, COALESCE(d."paymentMode", rd."paymentMode")::text AS "paymentMode",
                   sg.s * l.quantity AS quantity, {docBaseQty} AS "baseQty",
                   sg.s * l.subtotal * fx.rate AS revenue,
                   sg.s * {docDiscount} * fx.rate AS discount,
                   sg.s * COALESCE(l."taxAmount", 0) * fx.rate AS tax,
                   {docCost}
                   COALESCE(l."discountPercent", 0) AS "discountPercent", l."unitPrice" * fx.rate AS "unitPrice",
                   pr."salesPrice" AS "listPrice", 'document' AS source,
                   concat_ws(' ', d."documentNumber", d.reference, COALESCE(so.number, rso.number), p.name, p.code, pr.code,
                             pr.name, mi.name, l.description) AS text
              FROM "DocumentLine" l JOIN "Document" d ON d.id = l."documentId"
             CROSS JOIN LATERAL (SELECT CASE WHEN d."documentType" = 'credit_note' THEN -1 ELSE 1 END AS s) sg
             CROSS JOIN LATERAL (SELECT {docRate} AS rate) fx
             CROSS JOIN LATERAL (SELECT l.quantity * COALESCE(l."uomFactor", 1) AS n) bq
              LEFT JOIN "Partner" p ON p.id = d."partnerId"
              LEFT JOIN "Product" pr ON pr.id = l."productId"
              LEFT JOIN "MenuItem" mi ON mi.id = l."menuItemId"
              LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
              LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
              LEFT JOIN "SalesOrder" rso ON rd."sourceType" = 'sales_order' AND rso.id = rd."sourceId"
              LEFT JOIN ic ON ic.ref = COALESCE(rd.id, d.id) AND ic."productId" = l."productId"
              LEFT JOIN tc ON tc.ref = COALESCE(so.id, rso.id) AND tc."productId" = l."productId"
              LEFT JOIN iq ON iq.ref = rso.id AND iq."productId" = l."productId"
              LEFT JOIN cb ON cb.doc = d.id AND cb."productId" = l."productId"
              LEFT JOIN cq ON cq.line = l.id
             WHERE d."organizationId" = ? AND d."documentType" IN ('sales_invoice', 'credit_note')
               AND d.status IN ('posted', 'paid') AND {docSale} AND {docOwn}
               AND company_between(d."issueDate", ?, ?)
            UNION ALL
            SELECT v.id, v.id, v."invoiceNumber", 'sales_invoice'::"DocumentType", company_day(v."issueDate"), v."partnerId",
                   p."categoryId", {posBranch}, {posSeller}, p."salesTeamId", NULL,
                   {posItem}, 'pos', v."paymentMode"::text, i.quantity, {posBaseQty},
                   i.subtotal * fx.rate, {posDiscount} * fx.rate, COALESCE(i."taxAmount", 0) * fx.rate,
                   {tillCost}
                   COALESCE(i."discountPercent", 0), i."unitPrice" * fx.rate, pr."salesPrice", 'pos', {posText}
              FROM "InvoiceItem" i JOIN "Invoice" v ON v.id = i."invoiceId"
             CROSS JOIN LATERAL (SELECT {posRate} AS rate) fx
            {posJoins} WHERE v."organizationId" = ? AND {posSold} AND {posSale} AND company_between(v."issueDate", ?, ?)
            UNION ALL
            SELECT r.id, v.id, v."invoiceNumber", 'credit_note'::"DocumentType", company_day(r."createdAt"), v."partnerId",
                   p."categoryId", {posBranch}, {posSeller}, p."salesTeamId", NULL,
                   {posItem}, 'pos', v."paymentMode"::text, -rq.qty, -{refundBaseQty},
                   -rq.sub * fx.rate, -{refundDiscount} * fx.rate, -rq.tax * fx.rate,
                   {refundCost}
                   COALESCE(i."discountPercent", 0), i."unitPrice" * fx.rate, pr."salesPrice", 'pos', {posText}
              FROM "PosRefund" r JOIN "Invoice" v ON v.id = r."invoiceId"
             CROSS JOIN LATERAL (SELECT {refundRate} AS rate) fx
             CROSS JOIN LATERAL (SELECT e ->> 'lineId' AS line, COALESCE((e ->> 'quantity')::numeric, 0) AS qty,
                                        COALESCE((e ->> 'subtotal')::numeric, 0) AS sub,
                                        COALESCE((e ->> 'taxAmount')::numeric, 0) AS tax
                                   FROM jsonb_array_elements(r.items::jsonb) e) rq
              JOIN "InvoiceItem" i ON i.id = rq.line
              LEFT JOIN pb ON pb.ref = r.id AND pb.line = i.id
            {posJoins} WHERE r."organizationId" = ? AND {posSale} AND company_between(r."createdAt", ?, ?)
            UNION ALL
            SELECT n.id, NULL, n.number, 'credit_note'::"DocumentType", company_day(n.at), n."partnerId",
                   p."categoryId", n."branchId", p."salespersonId", p."salesTeamId", NULL,
                   n."productId", COALESCE(n."productId", '{charge}other'), 'product',
                   COALESCE(NULLIF(pr.code, '') || ' · ', '') || COALESCE(pr.name, n.description), pr."categoryId",
                   COALESCE(n."uomId", pr."uomId"), 'pos', CASE n."refundTo" WHEN 'cash' THEN 'cash' END,
                   -n.qty, -n."baseQty", -n.net, 0::numeric, -n.tax,
                   {noReceiptCost}
                   0::numeric, n.price, pr."salesPrice", 'pos',
                   {noReceiptText}
              FROM {noReceipt} n
              LEFT JOIN "Partner" p ON p.id = n."partnerId"
              LEFT JOIN "Product" pr ON pr.id = n."productId"
              LEFT JOIN nb ON nb.ref = n.id AND nb."productId" = n."productId"
             WHERE n."organizationId" = ? AND company_between(n.at, ?, ?))
            """.replace("{docItem}", item("l", "'other'")).replace("{channel}", channelSql("d", "rd"))
            .replace("{docBaseQty}", baseQty("l", "sg.s * l.quantity"))
            .replace("{docDiscount}", discount("l", "l.subtotal", "l.quantity")).replace("{docRate}", docRate("d"))
            .replace("{docSale}", isSale("l")).replace("{docOwn}", OpeningDocument.not("d"))
            .replace("{posBranch}", "COALESCE(v.\"branchId\", vs.\"branchId\")")
            .replace("{posSeller}", "COALESCE(vu.id, p.\"salespersonId\")")
            .replace("{posItem}", item("i", "COALESCE(i.\"lineKind\", 'other')"))
            .replace("{posBaseQty}", baseQty("i", "i.quantity"))
            .replace("{refundBaseQty}", baseQty("i", "rq.qty"))
            .replace("{posDiscount}", discount("i", "i.subtotal", "i.quantity"))
            .replace("{refundDiscount}", discount("i", "rq.sub", "rq.qty"))
            .replace("{noReceipt}", NO_RECEIPT).replace("{charge}", CHARGE).replace("{posText}", POS_TEXT)
            .replace("{noReceiptText}", NO_RECEIPT_TEXT)
            .replace("{posRate}", posRate("v"))
            .replace("{refundRate}", refundRate("r", "v")).replace("{posJoins}", POS_JOINS)
            .replace("{posSale}", isSale("i")).replace("{posSold}", POS_SOLD);

    /** {@link #FACT} with what the goods cost. */
    private static final String COSTED_FACT = FACT.replace("{docCost}", DOC_COST).replace("{tillCost}", TILL_COST)
            .replace("{refundCost}", REFUND_COST).replace("{noReceiptCost}", NO_RECEIPT_COST);

    /** Trading day of till sale {@code v}, as the POS reports count it: from 06:00 to 06:00. */
    private static final String TILL_DAY = "COALESCE(v.\"businessDate\", company_day(v.\"issueDate\"))";

    /** {@link #TILL_DAY} of what else happened at a till at {@code %s}. */
    private static final String TILL_AT = "%s - interval '" + OrgDates.TRADING_DAY_START_HOUR + " hours'";

    /**
     * {@link #COSTED_FACT} of the tills alone, on their trading days, with the price list of the sale (ADR-S113): a
     * refund has the one of its sale, a return without a receipt belongs to no sale and has none.
     */
    private static final String TILL_FACT = tillFact();

    private static String tillFact() {
        String[] kinds = COSTED_FACT.split("(?m)^UNION ALL\\R");
        if (kinds.length != 4) {
            throw new IllegalStateException("The sales fact has " + kinds.length + " kinds of line, not 4");
        }
        String tills = String.join("UNION ALL\n", kinds[1], kinds[2], kinds[3])
                .replace(POS_TEXT, POS_TEXT + ", v.\"pricelistId\"")
                .replace(NO_RECEIPT_TEXT, NO_RECEIPT_TEXT + ", NULL::text")
                .replace("company_day(v.\"issueDate\")", TILL_DAY)
                .replace("company_between(v.\"issueDate\", ?, ?)", "v.\"orderId\" IS NOT NULL AND " + TILL_DAY + " >= ? AND "
                        + TILL_DAY + " < ?");
        for (String at : List.of("r.\"createdAt\"", "n.at")) {
            String shifted = TILL_AT.formatted(at);
            tills = tills.replace("company_day(" + at + ")", "company_day(" + shifted + ")")
                    .replace("company_between(" + at + ",", "company_between(" + shifted + ",");
        }
        // the first kind of line, which is not here, names the columns
        return " fact (\"documentId\", \"saleId\", number, type, date, \"partnerId\", \"customerCategoryId\", \"branchId\","
                + " \"salespersonId\", \"teamId\", \"orderId\", \"productId\", \"itemId\", \"itemType\", \"itemName\","
                + " \"categoryId\", \"uomId\", channel, \"paymentMode\", quantity, \"baseQty\", revenue, discount, tax, cost,"
                + " \"actualCost\", \"discountPercent\", \"unitPrice\", \"listPrice\", source, text, \"pricelistId\")"
                + " AS (\n" + tills;
    }

    /** {@link #FACT} without {@code cost} and {@code "actualCost"}: it reads no stock ledger, and takes half the time. */
    private static final String PLAIN_FACT = COST_JOIN.matcher(FACT).replaceAll("").replaceAll(
            "\\{(doc|till|refund|noReceipt)Cost}", "");

    /**
     * Quantities add up in each product's base unit, so cartons and pieces of one product can be summed;
     * {@code soldQty} is in the units the lines were sold in. {@code customers} are those who bought: a return alone makes
     * nobody one. A line counts as discounted from 0.05 %: less than that is what is left of splitting a bill.
     */
    private static final String MEASURES = """
             sum(f."baseQty") AS quantity, sum(f."baseQty") AS "baseQty", sum(f.quantity) AS "soldQty",
             sum(f.revenue) AS revenue,
             sum(f.discount) AS discount, sum(f.tax) AS tax, sum(f.cost) AS cost,
             count(DISTINCT f."documentId") FILTER (WHERE f.type = 'sales_invoice') AS documents,
             count(DISTINCT f."documentId") FILTER (WHERE f.type = 'credit_note') AS "creditNotes",
             COALESCE(-sum(f.revenue) FILTER (WHERE f.type = 'credit_note'), 0) AS returns,
             count(DISTINCT f."partnerId") FILTER (WHERE f.type = 'sales_invoice') AS customers, count(*) AS lines,
             count(*) FILTER (WHERE f."actualCost") AS "actualLines",
             min(f.date) FILTER (WHERE f.type = 'sales_invoice') AS "firstDate",
             max(f.date) FILTER (WHERE f.type = 'sales_invoice') AS "lastDate",
             max(f."discountPercent") AS "maxDiscountPercent",
             count(*) FILTER (WHERE f."discountPercent" >= 0.05) AS "discountedLines"
            """;

    /** What the shared filter means on the fact. */
    private static final Scope SCOPE = new Scope(null).by(SalesReportKit.BRANCH, "f.\"branchId\"")
            .by(SalesReportKit.SALESPERSON, "f.\"salespersonId\"").by(SalesReportKit.TEAM, "f.\"teamId\"")
            .by(SalesReportKit.CUSTOMER, "f.\"partnerId\"")
            .by(SalesReportKit.CUSTOMER_CATEGORY, "f.\"customerCategoryId\"")
            .by(SalesReportKit.PRODUCT, "f.\"itemId\"").by(SalesReportKit.CATEGORY, "f.\"categoryId\"")
            .by(SalesReportKit.ITEM_TYPE, "f.\"itemType\"").by(SalesReportKit.CHANNEL, "f.channel")
            .by(SalesReportKit.PAYMENT_MODE, "f.\"paymentMode\"")
            .search("f.text", personName("f.\"salespersonId\""));

    /**
     * Every invoice and till sale ({@code sale}: {@code "partnerId", at, made, id, "branchId", sp, team}). A balance taken over
     * from another system is no sale. Parameters: the organization, twice. A query that reads it once must not define
     * {@code first} as well: two readers make Postgres write out all the sales before it looks for those of one customer.
     */
    static final String SALES = """
            sale AS (
                SELECT d."partnerId", d."issueDate" AS at, d."createdAt" AS made, d.id,
                       COALESCE(d."branchId", so."branchId") AS "branchId",
                       COALESCE(d."salespersonId", so."ownerId", p."salespersonId") AS sp,
                       COALESCE(so."teamId", p."salesTeamId") AS team
                  FROM "Document" d
                  JOIN "Partner" p ON p.id = d."partnerId"
                  LEFT JOIN "SalesOrder" so ON d."sourceType" = 'sales_order' AND so.id = d."sourceId"
                 WHERE d."organizationId" = ? AND d."documentType" = 'sales_invoice' AND d.status IN ('posted', 'paid')
                   AND d."sourceKind" IS DISTINCT FROM 'opening_balance'
                UNION ALL
                SELECT v."partnerId", v."issueDate", v."createdAt", v.id, %1$s, %2$s, p."salesTeamId"
                  FROM "Invoice" v JOIN "Partner" p ON p.id = v."partnerId"
                 WHERE v."organizationId" = ? AND %3$s)""".formatted(POS_BRANCH, POS_SELLER, POS_SOLD);

    /**
     * {@link #SALES} and each customer's first one ({@code first}, the same columns): a new customer is one whose first sale
     * falls in the period. An office invoice carries a day and no time, so on the same day the sale that was entered first is
     * the first one. Parameters: the organization, twice.
     */
    static final String FIRST_SALES = SALES + """
            ,
            first AS (SELECT DISTINCT ON ("partnerId") * FROM sale ORDER BY "partnerId", company_day(at), made, id)
            """;

    /**
     * The first sale {@code f} of customer {@code p} makes a new customer: not the walk-in customer, and nobody taken over
     * with an opening balance. Parameter: {@link SalesOrderService#WALK_IN_CODE}.
     */
    static final String IS_NEW = """
             p.code IS DISTINCT FROM ? AND NOT EXISTS (SELECT 1 FROM "Document" o WHERE o."partnerId" = f."partnerId"
                AND o."organizationId" = p."organizationId" AND o."sourceKind" = 'opening_balance'
                AND o.status <> 'cancelled')""";

    /** What the shared filter means on a customer's first sale. */
    static final Scope FIRST_SCOPE = new Scope("f.at").by(SalesReportKit.BRANCH, "f.\"branchId\"")
            .by(SalesReportKit.SALESPERSON, "f.sp").by(SalesReportKit.TEAM, "f.team").by(SalesReportKit.CUSTOMER, "p.id")
            .by(SalesReportKit.CUSTOMER_CATEGORY, "p.\"categoryId\"");

    private final SalesDb db;

    public SalesReportFacts(SalesDb db) {
        this.db = db;
    }

    /** {@code select} over the new customers {@code p} of the period and the first sale {@code f} of each. */
    static Sql newCustomers(Filter f, String select) {
        Sql s = new Sql("WITH " + FIRST_SALES + select + " FROM first f JOIN \"Partner\" p ON p.id = f.\"partnerId\" WHERE "
                + IS_NEW, org(), org(), SalesOrderService.WALK_IN_CODE);
        SalesReportKit.apply(s, f.within(FIRST_SCOPE).withoutSearch(), FIRST_SCOPE, true);
        return s;
    }

    /** The day of the first sale ever, or null. */
    java.time.LocalDate firstSale() {
        return SalesReportKit.asDate(db.row("WITH " + FIRST_SALES + " SELECT min(company_day(at)) AS day FROM first", org(),
                org()).get("day"));
    }

    /** {@code WITH … fact AS (…)} for {@code [from, to]} with the shared filter in the outer WHERE. */
    Sql base(Filter f, String select) {
        return base(f, select, INCOME + COST_CTES, COSTED_FACT);
    }

    /** {@link #base} for a query without {@code cost} and {@code "actualCost"}, which the fact does not have here. */
    Sql plain(Filter f, String select) {
        return base(f, select, INCOME, PLAIN_FACT);
    }

    /** {@link #base} for the sales and returns of the tills alone, each on the trading day the POS reports show it on. */
    Sql tills(Filter f, String select) {
        LocalDate end = f.to().plusDays(1);
        Sql s = Sql.ofOrganization(INCOME + COST_CTES).add(TILL_FACT + select + " FROM fact f WHERE 1 = 1", org(), f.from(),
                end, org(), f.from(), end, org(), f.from(), end);
        SalesReportKit.apply(s, f, SCOPE, false);
        return s;
    }

    private static Sql base(Filter f, String select, String with, String fact) {
        LocalDate end = f.to().plusDays(1);
        Sql s = Sql.ofOrganization(with).add(fact + select + " FROM fact f WHERE 1 = 1", org(), f.from(), end, org(),
                f.from(), end, org(), f.from(), end, org(), f.from(), end);
        SalesReportKit.apply(s, f, SCOPE, false);
        return s;
    }

    /** Raw fact lines for the detail reports, the first {@code cap} of {@code order}. */
    List<Map<String, Object>> lines(Filter f, String extraWhere, String order, int cap) {
        // the lines of one invoice always come in the same order
        Sql s = base(f, "SELECT f.*").add(extraWhere == null ? "" : extraWhere).add(" ORDER BY " + order
                + ", f.\"documentId\", f.\"itemId\", f.quantity DESC, f.revenue DESC LIMIT ?", cap);
        List<Map<String, Object>> rows = db.rows(s.toString(), s.params);
        rows.forEach(r -> r.remove("text"));
        return rows;
    }

    /** Where the document of a fact line opens; a return without a receipt has no page. */
    static String routeOf(Map<String, Object> line) {
        return line.get("saleId") == null ? null : "pos".equals(line.get("source")) ? "/pos/receipts/" + line.get("saleId")
                : ("credit_note".equals(line.get("type")) ? "/credit-notes/" : "/invoices/") + line.get("documentId");
    }

    /** Measures grouped by up to two dimensions ({@code k0}, {@code k1}); no dimension = one total row. */
    List<Map<String, Object>> aggregate(Filter f, Dim... dims) {
        return aggregateWhere(f, null, dims);
    }

    /** {@link #aggregate} restricted by an extra predicate on the fact ({@code " AND f.type = 'credit_note'"}). */
    List<Map<String, Object>> aggregateWhere(Filter f, String where, Dim... dims) {
        StringBuilder sel = new StringBuilder("SELECT ");
        for (int i = 0; i < dims.length; i++) {
            sel.append(dims[i].sql()).append(" AS k").append(i).append(", ");
        }
        sel.append(MEASURES);
        Sql s = base(f, sel.toString());
        if (where != null) {
            s.add(where);
        }
        if (dims.length > 0) {
            s.add(" GROUP BY ");
            for (int i = 0; i < dims.length; i++) {
                s.add((i > 0 ? ", " : "") + (i + 1));
            }
        }
        List<Map<String, Object>> rows = db.rows(s.toString(), s.params);
        for (Map<String, Object> r : rows) {
            enrich(r);
        }
        for (int i = 0; i < dims.length; i++) {
            label(rows, dims[i], "k" + i, "label" + (i == 0 ? "" : String.valueOf(i)));
        }
        return rows;
    }

    /** Measures by some dimensions ({@code rows}) and of the same lines together ({@code total}). */
    record Split(List<Map<String, Object>> rows, Map<String, Object> total) {}

    /** {@link #aggregate} and {@link #totals} in one read of the fact. */
    Split split(Filter f, Dim... dims) {
        return splitWhere(f, null, dims);
    }

    /** {@link #split} restricted by an extra predicate on the fact. */
    Split splitWhere(Filter f, String where, Dim... dims) {
        Map<List<Dim>, List<Map<String, Object>>> r = read(f, where, List.of(List.of(dims), List.of()));
        return new Split(r.get(List.of(dims)), r.get(List.of()).getFirst());
    }

    /** The measures by each of {@code dims}, and the total under {@code null}, in one read of the fact. */
    Map<Dim, List<Map<String, Object>>> aggregateEach(Filter f, Dim... dims) {
        List<List<Dim>> sets = new ArrayList<>();
        for (Dim d : dims) {
            sets.add(List.of(d));
        }
        sets.add(List.of());
        Map<Dim, List<Map<String, Object>>> out = new LinkedHashMap<>();
        read(f, null, sets).forEach((set, rows) -> out.put(set.isEmpty() ? null : set.getFirst(), rows));
        return out;
    }

    /**
     * The measures by each of {@code sets} of dimensions ({@code k0}, {@code k1}, ... with their labels) in one read of the
     * fact; the empty set is one row, the total. A table, its total and its chart read together take little longer than
     * the table alone.
     */
    Map<List<Dim>, List<Map<String, Object>>> read(Filter f, String where, List<List<Dim>> sets) {
        List<Dim> dims = sets.stream().flatMap(List::stream).distinct().toList();
        StringBuilder sel = new StringBuilder("SELECT ");
        for (int i = 0; i < dims.size(); i++) {
            sel.append(dims.get(i).sql()).append(" AS d").append(i).append(", ");
        }
        // a bit per dimension, the first one highest: set when a row is not split by it
        sel.append("GROUPING(").append(sql(dims)).append(") AS g, ");
        Sql s = base(f, sel + MEASURES).add(where == null ? "" : where).add(" GROUP BY GROUPING SETS (" + String.join(", ",
                sets.stream().map(set -> "(" + sql(set) + ")").toList()) + ") ORDER BY " + String.join(", ",
                        java.util.stream.IntStream.rangeClosed(1, dims.size() + 1).mapToObj(String::valueOf).toList()));
        Map<Integer, List<Dim>> bySplit = new java.util.HashMap<>();
        Map<List<Dim>, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (List<Dim> set : sets) {
            int g = 0;
            for (Dim d : dims) {
                g = g * 2 + (set.contains(d) ? 0 : 1);
            }
            bySplit.put(g, set);
            out.put(set, new ArrayList<>());
        }
        for (Map<String, Object> r : db.rows(s.toString(), s.params)) {
            List<Dim> set = bySplit.get(dec(r.remove("g")).intValue());
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < set.size(); i++) {
                row.put("k" + i, r.get("d" + dims.indexOf(set.get(i))));
            }
            for (int i = 0; i < dims.size(); i++) {
                r.remove("d" + i);
            }
            row.putAll(r);
            out.get(set).add(enrich(row));
        }
        out.forEach((set, rows) -> {
            for (int i = 0; i < set.size(); i++) {
                label(rows, set.get(i), "k" + i, "label" + (i == 0 ? "" : String.valueOf(i)));
            }
        });
        return out;
    }

    private static String sql(List<Dim> dims) {
        return String.join(", ", dims.stream().map(Dim::sql).toList());
    }

    /** {@link #totals} restricted by an extra predicate on the fact. */
    Map<String, Object> totalsWhere(Filter f, String where) {
        List<Map<String, Object>> r = aggregateWhere(f, where);
        return r.isEmpty() ? enrich(new LinkedHashMap<>()) : r.getFirst();
    }

    /** The totals row of a filter (zeros when there are no lines). */
    Map<String, Object> totals(Filter f) {
        List<Map<String, Object>> r = aggregate(f);
        return r.isEmpty() ? enrich(new LinkedHashMap<>()) : r.getFirst();
    }

    /**
     * One product in one month of the sales fact, for read-only consumers (Decision Center pricing, ADR-S107 DC-1).
     * Sales are the invoice lines, returns the credit-note lines (both positive here); quantities in the product's
     * base unit; money in the functional currency; revenue is after line discounts and without tax.
     */
    public record ProductMonth(String productId, String month, BigDecimal soldQty, BigDecimal revenue,
            BigDecimal discount, BigDecimal tax, BigDecimal cost, BigDecimal returnQty, BigDecimal returns,
            BigDecimal returnCost, long lines, long actualCostLines) {}

    /**
     * The sales fact per product and month in {@code [from, to]} for the given branches (empty = all the caller may
     * see) and, optionally, one category. The same rows the sales reports show.
     */
    public List<ProductMonth> productMonths(LocalDate from, LocalDate to, List<String> branchIds, String categoryId) {
        Filter f = Filter.of(from, to);
        if (branchIds != null && !branchIds.isEmpty()) {
            f = f.with(SalesReportKit.BRANCH, branchIds);
        }
        if (categoryId != null) {
            f = f.with(SalesReportKit.CATEGORY, List.of(categoryId));
        }
        db.forReports();
        Map<String, ProductMonth> out = new LinkedHashMap<>();
        Sql s = base(f, "SELECT f.\"productId\" AS p, " + Dim.MONTH.sql() + " AS m, f.type AS t, sum(f.\"baseQty\") AS q,"
                + " sum(f.revenue) AS r, sum(f.discount) AS d, sum(f.tax) AS x, sum(f.cost) AS c, count(*) AS n,"
                + " count(*) FILTER (WHERE f.\"actualCost\") AS a");
        // the fact also holds lines without a product (menu items, service charge): they have no product month
        s.add(" AND f.\"productId\" IS NOT NULL GROUP BY 1, 2, 3 ORDER BY 1, 2");
        for (Map<String, Object> r : db.rows(s.toString(), s.params)) {
            String key = r.get("p") + "|" + r.get("m");
            ProductMonth prev = out.getOrDefault(key, new ProductMonth(str(r.get("p")), str(r.get("m")),
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0, 0));
            long n = dec(r.get("n")).longValue();
            long a = dec(r.get("a")).longValue();
            if ("credit_note".equals(r.get("t"))) {
                out.put(key, new ProductMonth(prev.productId(), prev.month(), prev.soldQty(), prev.revenue(),
                        prev.discount(), prev.tax(), prev.cost(), prev.returnQty().subtract(dec(r.get("q"))),
                        prev.returns().subtract(dec(r.get("r"))), prev.returnCost().subtract(dec(r.get("c"))),
                        prev.lines() + n, prev.actualCostLines() + a));
            } else {
                out.put(key, new ProductMonth(prev.productId(), prev.month(), prev.soldQty().add(dec(r.get("q"))),
                        prev.revenue().add(dec(r.get("r"))), prev.discount().add(dec(r.get("d"))),
                        prev.tax().add(dec(r.get("x"))), prev.cost().add(dec(r.get("c"))), prev.returnQty(),
                        prev.returns(), prev.returnCost(), prev.lines() + n, prev.actualCostLines() + a));
            }
        }
        return List.copyOf(out.values());
    }

    /**
     * Net sales of one customer on one day (credit notes subtracted) and the number of sales documents behind them
     * (ADR-S107 DC-4).
     */
    public record CustomerDay(String partnerId, LocalDate date, BigDecimal revenue, BigDecimal cost, long documents) {}

    /**
     * The sales fact per customer and day in {@code [from, to]} for the given branches (empty = all the caller may
     * see); rows without a customer are left out. The same rows the sales reports show.
     */
    public List<CustomerDay> customerDays(LocalDate from, LocalDate to, List<String> branchIds) {
        Filter f = Filter.of(from, to);
        if (branchIds != null && !branchIds.isEmpty()) {
            f = f.with(SalesReportKit.BRANCH, branchIds);
        }
        db.forReports();
        Map<String, CustomerDay> out = new LinkedHashMap<>();
        Sql s = base(f, "SELECT f.\"partnerId\" AS p, " + Dim.DAY.sql() + " AS d, f.type AS t, sum(f.revenue) AS r,"
                + " sum(f.cost) AS c, count(DISTINCT f.\"documentId\") AS n");
        s.add(" AND f.\"partnerId\" IS NOT NULL GROUP BY 1, 2, 3 ORDER BY 1, 2");
        for (Map<String, Object> r : db.rows(s.toString(), s.params)) {
            String key = r.get("p") + "|" + r.get("d");
            CustomerDay prev = out.getOrDefault(key, new CustomerDay(str(r.get("p")), LocalDate.parse(str(r.get("d"))),
                    BigDecimal.ZERO, BigDecimal.ZERO, 0));
            boolean credit = "credit_note".equals(r.get("t"));
            // the fact already holds a credit note's revenue and cost as negative amounts: added as they are
            BigDecimal rev = dec(r.get("r"));
            BigDecimal cost = dec(r.get("c"));
            out.put(key, new CustomerDay(prev.partnerId(), prev.date(), prev.revenue().add(rev), prev.cost().add(cost),
                    prev.documents() + (credit ? 0 : dec(r.get("n")).longValue())));
        }
        return List.copyOf(out.values());
    }

    /** Adds gross, margin, margin %, average order value and cost coverage to a measures row. */
    static Map<String, Object> enrich(Map<String, Object> r) {
        BigDecimal rev = dec(r.get("revenue"));
        BigDecimal disc = dec(r.get("discount"));
        BigDecimal cost = dec(r.get("cost"));
        BigDecimal ret = dec(r.get("returns"));
        long docs = dec(r.get("documents")).longValue();
        r.put("revenue", money(rev));
        r.put("discount", money(disc));
        r.put("cost", money(cost));
        r.put("tax", money(dec(r.get("tax"))));
        r.put("returns", money(ret));
        r.put("quantity", num(dec(r.get("quantity"))));
        r.put("baseQty", num(dec(r.get("baseQty"))));
        r.put("soldQty", num(dec(r.get("soldQty"))));
        r.put("gross", money(rev.add(disc).add(ret)));
        r.put("margin", money(rev.subtract(cost)));
        r.put("marginPercent", pct(rev.subtract(cost), rev));
        r.put("discountPercent", pct(disc, rev.add(disc)));
        r.put("aov", docs == 0 ? null : money(rev.divide(BigDecimal.valueOf(docs), 2, java.math.RoundingMode.HALF_UP)));
        r.put("documents", docs);
        r.putIfAbsent("customers", 0);
        r.putIfAbsent("lines", 0);
        r.put("costCoverage", pct(dec(r.get("actualLines")), dec(r.get("lines"))));
        return r;
    }

    /** Fills {@code target} from the display names of the {@code source} keys. */
    void label(List<Map<String, Object>> rows, Dim dim, String source, String target) {
        Map<String, String> names = names(dim, rows.stream().map(r -> str(r.get(source))).toList());
        for (Map<String, Object> r : rows) {
            String k = str(r.get(source));
            String n = k == null ? null : names.get(k);
            r.put(target, n != null ? n : k == null ? "(none)" : dim.bucket() != null ? dim.bucket().label(k) : k);
        }
    }

    /** Display names of dimension keys. */
    Map<String, String> names(Dim dim, Collection<String> keys) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> ids = keys.stream().filter(k -> k != null).distinct().toList();
        if (ids.isEmpty() || dim.bucket() != null) {
            return out;
        }
        Map<String, String> fixed = switch (dim) {
            case CHANNEL -> CHANNELS;
            case ITEM_TYPE -> ITEM_TYPES;
            case PAYMENT_MODE -> PAYMENT_MODES;
            default -> null;
        };
        if (fixed != null) {
            ids.forEach(k -> out.put(k, fixed.getOrDefault(k, k)));
            return out;
        }
        if (dim == Dim.PRODUCT) {
            ids.stream().filter(k -> k.startsWith(CHARGE)).forEach(k -> out.put(k, (CHARGE + "other").equals(k)
                    ? "Other charges" : SalesReportKit.label(k.substring(CHARGE.length()))));
        }
        String sql = switch (dim) {
            case PRODUCT -> "SELECT id, name FROM (SELECT id, COALESCE(NULLIF(code, '') || ' · ', '') || name AS name,"
                    + " \"organizationId\" FROM \"Product\" UNION ALL SELECT id, name, \"organizationId\" FROM"
                    + " \"MenuItem\") x";
            case CATEGORY -> "SELECT id, name FROM (SELECT id, name, \"organizationId\" FROM \"ProductCategory\" UNION"
                    + " ALL SELECT id, name || ' (menu)', \"organizationId\" FROM \"MenuCategory\") x";
            case CUSTOMER -> "SELECT id, name FROM \"Partner\"";
            case CUSTOMER_CATEGORY -> "SELECT id, name FROM \"PartnerCategory\"";
            case BRANCH -> "SELECT id, name FROM \"Branch\"";
            case TEAM -> "SELECT id, name FROM \"CrmTeam\"";
            case UOM -> "SELECT id, COALESCE(symbol, name) AS name FROM \"UnitOfMeasure\"";
            case DOCUMENT -> "SELECT id, name FROM (SELECT id, \"documentNumber\" AS name, \"organizationId\" FROM"
                    + " \"Document\" UNION ALL SELECT id, \"invoiceNumber\", \"organizationId\" FROM \"Invoice\" UNION ALL"
                    + " SELECT r.id, v.\"invoiceNumber\" || ' refund', r.\"organizationId\" FROM \"PosRefund\" r JOIN"
                    + " \"Invoice\" v ON v.id = r.\"invoiceId\" UNION ALL SELECT id, number, \"organizationId\" FROM"
                    + " \"PosNoReceiptReturn\") x";
            // a salesperson without a login is stored by their employee id
            default -> "SELECT id, name FROM (SELECT id, trim(\"firstName\" || ' ' || COALESCE(\"lastName\", '')) AS name,"
                    + " \"organizationId\" FROM \"User\" UNION ALL SELECT id, trim(\"firstName\" || ' ' ||"
                    + " COALESCE(\"lastName\", '')), \"organizationId\" FROM \"HrEmployee\") x";
        };
        List<Object> p = new ArrayList<>();
        p.add(org());
        p.addAll(ids);
        for (Map<String, Object> r : db.rows(sql + " WHERE \"organizationId\" = ? AND id IN (" + SalesDb.marks(ids.size())
                + ")", p)) {
            out.put(str(r.get("id")), str(r.get("name")));
        }
        return out;
    }

    String name(Dim dim, String id) {
        return id == null ? null : names(dim, List.of(id)).get(id);
    }

    // ------------------------------------------------------------------ standard report shapes

    /**
     * Revenue by one dimension: label, invoices, quantity, gross, discount, net revenue, share and (with
     * {@code profit}) cost and margin. Time dimensions keep date order, and each period opens its sales; others are
     * ranked by revenue, the top {@code limit} of the filter when the report has one. Totals and shares cover every row.
     */
    Report breakdown(Filter f, Dim dim, boolean profit) {
        return breakdown(f, dim, profit, split(f, dim));
    }

    /** {@link #breakdown(Filter, Dim, boolean)} of figures that were read already. */
    Report breakdown(Filter f, Dim dim, boolean profit, Split read) {
        List<Map<String, Object>> rows = read.rows();
        Map<String, Object> t = read.total();
        Bucket b = dim.bucket();
        int all = rows.size();
        if (b != null) {
            rows = periods(rows, b, f);
        } else {
            rows.sort(SalesReportKit.byDesc("revenue"));
            rows = SalesReportKit.top(rows, f.rows());
            for (Map<String, Object> r : rows) {
                drillFor(r, dim, str(r.get("k0")));
            }
        }
        rows.forEach(r -> r.put("share", pct(dec(r.get("revenue")), dec(t.get("revenue")))));
        Report rep = new Report().col("label", dim.title(), "text").col("documents", "Invoices", "count")
                .col("customers", "Customers", "count").col("quantity", "Quantity", "qty")
                .col("gross", "Gross sales", "money").col("discount", "Discounts", "money")
                .col("returns", "Returns", "money").col("revenue", "Net sales", "money");
        if (profit) {
            rep.col("cost", "Cost of sales", "money").col("margin", "Gross profit", "money")
                    .col("marginPercent", "Margin %", "percent");
        }
        rep.col("share", "Share %", "percent").rows(rows).total("label", "Total")
                .totals(t, "documents", "customers", "quantity", "gross", "discount", "returns", "revenue", "cost",
                        "margin", "marginPercent");
        if (b == null) {
            rep.top(rows.size(), all);
        }
        if (b != null) {
            rep.per(b).chart("combo", "label", bar("revenue", "Net sales"), profit ? line("margin", "Gross profit")
                    : line("discount", "Discounts"));
        } else if (rows.size() <= 8 && (dim == Dim.CHANNEL || dim == Dim.BRANCH || dim == Dim.CUSTOMER_CATEGORY)) {
            rep.chart("pie", "label", bar("revenue", "Net sales"));
        } else {
            rep.chart("hbar", "label", bar("revenue", "Net sales"), profit ? bar("margin", "Gross profit")
                    : bar("discount", "Discounts"));
        }
        return rep;
    }

    /**
     * Pivot of {@code measure} with {@code rowDim} down and {@code colDim} across (time buckets in order, other
     * dimensions top {@code maxCols} by the measure plus "Other"); rows ranked by their total, top {@code limit}. The
     * totals cover every row, shown or not. A period in which nothing was sold gets no column; the chart has them all.
     */
    Report matrix(Filter f, Dim rowDim, Dim colDim, String measure, int maxCols, Integer limit) {
        // an invoice with several products counts once in a total, so the totals are read as well
        boolean once = "documents".equals(measure);
        Map<List<Dim>, List<Map<String, Object>>> read = read(f, null, once ? List.of(List.of(rowDim, colDim),
                List.of(rowDim), List.of(colDim), List.of()) : List.of(List.of(rowDim, colDim)));
        List<Map<String, Object>> cells = read.get(List.of(rowDim, colDim));
        List<String> cols;
        Map<String, String> colLabels = new LinkedHashMap<>();
        Map<String, BigDecimal> colTotals = new LinkedHashMap<>();
        for (Map<String, Object> c : cells) {
            colTotals.merge(String.valueOf(c.get("k1")), dec(c.get(measure)), BigDecimal::add);
        }
        if (colDim.bucket() != null) {
            cols = colDim.bucket().columns(f.from(), f.to());
            cols.forEach(c -> colLabels.put(c, colDim.bucket().label(c)));
        } else {
            for (Map<String, Object> c : cells) {
                colLabels.put(String.valueOf(c.get("k1")), SalesReportKit.heading(str(c.get("label1"))));
            }
            cols = colTotals.entrySet().stream().sorted(Map.Entry.<String, BigDecimal>comparingByValue().reversed())
                    .map(Map.Entry::getKey).limit(maxCols).collect(java.util.stream.Collectors.toCollection(
                            ArrayList::new));
            if (colTotals.size() > maxCols) {
                cols.add("__other");
                colLabels.put("__other", "Other");
            }
        }
        java.util.Set<String> known = new java.util.HashSet<>(cols);
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (Map<String, Object> c : cells) {
            String rk = String.valueOf(c.get("k0"));
            Map<String, Object> r = rows.computeIfAbsent(rk, k -> {
                Map<String, Object> n = Obj.of("k0", c.get("k0"), "label", c.get("label"));
                cols.forEach(col -> n.put("c_" + col, 0));
                n.put("total", 0);
                return n;
            });
            String ck = String.valueOf(c.get("k1"));
            String target = "c_" + (known.contains(ck) ? ck : "__other");
            BigDecimal v = dec(c.get(measure));
            if (r.containsKey(target)) {
                r.put(target, num(dec(r.get(target)).add(v)));
                totals.merge(target, v, BigDecimal::add);
            }
            r.put("total", num(dec(r.get("total")).add(v)));
            totals.merge("total", v, BigDecimal::add);
        }
        if (once) {
            read.get(List.of(colDim)).forEach(c -> totals.computeIfPresent("c_" + c.get("k0"), (k, v) -> dec(c.get(measure))));
            read.get(List.of(rowDim)).forEach(r -> rows.get(String.valueOf(r.get("k0"))).put("total", r.get(measure)));
            totals.put("total", dec(read.get(List.of()).getFirst().get(measure)));
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.values());
        out.sort(SalesReportKit.byDesc("total"));
        int all = out.size();
        out = SalesReportKit.top(out, limit);
        out.forEach(r -> drillFor(r, rowDim, str(r.get("k0"))));
        String type = "revenue".equals(measure) || "margin".equals(measure) || "discount".equals(measure) ? "money"
                : "documents".equals(measure) ? "count" : "qty";
        Report rep = new Report().col("label", rowDim.title(), "text");
        List<SalesReportKit.Series> series = new ArrayList<>();
        List<String> listed = colDim.bucket() == null ? cols : cols.stream().filter(colTotals::containsKey).toList();
        for (String c : listed) {
            rep.col("c_" + c, colLabels.get(c), type).total("c_" + c, num(totals.getOrDefault("c_" + c, BigDecimal.ZERO)));
        }
        if (listed.size() < cols.size()) {
            rep.note(SalesReportKit.unlisted(colDim.bucket()));
        }
        rep.col("total", "Total", type).rows(out).total("total", num(totals.getOrDefault("total", BigDecimal.ZERO)))
                .total("label", "Total").top(out.size(), all);
        if (colDim.bucket() != null) {
            // one line per top row across the periods
            List<Map<String, Object>> data = new ArrayList<>();
            List<Map<String, Object>> top = out.subList(0, Math.min(6, out.size()));
            for (String c : cols) {
                Map<String, Object> point = Obj.of("label", colLabels.get(c));
                for (int i = 0; i < top.size(); i++) {
                    point.put("s" + i, top.get(i).get("c_" + c));
                }
                data.add(point);
            }
            for (int i = 0; i < top.size(); i++) {
                series.add(line("s" + i, SalesReportKit.heading(str(top.get(i).get("label")))));
            }
            rep.chart = new SalesReportKit.Chart("line", "label", series, false);
            rep.chartData = data;
        } else {
            for (String c : cols) {
                series.add(bar("c_" + c, colLabels.get(c)));
            }
            List<Map<String, Object>> top = new ArrayList<>(out.subList(0, Math.min(15, out.size())));
            rep.chart = new SalesReportKit.Chart("bar", "label", series, true);
            rep.chartData = top;
        }
        return rep;
    }

    /** Standard KPI tiles of a totals row. */
    static void kpis(Report rep, Map<String, Object> t, boolean profit) {
        rep.kpi("revenue", "Net sales", t.get("revenue"), "money")
                .kpi("documents", "Invoices", t.get("documents"), "count")
                .kpi("aov", "Average order value", t.get("aov"), "money")
                .kpi("discount", "Discounts", t.get("discount"), "money", hint("Share ", t.get("discountPercent"), ""));
        if (profit) {
            rep.kpi("margin", "Gross profit", t.get("margin"), "money", hint("Margin ", t.get("marginPercent"), ""));
        } else {
            rep.kpi("returns", "Returns", t.get("returns"), "money");
        }
    }

    static String fmt(Object v) {
        return v == null ? "—" : v.toString();
    }

    /** The line under a tile with a percentage in it; none when there is nothing to take a percentage of. */
    static String hint(String before, Object percent, String after) {
        return percent == null ? null : before + percent + "%" + after;
    }

    /** The rows of a list by period: every bucket of the filter in date order, each opening the sales in it. */
    static List<Map<String, Object>> periods(List<Map<String, Object>> rows, Bucket b, Filter f) {
        List<Map<String, Object>> out = fill(rows, b, f.from(), f.to());
        out.forEach(r -> SalesReportKit.drill(r, "invoice-lines", b, str(r.get("k0")), f));
        return out;
    }

    /** Zero rows for missing time buckets, in date order. */
    static List<Map<String, Object>> fill(List<Map<String, Object>> rows, Bucket b, LocalDate from, LocalDate to) {
        Map<String, Map<String, Object>> by = new LinkedHashMap<>();
        rows.forEach(r -> by.put(str(r.get("k0")), r));
        List<Map<String, Object>> out = new ArrayList<>();
        for (String k : b.keys(from, to)) {
            Map<String, Object> r = by.remove(k);
            if (r == null) {
                r = enrich(Obj.of("k0", k));
                r.put("label", b.label(k));
            }
            out.add(r);
        }
        out.addAll(by.values());
        return out;
    }

    /**
     * What the figures are filtered by, with names: the chips above a report and the head of a file. {@code fixed} marks
     * the branches a {@code restricted} user is limited to.
     */
    List<Map<String, Object>> applied(Def d, Filter f, boolean restricted) {
        List<Map<String, Object>> out = new ArrayList<>();
        f.picks().forEach((key, values) -> {
            Map<String, String> names = chosen(d.param(key), key, values);
            out.add(Obj.of("filter", key, "param", Filter.PICKS.get(key), "label", label(d, key), "values",
                    values.stream().map(v -> Obj.of("id", v, "name", names.getOrDefault(v, SalesReportKit.NONE.equals(v)
                            ? "Not set" : "-".equals(v) ? "None of your branches" : v))).toList(), "fixed",
                    restricted && SalesReportKit.BRANCH.equals(key)));
        });
        if (f.search() != null) {
            out.add(Obj.of("filter", SalesReportKit.SEARCH, "param", SalesReportKit.SEARCH, "label", "Search", "values",
                    List.of(Obj.of("id", f.search(), "name", f.search())), "fixed", false));
        }
        return out;
    }

    private static String label(Def d, String filter) {
        return d.param(filter).label() != null ? d.param(filter).label() : FILTER_NAMES.getOrDefault(filter, filter);
    }

    private Map<String, String> chosen(Param p, String filter, List<String> values) {
        if (!p.options().isEmpty()) {
            Map<String, String> m = new LinkedHashMap<>();
            p.options().forEach(o -> m.put(o.id(), o.name()));
            return m;
        }
        Dim dim = switch (filter) {
            case SalesReportKit.BRANCH -> Dim.BRANCH;
            case SalesReportKit.SALESPERSON -> Dim.SALESPERSON;
            case SalesReportKit.TEAM -> Dim.TEAM;
            case SalesReportKit.CUSTOMER -> Dim.CUSTOMER;
            case SalesReportKit.CUSTOMER_CATEGORY -> Dim.CUSTOMER_CATEGORY;
            case SalesReportKit.PRODUCT -> Dim.PRODUCT;
            case SalesReportKit.CATEGORY -> Dim.CATEGORY;
            default -> null;
        };
        return dim == null ? Map.of() : names(dim, values);
    }

    /** Drill from a dimension row into the matching detail report; a row without a value drills to "not set". */
    static void drillFor(Map<String, Object> r, Dim dim, String key) {
        String id = key == null ? SalesReportKit.NONE : key;
        switch (dim) {
            case CUSTOMER -> SalesReportKit.drill(r, "customer-history", "partnerId", id);
            case PRODUCT -> SalesReportKit.drill(r, "product-customers", "productId", id);
            case SALESPERSON -> SalesReportKit.drill(r, "invoice-lines", "salespersonId", id);
            case BRANCH -> SalesReportKit.drill(r, "invoice-lines", "branchId", id);
            case CATEGORY -> SalesReportKit.drill(r, "product-sales", "categoryId", id);
            case CHANNEL -> SalesReportKit.drill(r, "invoice-lines", "channel", id);
            case CUSTOMER_CATEGORY -> SalesReportKit.drill(r, "customer-summary", "customerCategoryId", id);
            case TEAM -> SalesReportKit.drill(r, "invoice-lines", "teamId", id);
            case PAYMENT_MODE -> SalesReportKit.drill(r, "invoice-lines", "paymentMode", id);
            case ITEM_TYPE -> SalesReportKit.drill(r, "product-sales", "itemType", id);
            default -> {
                // no drill
            }
        }
    }
}
