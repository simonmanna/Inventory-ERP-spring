-- ADR-S106 (POS multi-currency tender), MC-1: till rates.
--
-- 1. Two rate types of their own: till_buy (taking payment) and till_sell (giving change or a refund). No existing
--    lookup asks for them, so no other transaction can pick a till rate up.
-- 2. A till rate is evidence. It is entered with a reason, keeps the rate it replaced, and is never edited or deleted.
--    The one change allowed is the decision on a pending rate (status, approvedBy, approvedAt). Same escape as the
--    other evidence tables (an operator-run organization purge, app.evidence_purge).
-- 3. Rate policy context 'pos': whether a till rate needs a second person.
--
-- Additive: wider CHECK lists, two nullable columns, one trigger that lets every other rate type through.
-- No existing row changes.

ALTER TABLE "CurrencyRate" DROP CONSTRAINT "CurrencyRate_rateType_check";
ALTER TABLE "CurrencyRate" ADD CONSTRAINT "CurrencyRate_rateType_check"
    CHECK ("rateType" IN ('official', 'bank', 'cash', 'market', 'till_buy', 'till_sell'));

ALTER TABLE "CurrencyRate"
    ADD COLUMN reason         TEXT,
    ADD COLUMN "previousRate" NUMERIC(18, 8);

-- A till rate belongs to one company and always says why it was entered.
ALTER TABLE "CurrencyRate" ADD CONSTRAINT "CurrencyRate_till_rate_check"
    CHECK ("rateType" NOT IN ('till_buy', 'till_sell')
        OR ("organizationId" IS NOT NULL AND reason IS NOT NULL AND btrim(reason) <> ''));

CREATE OR REPLACE FUNCTION guard_till_rate() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
  IF evidence_purge_enabled() THEN RETURN COALESCE(NEW, OLD); END IF;
  IF TG_OP = 'DELETE' THEN
    IF OLD."rateType" NOT IN ('till_buy', 'till_sell') THEN RETURN OLD; END IF;
  ELSE
    IF OLD."rateType" NOT IN ('till_buy', 'till_sell') AND NEW."rateType" NOT IN ('till_buy', 'till_sell') THEN
      RETURN NEW;
    END IF;
    IF OLD."rateType" IN ('till_buy', 'till_sell') AND OLD.status = 'pending' AND NEW.status IN ('approved', 'rejected')
       AND NOT evidence_row_changed(to_jsonb(OLD), to_jsonb(NEW), ARRAY['status', 'approvedBy', 'approvedAt']) THEN
      RETURN NEW;
    END IF;
  END IF;
  RAISE EXCEPTION 'CurrencyRate % is a till rate and cannot be %; enter a new rate instead', OLD.id, lower(TG_OP) || 'd'
    USING ERRCODE = 'integrity_constraint_violation';
END $$;

DROP TRIGGER IF EXISTS "CurrencyRate_till_rate_guard" ON "CurrencyRate";
CREATE TRIGGER "CurrencyRate_till_rate_guard" BEFORE UPDATE OR DELETE ON "CurrencyRate"
    FOR EACH ROW EXECUTE FUNCTION guard_till_rate();

-- The policy of the 'pos' context always names the buy rate; the sell rate follows it (same entry, same decision).
ALTER TABLE "FxRatePolicy" DROP CONSTRAINT "FxRatePolicy_context_check";
ALTER TABLE "FxRatePolicy" ADD CONSTRAINT "FxRatePolicy_context_check"
    CHECK (context IN ('sales', 'purchase', 'goods_receipt', 'expense', 'payment_in', 'payment_out', 'treasury',
        'deposit', 'revaluation', 'opening_balance', 'pos'));
ALTER TABLE "FxRatePolicy" DROP CONSTRAINT "FxRatePolicy_rateType_check";
ALTER TABLE "FxRatePolicy" ADD CONSTRAINT "FxRatePolicy_rateType_check"
    CHECK ("rateType" IN ('official', 'bank', 'cash', 'market', 'till_buy'));
ALTER TABLE "FxRatePolicy" ADD CONSTRAINT "FxRatePolicy_pos_check"
    CHECK ((context = 'pos') = ("rateType" = 'till_buy'));
