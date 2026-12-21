-- A delivery order closed short hands its undelivered goods back to the invoice (data.stockAwaitingDelivery), which may
-- then get a new delivery order for the rest. The source key only freed cancelled orders, so that second order always
-- failed on it. A closed order no longer holds the key; the services still refuse a second live order per source.
DROP INDEX "FleetDeliveryOrder_source_key";
CREATE UNIQUE INDEX "FleetDeliveryOrder_source_key" ON "FleetDeliveryOrder" ("organizationId", "sourceType", "sourceId")
    WHERE "sourceId" IS NOT NULL AND status NOT IN ('cancelled', 'closed');
