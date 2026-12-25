-- Purchases: when the supplier is paid and how are two things (docs/spec/procurement.md, "Payment timing and method").
--
-- "PurchaseOrder"."paymentType" is the timing: cash = immediate, on receipt; credit = later. Receiving the goods does not
-- pay the supplier in either case. How a payment was made belongs to the payment: the method, and the account the money
-- left. Both columns are empty on the rows there are: not recorded then.
--
-- The version is 879.2.1 on purpose: after 879.2 and before 879.3 and 880, which belong to branches that are not merged
-- yet. Flyway applies versions in order, so a higher number here would lock those out.

ALTER TABLE "PurchasePayment"
    ADD COLUMN method      TEXT CHECK (method IN ('cash', 'bank', 'mobile_money', 'cheque')),
    ADD COLUMN "accountId" TEXT REFERENCES "Account" (id);

-- An order that is paid on receipt is unpaid until a payment is recorded. It used to have no payment status before.
UPDATE "PurchaseOrder" SET "paymentStatus" = 'not_paid' WHERE "paymentType" = 'cash' AND "paymentStatus" IS NULL;

-- Payments never exceed the order (V1). The rule left orders of type cash out; every payment is recorded by hand now, so
-- it holds for all orders. It looks at a payment when it is written: rows that exist are not touched.
CREATE OR REPLACE FUNCTION public.purchase_payment_not_over_po() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
  po_total DECIMAL(20,6);
  paid DECIMAL(20,6);
BEGIN
  SELECT "totalAmount" INTO po_total FROM "PurchaseOrder" WHERE id = NEW."purchaseOrderId" FOR UPDATE;
  IF NOT FOUND THEN
    RETURN NULL;
  END IF;
  SELECT COALESCE(SUM(amount), 0) INTO paid FROM "PurchasePayment"
   WHERE "purchaseOrderId" = NEW."purchaseOrderId";
  IF paid > po_total + 0.000001 THEN
    RAISE EXCEPTION 'PurchasePayment total % exceeds purchase order total %', paid, po_total
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NULL;
END;
$$;
