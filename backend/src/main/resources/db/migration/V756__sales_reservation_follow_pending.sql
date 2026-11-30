-- IIP R1 (P3-7): a sales order whose reservations could not be re-planned after a fulfilment rebuild (the follow-up
-- runs after the rebuild commits, in its own transaction). The nightly sales reconcile re-runs it and clears the flag.
ALTER TABLE "SalesOrder" ADD COLUMN "reservationFollowPending" boolean NOT NULL DEFAULT false;
CREATE INDEX "SalesOrder_reservationFollowPending_idx" ON "SalesOrder" ("organizationId")
    WHERE "reservationFollowPending";
