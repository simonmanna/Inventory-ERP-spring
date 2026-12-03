-- SF-20: optionally, a cash order's goods leave only once the order is paid (receipts and deposits held for it cover
-- its total). Off by default: today's behaviour (cash orders may be delivered before payment) is kept.
ALTER TABLE "SalesSettings" ADD COLUMN "cashPaidBeforeDelivery" BOOLEAN NOT NULL DEFAULT false;
