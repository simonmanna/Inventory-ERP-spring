-- ADR-S105: one time zone per company cuts every business day, in SQL as in Java (BusinessZone).
--
-- The application sets app.time_zone on each connection together with app.org_id (TenantBindingDataSource): the zone of
-- the company ("Organization".timezone), or the server default for work without a company. SQL that needs a calendar day
-- uses these functions instead of ::date, CURRENT_DATE and comparisons with a bare date, which all mean UTC.
--
-- A stored timestamp that is exactly midnight UTC is a date typed without a time (the convention of every form and of
-- ADR-S070): it keeps its date in every zone.

-- A zone name as Postgres must read it. An offset such as +03:00, stored before zones were validated, becomes a POSIX
-- zone, where the sign is inverted. A name this database does not know becomes UTC, as in BusinessZone.parse.
CREATE FUNCTION public.postgres_zone(tz text) RETURNS text
    LANGUAGE plpgsql STABLE
    SET search_path = pg_catalog
    AS $$
DECLARE
  zone text := tz;
BEGIN
  IF tz IS NULL OR tz IN ('', 'Z') THEN RETURN 'UTC'; END IF;
  IF tz ~ '^[+-][0-9]{2}:[0-9]{2}$' THEN
    zone := '<' || tz || '>' || translate(left(tz, 1), '+-', '-+') || substr(tz, 2);
  END IF;
  PERFORM now() AT TIME ZONE zone;
  RETURN zone;
EXCEPTION WHEN invalid_parameter_value THEN
  RETURN 'UTC';
END $$;

-- The functions below are single expressions without a SET clause on purpose: the planner then puts them into the query,
-- so company_between still uses an index on the column. PARALLEL SAFE, because one function without it stops parallel
-- plans for the whole query. postgres_zone is not: it catches an error, which a parallel query may not do.

-- The zone of the current company.
CREATE FUNCTION public.company_zone() RETURNS text
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$ SELECT COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC') $$;

-- Today in the company. Replaces CURRENT_DATE.
CREATE FUNCTION public.company_today() RETURNS date
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$ SELECT (now() AT TIME ZONE COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date $$;

-- The first instant of a day of the current company, as BusinessZone.start in Java. For a column that only ever holds
-- real instants ("createdAt"): "createdAt" >= company_day_start(day) uses a plain index.
CREATE FUNCTION public.company_day_start(day date) RETURNS timestamp
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$
  SELECT (day::timestamp AT TIME ZONE COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))
         AT TIME ZONE 'UTC'
$$;

-- The calendar day of a stored timestamp in a given zone (views, which read many companies at once).
CREATE FUNCTION public.company_day(at timestamp, tz text) RETURNS date
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$
  SELECT CASE WHEN at = date_trunc('day', at) THEN at::date
              ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE tz)::date END
$$;

-- The calendar day of a stored timestamp in the current company. Replaces ::date.
CREATE FUNCTION public.company_day(at timestamp) RETURNS date
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$
  SELECT CASE WHEN at = date_trunc('day', at) THEN at::date
              ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE
                    COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date END
$$;

-- Whether a stored timestamp lies in [from_day, until_day) of the company's calendar. Replaces
-- column >= from AND column < until. The first two comparisons let an index on the column be used.
CREATE FUNCTION public.company_between(at timestamp, from_day date, until_day date) RETURNS boolean
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$
  SELECT at >= from_day - interval '1 day' AND at < until_day + interval '1 day'
     AND (CASE WHEN at = date_trunc('day', at) THEN at::date
               ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE
                     COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date END) >= from_day
     AND (CASE WHEN at = date_trunc('day', at) THEN at::date
               ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE
                     COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date END) < until_day
$$;

-- Due dates worked out from a payment term were stored at local midnight (30 December 21:00 UTC for 31 December in
-- Kampala), so a reader in any other zone saw the day before. They become the same date without a time, like a typed due
-- date. Only rows at exactly local midnight change, and the date shown in the company stays the same.
UPDATE public."Document" d
   SET "dueDate" = public.company_day(d."dueDate", z.zone)::timestamp
  FROM (SELECT id, public.postgres_zone(timezone) AS zone FROM public."Organization") z
 WHERE z.id = d."organizationId" AND d."dueDate" <> date_trunc('day', d."dueDate")
   AND ((d."dueDate" AT TIME ZONE 'UTC') AT TIME ZONE z.zone)::time = '00:00';

-- ---- Columns whose date the database fills in ------------------------------------------------------------------------

ALTER TABLE public."CrmQuotation" ALTER COLUMN "issueDate" SET DEFAULT public.company_today();
ALTER TABLE public."HrApplicant" ALTER COLUMN "appliedOn" SET DEFAULT public.company_today();
ALTER TABLE public."ProjectUpdate" ALTER COLUMN "date" SET DEFAULT public.company_today();
ALTER TABLE public."SalesQualityCertificate" ALTER COLUMN "issuedAt" SET DEFAULT public.company_today();
ALTER TABLE public."SalesQuotation" ALTER COLUMN "issueDate" SET DEFAULT public.company_today();
ALTER TABLE public."SalesSettings" ALTER COLUMN "policyEffectiveFrom" SET DEFAULT public.company_today();

-- ---- Views for reports and dashboards --------------------------------------------------------------------------------
-- They read many companies at once, or a connection that sets no zone, so each row uses its own company's zone. Same
-- columns as before (V570, V571, V741, V853), so CREATE OR REPLACE keeps grants and dependent views. The HR views hold
-- typed dates only and stay as they are.

-- One row per company. OFFSET 0 makes the zone worked out once per company instead of once per row that joins it.
CREATE VIEW bi.company_zones AS
SELECT o."organizationId", o.zone, (now() AT TIME ZONE o.zone)::date AS today
FROM (SELECT id AS "organizationId", public.postgres_zone(timezone) AS zone FROM public."Organization" OFFSET 0) o;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'superset_reader') THEN
        GRANT SELECT ON bi.company_zones TO superset_reader;
    END IF;
END $$;

CREATE OR REPLACE VIEW bi.sales_invoices AS
SELECT d."organizationId", d.id AS "documentId", d."documentNumber", d."documentType"::text AS "documentType",
       d.status::text AS status, d."paymentStatus"::text AS "paymentStatus", d."issueDate", d."dueDate",
       d."branchId", b.name AS "branchName", d."partnerId", c.name AS "customerName", d."salespersonName",
       d.subtotal, d."taxAmount", d."totalAmount", d."amountPaid", d."amountResidual", d."exchangeRate",
       GREATEST(0, late.days) AS "daysOverdue",
       CASE WHEN COALESCE(d."amountResidual", 0) = 0 THEN 'settled'
            WHEN late.days IS NULL OR late.days <= 0 THEN 'current'
            WHEN late.days <= 30 THEN '1-30'
            WHEN late.days <= 60 THEN '31-60'
            WHEN late.days <= 90 THEN '61-90'
            ELSE '90+' END AS "agingBucket"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
CROSS JOIN LATERAL (SELECT z.today - company_day(d."dueDate", z.zone) AS days) late
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected');

CREATE OR REPLACE VIEW bi.vendor_bills AS
SELECT d."organizationId", d.id AS "documentId", d."documentNumber", d."documentType"::text AS "documentType",
       d.status::text AS status, d."paymentStatus"::text AS "paymentStatus", d."issueDate", d."dueDate",
       d."branchId", b.name AS "branchName", d."partnerId", s.name AS "supplierName", d.subtotal, d."taxAmount",
       d."totalAmount", d."amountPaid", d."amountResidual", d."exchangeRate",
       GREATEST(0, late.days) AS "daysOverdue",
       CASE WHEN COALESCE(d."amountResidual", 0) = 0 THEN 'settled'
            WHEN late.days IS NULL OR late.days <= 0 THEN 'current'
            WHEN late.days <= 30 THEN '1-30'
            WHEN late.days <= 60 THEN '31-60'
            WHEN late.days <= 90 THEN '61-90'
            ELSE '90+' END AS "agingBucket"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
CROSS JOIN LATERAL (SELECT z.today - company_day(d."dueDate", z.zone) AS days) late
LEFT JOIN "Partner" s ON s.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."documentType"::text IN ('vendor_bill', 'debit_note')
  AND d.status::text NOT IN ('draft', 'cancelled', 'rejected');

CREATE OR REPLACE VIEW bi.pos_sales AS
SELECT i."organizationId", i.id AS "invoiceId", i."invoiceNumber", i.status::text AS status,
       COALESCE(i."businessDate", company_day(i."issueDate", z.zone)) AS "tradingDate", i."issueDate", i."branchId",
       b.name AS "branchName", i."orderId", o."orderNumber", o."orderType"::text AS "orderType", o."guestCount",
       i."waiterId", NULLIF(TRIM(CONCAT_WS(' ', w."firstName", w."lastName")), '') AS "waiterName", i."tableId",
       i."cashSessionId", i."paymentMode"::text AS "paymentMode", i.subtotal, i."discountTotal", i."taxAmount",
       i."totalAmount", COALESCE(i."amountRefunded", 0) AS "amountRefunded",
       i."totalAmount" - COALESCE(i."amountRefunded", 0) AS "netSales"
FROM "Invoice" i
JOIN bi.company_zones z ON z."organizationId" = i."organizationId"
LEFT JOIN "Order" o ON o.id = i."orderId"
LEFT JOIN "User" w ON w.id = i."waiterId"
LEFT JOIN "Branch" b ON b.id = i."branchId"
WHERE i."orderId" IS NOT NULL
  AND i.status::text IN ('posted', 'paid', 'refunded');

CREATE OR REPLACE VIEW bi.pos_sale_lines AS
SELECT i."organizationId", i.id AS "invoiceId", i."invoiceNumber",
       COALESCE(i."businessDate", company_day(i."issueDate", z.zone)) AS "tradingDate", i."branchId", b.name AS "branchName",
       o."orderType"::text AS "orderType", l."lineNumber", l."productId", p.code AS "productCode",
       COALESCE(p.name, l.description) AS "productName", c.name AS "categoryName", l."variantName", l.quantity,
       COALESCE(l."refundedQty", 0) AS "refundedQty", l."unitPrice", l."discountAmount", l.subtotal,
       l."taxAmount", l.total
FROM "Invoice" i
JOIN bi.company_zones z ON z."organizationId" = i."organizationId"
JOIN "InvoiceItem" l ON l."invoiceId" = i.id
LEFT JOIN "Order" o ON o.id = i."orderId"
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "ProductCategory" c ON c.id = p."categoryId"
LEFT JOIN "Branch" b ON b.id = i."branchId"
WHERE i."orderId" IS NOT NULL
  AND i.status::text IN ('posted', 'paid', 'refunded');

CREATE OR REPLACE VIEW bi.pos_cash_sessions AS
SELECT s."organizationId", s.id AS "cashSessionId", s.status::text AS status,
       COALESCE(s."businessDate", company_day(s."openedAt", z.zone)) AS "businessDate", s."openedAt", s."closedAt",
       s."cashRegisterId", r.name AS "registerName", s."branchId", b.name AS "branchName", s."userId",
       NULLIF(TRIM(CONCAT_WS(' ', u."firstName", u."lastName")), '') AS "cashierName", s."openingFloat",
       s."closingExpected", s."closingCounted", s."closingDifference", s."varianceStatus", s."bankedAmount"
FROM "CashSession" s
JOIN bi.company_zones z ON z."organizationId" = s."organizationId"
LEFT JOIN "CashRegister" r ON r.id = s."cashRegisterId"
LEFT JOIN "User" u ON u.id = s."userId"
LEFT JOIN "Branch" b ON b.id = s."branchId";

CREATE OR REPLACE VIEW bi.pos_voided_items AS
SELECT x."organizationId", o."orderNumber", o."orderType"::text AS "orderType", o."branchId",
       b.name AS "branchName", COALESCE(x."cancelledAt", x."updatedAt") AS "voidedAt",
       company_day(COALESCE(x."cancelledAt", x."updatedAt"), z.zone) AS "voidDate", x."productId", p.code AS "productCode",
       COALESCE(p.name, x.description) AS "productName", x."unitPrice",
       CASE WHEN x.cancelled THEN x.quantity ELSE x."voidedQty" END AS "voidedQty",
       CASE WHEN x.cancelled THEN x.quantity ELSE x."voidedQty" END * x."unitPrice" AS "voidedValue",
       x."cancelReason", x."voidedBy",
       NULLIF(TRIM(CONCAT_WS(' ', v."firstName", v."lastName")), '') AS "voidedByName"
FROM "OrderItem" x
JOIN bi.company_zones z ON z."organizationId" = x."organizationId"
JOIN "Order" o ON o.id = x."orderId"
LEFT JOIN "Product" p ON p.id = x."productId"
LEFT JOIN "User" v ON v.id = x."voidedBy"
LEFT JOIN "Branch" b ON b.id = o."branchId"
WHERE x.cancelled OR COALESCE(x."voidedQty", 0) > 0;

CREATE OR REPLACE VIEW bi.production_orders AS
SELECT o."organizationId", o.id AS "productionOrderId", o."orderCode", o.status::text AS status, o."orderKind",
       o."outputProductId", p.code AS "productCode", p.name AS "productName", o."locationId",
       l.name AS "locationName", l."branchId", b.name AS "branchName", o."plannedQty", o."producedQty",
       o."scrapQty", CASE WHEN o."plannedQty" > 0 THEN ROUND(100 * o."producedQty" / o."plannedQty", 2) END
           AS "yieldPercent",
       o."scheduledFor", o."startedAt", o."completedAt",
       company_day(o."completedAt", z.zone) AS "completedDate",
       ROUND(EXTRACT(EPOCH FROM (o."completedAt" - o."startedAt")) / 3600, 2) AS "leadTimeHours",
       o."materialCost", o."overheadCost", o."byproductCredit", o."totalCost", o."outputUnitCost",
       o."yieldVariance", o."createdAt"
FROM "ProductionOrder" o
JOIN bi.company_zones z ON z."organizationId" = o."organizationId"
LEFT JOIN "Product" p ON p.id = o."outputProductId"
LEFT JOIN "InventoryLocation" l ON l.id = o."locationId"
LEFT JOIN "Branch" b ON b.id = l."branchId";

CREATE OR REPLACE VIEW bi.production_materials AS
SELECT m."organizationId", o."orderCode", o.status::text AS status, o."completedAt",
       company_day(o."completedAt", z.zone) AS "completedDate", m."productId", p.code AS "productCode",
       COALESCE(p.name, m."productName") AS "productName", m.unit, m."qtyPlanned", m."qtyConsumed",
       COALESCE(m."qtyConsumed", 0) - COALESCE(m."qtyPlanned", 0) AS "qtyVariance", m."unitCost", m."totalCost"
FROM "ProductionMaterial" m
JOIN bi.company_zones z ON z."organizationId" = m."organizationId"
JOIN "ProductionOrder" o ON o.id = m."orderId"
LEFT JOIN "Product" p ON p.id = m."productId";

CREATE OR REPLACE VIEW bi.production_variances AS
SELECT v."organizationId", o."orderCode", v.kind, v."productId", p.code AS "productCode", p.name AS "productName",
       v."standardQty", v."actualQty", v."standardCost", v."actualCost", v.amount, v."createdAt",
       company_day(v."createdAt", z.zone) AS "varianceDate"
FROM "ProductionVariance" v
JOIN bi.company_zones z ON z."organizationId" = v."organizationId"
JOIN "ProductionOrder" o ON o.id = v."orderId"
LEFT JOIN "Product" p ON p.id = v."productId";

CREATE OR REPLACE VIEW bi.sales_orders AS
SELECT o."organizationId", o.id AS "saleId", o.number, o."saleType", o.status, o."deliveryStatus",
       o."invoiceStatus", o."paymentStatus", company_day(COALESCE(o."confirmedAt", o."createdAt"), z.zone) AS "saleDate",
       o."branchId", b.name AS "branchName", o."partnerId", c.name AS "customerName",
       NULLIF(TRIM(CONCAT(u."firstName", ' ', u."lastName")), '') AS "salespersonName", l."productId",
       p.code AS "productCode", p.name AS "productName", COALESCE(pc.name, 'Uncategorised') AS "categoryName",
       l.quantity, COALESCE(l."qtyCancelled", 0) AS "qtyCancelled", COALESCE(l."qtyDelivered", 0) AS "qtyDelivered",
       COALESCE(l."qtyInvoiced", 0) AS "qtyInvoiced",
       GREATEST(l.quantity - COALESCE(l."qtyCancelled", 0) - COALESCE(l."qtyDelivered", 0), 0) AS "qtyBacklog",
       l."lineSubtotal" AS subtotal, l."lineTax" AS "taxAmount", o."currencyCode",
       COALESCE(o."exchangeRate", 1) AS "exchangeRate", l."lineSubtotal" * COALESCE(o."exchangeRate", 1) AS "functionalSubtotal"
FROM "SalesOrder" o
JOIN bi.company_zones z ON z."organizationId" = o."organizationId"
JOIN "SalesOrderLine" l ON l."orderId" = o.id
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "ProductCategory" pc ON pc.id = p."categoryId"
LEFT JOIN "Partner" c ON c.id = o."partnerId"
LEFT JOIN "Branch" b ON b.id = o."branchId"
LEFT JOIN "User" u ON u.id = o."ownerId"
WHERE o."deletedAt" IS NULL
  AND o.status IN ('confirmed', 'done', 'cancelled');

CREATE OR REPLACE VIEW reporting.sales_orders AS
SELECT o."organizationId", o.id AS "saleId", o.number, o."saleType", o.status, o."approvalStatus",
       o."deliveryStatus", o."invoiceStatus", o."paymentStatus", o."settlementStatus",
       company_day(COALESCE(o."confirmedAt", o."createdAt"), z.zone) AS "saleDate", o."confirmedAt", o."doneAt",
       o."cancelledAt", NULL::timestamp(3) AS "reversedAt", o."branchId", b.name AS "branchName", o."partnerId",
       c.name AS "customerName", o."ownerId" AS "salespersonId", o."teamId",
       l.id AS "lineId", l."sortOrder", l."productId", p.code AS "productCode", p.name AS "productName", l.description,
       l.quantity, COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice", l."discountPercent",
       l."lineSubtotal" AS subtotal, l."lineTax" AS "taxAmount", l."lineTotal" AS total,
       COALESCE(l."qtyCancelled", 0) AS "qtyCancelled", COALESCE(l."qtyDelivered", 0) AS "qtyDelivered",
       COALESCE(l."qtyInvoiced", 0) AS "qtyInvoiced", COALESCE(l."qtyReturned", 0) AS "qtyReturned",
       COALESCE(l."qtyCredited", 0) AS "qtyCredited",
       GREATEST(l.quantity - COALESCE(l."qtyCancelled", 0) - COALESCE(l."qtyDelivered", 0), 0) AS "qtyBacklog",
       o."currencyCode", COALESCE(o."exchangeRate", 1) AS "exchangeRate",
       l."lineSubtotal" * COALESCE(o."exchangeRate", 1) AS "functionalSubtotal"
FROM "SalesOrder" o
JOIN bi.company_zones z ON z."organizationId" = o."organizationId"
JOIN "SalesOrderLine" l ON l."orderId" = o.id
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "Partner" c ON c.id = o."partnerId"
LEFT JOIN "Branch" b ON b.id = o."branchId"
WHERE o."organizationId" = current_setting('app.org_id', true)
  AND o."deletedAt" IS NULL;

CREATE OR REPLACE VIEW reporting.sales_register AS
SELECT d."organizationId", 'document' AS source, d.id AS "documentId", d."documentNumber",
       d."documentType"::text AS "documentType", d.status::text AS status, company_day(d."issueDate", z.zone) AS "issueDate",
       d."branchId", b.name AS "branchName", d."partnerId", c.name AS "customerName",
       CASE WHEN cd."sourceKind" IN ('sale', 'sale_down_payment', 'sale_milestone')
                 THEN CASE WHEN cd."sourceKind" = 'sale' AND EXISTS (SELECT 1 FROM "SalesOrder" x
                                WHERE x.id = cd."sourceId" AND x."saleType" = 'direct')
                      THEN 'direct_sale' ELSE 'order' END
            WHEN cd."sourceKind" = 'cash_sale' THEN 'cash'
            WHEN cd."sourceKind" IN ('fleet_delivery', 'fleet_charges') THEN 'fleet'
            WHEN cd."sourceKind" = 'project_contract' THEN 'project'
            WHEN cd."sourceKind" = 'collections_fee' THEN 'fee'
            WHEN cd."sourceKind" = 'recurring' THEN 'recurring'
            WHEN cd."sourceKind" = 'counterpart' THEN 'counterpart'
            WHEN cd."sourceKind" = 'opening_balance' THEN 'opening'
            WHEN EXISTS (SELECT 1 FROM "IntercompanyTransaction" x WHERE x."sourceDocumentId" = cd.id) THEN 'intercompany'
            WHEN cd."tableId" IS NOT NULL OR cd."sourceType" LIKE 'pos%' THEN 'pos'
            WHEN cd."sourceKind" IS NULL THEN 'direct'
            ELSE 'manual' END AS channel, d."sourceKind", l."lineNumber", l."productId",
       p.code AS "productCode", p.name AS "productName", l.description, l.quantity,
       COALESCE(l."uomFactor", 1) AS "uomFactor", l."unitPrice", l."discountPercent", l.subtotal,
       COALESCE(l."taxAmount", 0) AS "taxAmount", l.total, s.sg * l.subtotal AS "signedSubtotal",
       s.sg * COALESCE(l."taxAmount", 0) AS "signedTax", fx.rate AS "exchangeRate",
       s.sg * l.subtotal * fx.rate AS "functionalSubtotal",
       s.sg * COALESCE(l."taxAmount", 0) * fx.rate AS "functionalTax"
FROM "Document" d
JOIN bi.company_zones z ON z."organizationId" = d."organizationId"
JOIN "DocumentLine" l ON l."documentId" = d.id
CROSS JOIN LATERAL (SELECT CASE WHEN d."documentType"::text = 'credit_note' THEN -1 ELSE 1 END AS sg) s
CROSS JOIN LATERAL (SELECT CASE WHEN d."currencyId" IS NULL AND d."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" IN ('invoice', 'credit_note') AND fe."sourceId" = d.id
                                                  AND fe."reversedEntryId" IS NULL), d."exchangeRate") END AS rate) fx
LEFT JOIN "Document" rd ON rd.id = d."reversedDocumentId"
JOIN "Document" cd ON cd.id = COALESCE(rd.id, d.id)
LEFT JOIN "Product" p ON p.id = l."productId"
LEFT JOIN "Partner" c ON c.id = d."partnerId"
LEFT JOIN "Branch" b ON b.id = d."branchId"
WHERE d."organizationId" = current_setting('app.org_id', true)
  AND d."documentType"::text IN ('sales_invoice', 'credit_note')
  AND d.status::text IN ('posted', 'paid')
UNION ALL
SELECT v."organizationId", 'pos', v.id, v."invoiceNumber", 'pos_invoice', v.status::text, company_day(v."issueDate", z.zone),
       v."branchId", b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name,
       i.description, i.quantity, COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", i.subtotal,
       COALESCE(i."taxAmount", 0), i.total, i.subtotal, COALESCE(i."taxAmount", 0), fx.rate,
       i.subtotal * fx.rate, COALESCE(i."taxAmount", 0) * fx.rate
FROM "Invoice" v
JOIN bi.company_zones z ON z."organizationId" = v."organizationId"
JOIN "InvoiceItem" i ON i."invoiceId" = v.id
CROSS JOIN LATERAL (SELECT CASE WHEN v."currencyId" IS NULL AND v."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" IN ('pos_invoice') AND fe."sourceId" = v.id
                                                  AND fe."reversedEntryId" IS NULL), v."exchangeRate") END AS rate) fx
LEFT JOIN "Product" p ON p.id = i."productId"
LEFT JOIN "Partner" c ON c.id = v."partnerId"
LEFT JOIN "Branch" b ON b.id = v."branchId"
WHERE v."organizationId" = current_setting('app.org_id', true)
  AND v.status::text IN ('posted', 'paid', 'refunded')
UNION ALL
SELECT r."organizationId", 'pos', r.id, v."invoiceNumber", 'pos_refund', 'posted', company_day(r."createdAt", z.zone), v."branchId",
       b.name, v."partnerId", c.name, 'pos', NULL, i."lineNumber", i."productId", p.code, p.name, i.description, rq.qty,
       COALESCE(i."uomFactor", 1), i."unitPrice", i."discountPercent", rq.sub, rq.tax, rq.sub + rq.tax, -rq.sub,
       -rq.tax, fx.rate, -rq.sub * fx.rate, -rq.tax * fx.rate
FROM "PosRefund" r
JOIN bi.company_zones z ON z."organizationId" = r."organizationId"
JOIN "Invoice" v ON v.id = r."invoiceId"
CROSS JOIN LATERAL (SELECT CASE WHEN v."currencyId" IS NULL AND v."exchangeRate" = 1 THEN 1
                                ELSE COALESCE((SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" = 'pos_refund' AND fe."sourceId" = r.id
                                                  AND fe."reversedEntryId" IS NULL),
                                              (SELECT sum(fj."baseDebit" + fj."baseCredit") / NULLIF(sum(fj.debit + fj.credit), 0)
                                                 FROM "JournalEntry" fe JOIN "JournalLine" fj ON fj."journalEntryId" = fe.id
                                                WHERE fe."sourceType" = 'pos_invoice' AND fe."sourceId" = v.id
                                                  AND fe."reversedEntryId" IS NULL), v."exchangeRate") END AS rate) fx
CROSS JOIN LATERAL (SELECT e ->> 'lineId' AS line, COALESCE((e ->> 'quantity')::numeric, 0) AS qty,
                           COALESCE((e ->> 'subtotal')::numeric, 0) AS sub,
                           COALESCE((e ->> 'taxAmount')::numeric, 0) AS tax
                      FROM jsonb_array_elements(r.items::jsonb) e) rq
LEFT JOIN "InvoiceItem" i ON i.id = rq.line
LEFT JOIN "Product" p ON p.id = i."productId"
LEFT JOIN "Partner" c ON c.id = v."partnerId"
LEFT JOIN "Branch" b ON b.id = v."branchId"
WHERE r."organizationId" = current_setting('app.org_id', true);
