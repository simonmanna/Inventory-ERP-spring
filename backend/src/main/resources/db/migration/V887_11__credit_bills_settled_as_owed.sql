-- Till sales on credit that were paid in the back office: their settlement status had not followed what is owed, so a
-- paid one stayed on Point of Sale > Receivables with 0. Only this status changes, no amount and no entry. Written-off,
-- refunded and cancelled sales stay as they are. A program without this change runs on the new database as before.
--
-- The version is 887.11 on purpose, like those before it: 888 and up are reserved for work that is not merged yet.
UPDATE "Invoice" i
SET "settlementStatus" = w.status::"InvoiceSettlementStatus"
FROM (SELECT id, CASE WHEN "amountResidual" <= 0 THEN 'settled' WHEN "amountPaid" > 0 THEN 'partially_settled'
             ELSE 'unsettled' END AS status
      FROM "Invoice"
      WHERE "paymentMode"::text = 'credit' AND status::text IN ('posted', 'paid')
        AND "settlementStatus"::text <> 'written_off') w
WHERE i.id = w.id AND i."settlementStatus"::text <> w.status;
