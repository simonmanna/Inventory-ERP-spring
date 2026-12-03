-- SF-26: units lost on a delivery (damaged in transit, short at the customer) that the business decides to send again
-- on the same order. They count as open for delivery again; the next trip delivers them.
ALTER TABLE "SalesOrderLine" ADD COLUMN "qtyRedeliver" NUMERIC(14, 3) NOT NULL DEFAULT 0 CHECK ("qtyRedeliver" >= 0);
