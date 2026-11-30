# ADR-S100 — Restaurant tips: a liability, taken with the payment, paid out from the drawer

- Status: **accepted** (owner decisions 2026-11-30: tips are not revenue; Dr tender / Cr a new "Tips payable"
  liability; kept out of sales, invoice and Z sales totals and shown on their own; entered in the payment dialog inside
  the idempotent settle / checkout; paid out at shift close as a `pay_out` with reason tips; card and mobile-money tips
  are also paid out from drawer cash; reuse an existing cash-movement permission).
- Extension: post-parity (POS restaurant W8b). Migration **V745** (one new table `PosTip`, RLS like V742/V743). Stacked
  on ADR-S099 (service charge).

## Context

Restaurants take tips with the bill (cash left on the table, or added to the card payment) and hand them to staff at
the end of the shift. Nest had no tips. Booking a tip as a sale overstates revenue and VAT; leaving it off the books
leaves the drawer and the card settlement unexplained.

## Decision

1. **Input.** `tip = {amount > 0, method ∈ cash | card | mobile_money | bank, accountId?, staffUserId?}` is an optional
   field on `POST /pos/checkout`, `POST /pos/tabs/:tableId/settle`, `POST /pos/orders/:id/settle`,
   `POST /pos/split-bills/:billId/settle` and `POST /pos/invoices/:id/payments`. Validated by the DTO (400 with the
   class-validator style messages). Refused (400):
   - without the new `tips` capability (on only in the `restaurant` profile; overridable) → "Tips are not enabled at
     this point of sale";
   - with `settleMode: credit` → "A tip is taken with a payment, not on credit";
   - without an open register → "Select an open register to take a tip";
   - a tender account that `TenderAccount.resolve` refuses (same rules and messages as a payment).
   All of this is checked before the order is invoiced, so a refused tip moves no money.
2. **Same transaction as the payment.** `PosInvoiceService.receivePayment` records the tip after the payments, inside
   the payment's transaction and the request's `Idempotency-Key` outcome. One tip per invoice (unique index
   `PosTip_invoice_key`): a replay or a recovered retry returns the recorded tip, never a second one. The response
   gains `tip {id, amount, method, staffUserId}` only when a tip was taken.
3. **GL.** Account **Tips Payable, code 2190, category `current_liability`, mapping `pos_tips_payable`**, created on
   first use by `AccountResolverService.ensureByCode` (2190 is free in the COA template and in every module).
   - Cash tip: a drawer `pay_in` CashMovement (reason "Tip on INV-…", counterpart 2190) through the new
     `CashSessionService.recordSystemMovement`, which posts the standard movement journal: **Dr drawer / Cr 2190**. The
     drawer's expected cash grows by the tip.
   - Card / mobile-money / bank tip: journal `sourceType pos_tip`: **Dr the tender account / Cr 2190**. Tracked tender
     accounts (counted at close) expect it like a receipt (`SessionReconciliation.sessionProviderExpectations`).
   - Nothing touches the invoice, AR, revenue or VAT.
4. **Change.** With a cash tip, change = cash handed − tenders − cash tip (the tip is kept from the change; the handed
   cash must cover it).
5. **Pay-out.** `POST /pos/tips/payout {cashSessionId, amount, reason?, staffUserId?}` (`cash_session:cash_out`,
   `Idempotency-Key` required, 200 like `POST /cash-sessions/movement`): a drawer `pay_out` (counterpart 2190) — **Dr
   2190 / Cr drawer** — on any open shift of the organisation: the pay-out is a supervisor's act at shift close, authorised by
   `cash_session:cash_out` (cashiers normally lack it; an owner-only rule, found by the pilot drill, left a cashier's
   tips unpayable — `PosTipsIT.managerPaysOutCashierShift`). Scope = **the cash
   session**: never more than the shift's outstanding tips (collected − paid out, all methods, because card and
   mobile-money tips are also paid out from drawer cash) → 400 "Tips paid out cannot exceed the tips payable for this
   shift (<n>)"; never more than the drawer's expected cash → 400 "The drawer does not contain enough cash for this
   movement". `GET /pos/tips?cashSessionId=` (`cash_session:read`) returns the shift's tips summary. Another
   organisation's shift is 404.
6. **Reports.** The X/Z report gains, only for a shift with tips, `totals.tipsCollected`, `tipsByMethod`,
   `tipsPaidOut`, `tipsOutstanding`. Sales, invoice and revenue totals never include tips. Cash tips and tip pay-outs
   are drawer movements, so `payInsTotal`, `payOutsTotal` and `expectedCash` include them: expected drawer cash =
   previous expected + cash tips − tips paid out.
7. **Rows.** `PosTip` (V745): one row per tip (`kind tip`, with invoice, method, account, movement or journal) and per
   pay-out (`kind payout`, with its movement). RLS policy `tenant_isolation` like V742 / V743.
8. **Offline / Android.** Android sends no tip; old clients are unchanged. A web till queues `tip` with the offline
   sale and it is recorded on replay (the replayed checkout runs the same code); an offline shift close cannot pay
   tips out (the pay-out route is online only).
9. **Web.** Payment dialog tip input (amount + method among cash and the bill's non-cash methods; a non-cash tip goes
   to the account of the matching tender), split-bill payments too; shift close "Tips" panel with "Pay out tips";
   capability toggle "Tips at payment, paid out from the drawer". Pure logic in `features/pos/tips.ts`.

## Journal proofs (bill 118,000 = 100,000 + VAT 18,000)

| Event | Dr | Cr |
|---|---|---|
| Sale | AR 118,000 | Sales 100,000 · VAT 18,000 (unchanged by the tip) |
| Cash payment | Drawer 118,000 | AR 118,000 |
| Cash tip 5,000 (customer hands 130,000, change 7,000) | Drawer 5,000 | Tips Payable 2190 5,000 |
| Card tip 3,000 on a card-paid bill | Card settlement account 3,000 | Tips Payable 2190 3,000 |
| Tip pay-out 6,000 | Tips Payable 2190 6,000 | Drawer 6,000 |

Expected drawer cash: 0 float + 118,000 + 5,000 − 6,000 = 117,000. Tips Payable after the shift: 5,000 + 3,000 −
6,000 = 2,000 credit, still owed to staff (see Consequences for tips left unpaid at close).
Sales total for the shift: 236,000 for two bills; tips appear only as `tipsCollected 8,000`, `tipsPaidOut 6,000`.

## Consequences and risks

- Pay-out scope is the cash session. Tips left unpaid when a shift closes stay on 2190 and cannot be paid out through
  a later shift's pay-out route (its own tips cap it); the manager pays them through a normal pay-out to account 2190
  (`POST /cash-sessions/movement`, `pay_out`, counterpart 2190), which the X/Z shows in `payOutsTotal` only.
- Card / mobile-money tips are cash leaving the drawer at pay-out while the money arrives on the card / wallet
  account: the drawer may run short of float for pay-outs; the drawer-cash check refuses the pay-out then.
- No manager PIN for the pay-out (the owner chose permission reuse); `cash_session:cash_out` is held by managers in the
  demo roles.
- `PosTip` is read by `SessionReconciliation` (accounting) with SQL, the same way it already reads POS tables.
- Tips are not shown on the receipt (they are not part of the invoice); the payment response carries them.

## Rollback

Turn the `tips` capability off: no new tip is accepted, pay-outs stay possible for tips already taken. Rolling back
the build leaves `PosTip` and account 2190 in place; older code ignores both, and the journals already posted stay
valid (each entry is balanced and self-describing: `cash_movement` or `pos_tip`). Rollback is not recovery: a wrong
tip is corrected with a reversing manual journal or a pay-out, never by editing rows.

## Tests

`PosTipsIT` (8, red 8/8 before the change, green after): cash tip GL + change + drawer; card tip GL; X-report tips on
their own and sales excluding them; replay with the same Idempotency-Key posts once; refusals (method, credit,
capability); pay-out GL, expected cash and the limit; 403 without `cash_session:cash_out` and 404 for another
organisation; Z-report frozen at close. `PosSaleIT` authorization matrix (243 routes). Web `tips.test.ts`.
