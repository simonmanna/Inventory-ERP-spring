-- ADR-S106 (POS multi-currency tender), MC-2: a drawer movement of its own for change.
--
-- Change in the company's currency for a sale paid in the same currency is netted on the sale's movement, as before.
-- When the tender was in another currency there is no inflow to net it on: the company's drawer only gives money out.
-- That is a 'change' movement. It is written only when a till takes a tender in another currency.
--
-- Alone in this migration: a new enum value cannot be used in the transaction that adds it (V873 uses it).
ALTER TYPE "CashMovementType" ADD VALUE IF NOT EXISTS 'change';
