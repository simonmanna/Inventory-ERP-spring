-- ADR-S099 (POS restaurant W8): restaurant service charge.
-- A bill's service charge is an ordinary InvoiceItem (its own revenue account, its own tax) marked by "lineKind", so
-- receipts, the Z-report, item reports and refunds can tell it apart from the sold items. Additive and nullable:
-- every existing row (and every bill without a service charge) keeps NULL.
ALTER TABLE "InvoiceItem" ADD COLUMN IF NOT EXISTS "lineKind" TEXT;

COMMENT ON COLUMN "InvoiceItem"."lineKind" IS
    'NULL = a sold item; ''service_charge'' = the POS service-charge line (ADR-S099).';
