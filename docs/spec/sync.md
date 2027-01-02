# Offline sync — `sync`

| | |
|---|---|
| Phase | P6 |
| Nest source | `reference/nest-api/src/modules/sync` |
| Routes | 8 — full table: [generated/sync.md](generated/sync.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.sync` |

## Purpose

Device registration and revocation, incremental pull of catalog/state per scope, batched push of offline operations with per-op idempotency, dead letters.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| devices | register, list, revoke |
| pull | `GET /sync/pull?cursor=&scopes=` |
| push | `POST /sync/push` |
| dead letters | list, counts, resolve |

## Business rules to reproduce exactly

1. Authority: the LAN Postgres is the source of truth; "a sale must never be blocked" — ambiguous cases apply the sale and flag the discrepancy.
2. Pull: opaque base64 JSON cursor with one server-clock watermark per scope; returns rows with `updatedAt > watermark − 5 s`; tombstones via `deletedAt`. Delta scopes: menuItems (aggregate), menuCategories, modifierGroups, taxes, posTables, cashRegisters, staff (incl. bcrypt pinHash), settings, products, productCategories, productPackagings, partners, reservations, stockLevels, suppliers. Full every time: paymentMethods, ledgerAccounts (with roles + balances), expenseCategories, stockLocations.
3. Push: ops strictly increasing `deviceSeq`; each op runs through `IdempotencyService.executeWithKey(opId)` with the actor's current permissions and calls the same services as the online endpoints; result per op `{ opId, status, httpStatus, error, mapping, finalNumbers }`; client-minted ids mapped to server ids; dependent op whose dependency failed → 424; `provisionalNumber` (e.g. `D1-000042`) replaced by final numbers; failures → `SyncOpDeadLetter`; open dead letters block cash-session close; device `lastPushSeq` tracked.
4. Op types: `SYNC_OP_TYPES` in the Nest source (cash_session.open/close/movement, sale.checkout, tab.settle, sale.refund, sale.void, reservation.*, customer/setting/menu*/modifierGroup/accompanimentGroup/tax/product/productCategory/cashRegister/posTable upsert|delete, staff.pinChange, message.send/markRead, stock.in/out/count, expense.create).

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

—

## Scheduled jobs

—

## Notes and pitfalls

- Spec: `docs/legacy/sync-protocol.md`. Android client in the legacy repo `apps/android` uses Retrofit against these exact shapes.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/sync-*.json` — zero unexplained diffs
- [ ] Web screens for this module work against Spring (no console errors)
- [x] `docs/PORT_STATUS.md` updated

## Deviations

- Post-parity hardening (owner-approved 2026-11-10): a dead-lettered push operation is stored with `managerPin`,
  `incomingPin`, `overridePin`, `pin`, `password` and `approvalToken` replaced by `[redacted]` (Nest stored the raw
  payload). `cash_session.open` replays pass no shortage approval, so an offline open that would remove cash from the
  drawer is not auto-adjusted. See `docs/spec/pos.md` "Post-parity hardening".

- **Phase I6 (Android POS integrity), additive wire changes:** pull gains the `productVariants` scope (id,
  productId, sku, barcode, name, effective `price` = `ProductVariantService.PRICE_SQL`, isActive, `deletedAt`
  tombstones from the variant or its product), `tax.isInclusive` on product rows, and a top-level
  `currency: {code, decimalPlaces}` (null when the organisation has none). Push gains the `kitchen.void` op
  (reason + manager approval for the `void` override kind, PIN re-verified; wastes the menu item's recipe / the product
  at the shift's register location via `KitchenWaste.recordDeviceVoid`, ledger-deduplicated per op line; audit
  `PosDevice cancel item_void`). `sale.refund` lines may name a sale line by `lineNumber` (1-based position) instead of
  the invoice-item id. Older devices are unaffected. Tests `SyncDeviceIntegrityIT`.

- **LP2b, additive wire change:** push gains the `cash_drawer.open` op (payload `{ reason, sessionId?,
  cashRegisterId?, note?, referenceType?, referenceId? }`, `occurredAt` from the op). It runs
  `PosCashDrawerService.record` as the actor, exactly like `POST /pos/cash-drawer/openings`; `sessionId` may be the
  client id of a `cash_session.open` in the same batch, and a failed open fails it with 424. The Android "No sale"
  action queues it with reason `no_sale`. Older devices are unaffected. Test `PosCashDrawerIT#syncPush`.
- **AI-0 (ADR-S102), additive wire change:** push gains the `sale.line_removed` op (cart lines removed before they
  reached the kitchen; payload and refusals in `docs/spec/pos.md` "Cart line removals"). It runs
  `PosCartLineRemovalService.record` as the actor; rows are keyed by op id and line number, so a resent op records
  nothing new. A branch server relays it to HQ like `cash_drawer.open`. The catalog now has 50 types (with the R-series `pos.line_void`). Older devices are
  unaffected. Test `PosCartLineRemovalIT`.

- **`stock.count` is one transaction (Phase I5, audit S-5).** Opening the spot count, entering the device's figures and
  submitting commit together; a refused count (e.g. "Choose a variant for …") leaves no draft count open. Test
  `SyncIT.stockCountPerVariant`.

- **Offline refund / void of a sale whose stock posting is pending (R1, P1-3, owner-approved 2026-11-23).** A restocking
  `sale.refund` / `sale.void` first processes the sale's not-done stock-posting jobs (its invoice's and its order's)
  through the claimed `processStockPostingJob` (outside the op's ledger anchor, like the shift-close drain). If one is
  still not done, the refund applies with `stockDisposition = hold` (no restock) and an `offline_held_posting`
  exception records the refund and lines for a supervisor; it is no longer dead-lettered with 400 `Resolve pending
  stock posting before restocking this return`. Exactly once: the opId (SyncLedger + IdempotencyService), the invoice
  lock and refunded quantities in `refund`. Test `SyncInventoryReplayIT.saleAndVoidInOnePush`.
- **Offline transfer receipt applies exactly once, crash-safe (R1, P1-13, owner-approved 2026-11-23).** Each waiting
  `offline_awaiting_dispatch` receipt is applied in ONE transaction: claim the row (`FOR UPDATE SKIP LOCKED`,
  `status = 'open'`), receive under the idempotency key `offline-receipt:<exceptionId>`, mark it resolved. A crash rolls
  all three back (no "applying" state is stored); a concurrent applier (sync job / dispatch sync) skips the row; a
  refusal rolls back and a new transaction marks the row held with the reason. Tests `SyncInventoryRecoveryIT`.
- **Device time accepted and flagged, never refused (IPR 1b SW-7, ADR-S088, integrator decision P15-1; owner
  sign-off pending).** `occurredAt` more than `inventory.maxFutureEffectiveMinutes` (5) ahead of the server is replaced
  by the receive time and raises an `offline_clock_skew` exception; older than `inventory.maxBackdateDays` (7) is kept
  and raises `offline_late_sync`. Both report-only, for every op type (Nest and the previous build answered 400
  "occurredAt is in the future — check the device clock" / "occurredAt is more than 7 days old — check the device
  clock" and dead-lettered the op). A malformed `occurredAt` is still 400. Duplicate protection by opId is unchanged.
- **Offline stock moves at the device time (IPR 1b M-1).** Every stock move an op makes (stock.in/out, transfers,
  waste / kitchen.void, goods receipts, the later approval of an offline adjustment, a receipt applied when its
  dispatch arrives) records the op's (clamped) `occurredAt` as `effectiveAt`. Offline work is exempt from a count
  freeze and from the back-office backdating limit.
- **`stock.count` keeps the device figure (IPR 1b X-1c).** The line stores the counted quantity as counted and
  `countedAt` = the op's (clamped) device time; the carry-forward happens when the count posts, by effective time.
  Before, the line stored counted + movements written since `occurredAt` (by `createdAt`), which counted a sale made
  before the count but synced after it twice. The variance posted is the same for in-order work. A spot count on a
  location that already has an open count of another type now fails with 409 (one draft per location).


### IPR review 1 (2026-11-27, awaiting owner approval)

- **Device count held behind another open count (review 2, N5).** A `stock.count` op on a location where a back-office
  count of another type is open no longer fails with 409: the op is applied, nothing is posted, no second draft is
  opened, and an `offline_held_posting` exception keeps the counted lines (`payload.lines`, `blockingCountCode`) for
  staff. The result is `{id, held: true, mapping: {countHeldId}}`.
- **Drain before the op transaction (review 2, N1).** The sale stock postings of the counted location are drained
  before the `stock.count` op transaction opens (outside the ledger anchor), not inside it.
- **Time flags never anchor the ledger row.** The `offline_clock_skew` / `offline_late_sync` row of an op is written
  outside the op's ledger anchoring, so a service op that then fails stays retryable.

### Android till review A0–A2 (2026-12-01, awaiting owner approval)

From the Android POS release review (findings B2, B3, H1–H4, H8). Protocol-2 additions; no Nest counterpart.

- **Service charge on replayed sales (B2, decision D2).** The `settings` pull scope also returns a synthetic row
  `pos.serviceCharge` (`id` = `key`) whose `value` is the resolved policy (`PosServiceCharge.deviceView`: `active`,
  `percent`, `appliesTo`, `lineLabel`, `effectiveTaxId`, `moneyScale`). A `sale.checkout` payload with
  `serviceChargeApplied: true` is re-priced **with** the charge; without the flag (older tills) it is kept without it,
  as before.
- **No second kitchen ticket (H1).** `sale.checkout` with `kitchenFired: true` (the till printed the KOT for every
  line) is not fired to the kitchen again at sync.
- **Table held on the web (H2).** A replayed dine-in sale whose table has an open web order is recorded without the
  table and a note (`Offline sale for a table held by order …`), instead of a 409 dead letter. Online orders keep 409.
- **`setting.set pos.mode` needs `setting:update` (H3)**, like `PATCH /pos/settings`; otherwise 403
  `Changing the POS mode needs the setting:update permission`.
- **Correction after recovery (H4).** An op whose `supersedesOpId` was already recovered by a supervisor (dead letter
  `resolved` with `recoveredAt`, or `retried`) or applied is refused: 409 `SUPERSEDED_ALREADY_APPLIED`, not retryable,
  nothing applied (declared in `contract-tests/sync-protocol/contract.json`).
- **Revocation is explicit (H8).** A revoked device's 401 keeps the message `A valid X-Device-Token is required` and
  adds `code: DEVICE_REVOKED`; the Android till wipes staff/enrollment only on that code.
- Tests: `SyncAndroidReplayIT` (6), `SyncProtocolContractIT`.

### Other currencies and cash rounding on the Android till (ADR-S106, 2026-12-24, awaiting owner approval)

Additive; no migration, no new op type. An app that does not know a row stores it and goes on as before.

- **Two more rows of the `settings` pull scope,** sent with every settings pull (`SyncPullService.withTillSettings`):
  - `pos.cashRounding`: `{increment, mode, appliesTo}` as in the POS settings; `increment` 0 rounds nothing.
  - `pos.tillCurrencies`: `{enabled, baseCurrency, currencies[], drawers[], rateOldAfterHours}`. The currencies are those of
    `GET /pos/till-currencies` with the rates in force and their ids. `drawers[]` names the drawers of other currencies a
    shift would open with (offered at the tills, or still holding money): `cashRegisterId`, `currencyCode`, `decimals`,
    `accountId` and `balance`, what the ledger holds in it. `enabled` is false while the release switch is off.
- **Accounts held in another currency** (`ledgerAccounts` scope): `currencyCode`, the `balance` in that currency, and roles
  that carry it (`pay_in:USD`, `pay_out:USD`, `float_source:USD`, `drawer:USD`). They have none of the plain roles and never
  `expense_payment`. A till of before offered such an account for a movement in the company's currency, which the server
  refuses; now it does not find it. A payment method whose account is held in another currency has `accountCurrency`, as in
  `GET /pos/payment-methods`.
- **What a phone sends** are the members the web till sends, in the ops that were there: `tenders[]` with `tenderCurrency`,
  `tenderAmount`, `rateId`, and `change[]` (`sale.checkout`); `openingCurrencies[]` (`cash_session.open`); `currency`
  (`cash_session.movement`); `closingCurrencies[]` (`cash_session.close`). `expectedTotal` is the bill as the till rounded it.
- **`cashRounding`** on `sale.checkout`, `sale.refund` and `sale.void` is new: `{increment, mode, appliesTo}`, the rule the till
  rounded the cash by. It holds for that operation instead of the company's present one when the company has had it
  (`OfflineReplay.CASH_ROUNDING`, `PosRounding.rule`; ADR-S106, section 12): a change of the setting keeps the rule it replaces
  in the POS settings (`retail.earlierCashRounding`, not part of `GET /pos/settings`). `{"increment": 0}` says that the till did
  not round. An app that was not told how to round does not send it.
- **`tillExpected`** on `cash_session.close` is new: `{cash, currencies: {code: amount}, accounts: {accountId: amount}}`, what the
  till expected by its own records for each thing it counted (`OfflineReplay.TILL_EXPECTED`). A reason and an approval in the
  same operation are about the differences to these figures. When the books expect something else where the count is off, the
  shift is closed with `varianceStatus` `pending_review`; the reason gets the note "(the books expected another amount than the
  till)" and `approvedById` stays (`CashSessionService.validateClosing`). Without the member a close is judged as before.
- **The day of a phone, checked in both directions.** `contract-tests/sync-protocol/till-currency/pull.json` is what the
  server sends; `android.json` is the batch a phone then records with it (float, sales, change, a pay-out, refunds, counts).
  `PosTillCurrencyPhoneIT` keeps the first current and replays the second: every bill at the phone's total, no price note, no
  difference in any drawer. The Android test `TillCurrencyGoldenTest` does the other half. `refunds-pull.json` and
  `refunds.json` are the same for a café's day of refunds (`RefundDayTest`): next to the operations the second file has
  `told`, what the phone said to give back for each refund, which has to be what the server books on each payment. The rule
  for the cash changes several times during that day.
- **A close from a device** whose count is not what the books hold, for a reason the device could not know (a sale booked at
  another price, an account to count that it was not told of), is `applied`: the shift is closed with `varianceStatus`
  `pending_review` (ADR-S106, section 12). It was a permanent `failed` before. So is a close that counted an account the
  office has removed since.
- The sums themselves are held together by one file of cases, `android/app/src/test/resources/till-currency-vectors.json`
  (written by `tools/till-currency-vectors/generate.py`, which shares no code with any of the three):
  `TillCurrencyVectorParityTest` (server), `till-currency-vectors.test.ts` (web), `TillCurrencyEngineTest` (Android).

## Extensions (ADR-S083 O0, owner-approved 2026-11-20)

Spring-only, additive. Every Nest route and member is unchanged. Full rules are in
`docs/adr/ADR-S083-offline-hybrid.md`; migrations `V593__sync_o0_foundations.sql`, `V594__sync_o0_corrections.sql`
(owner review corrections, 2026-11-21).

- **Applied-op ledger** `SyncAppliedOp` (permanent, unique per org + opId). Every op type is classified in
  `SyncOpCatalog`: 23 run in one op transaction with the ledger row (result staged before commit), 18 call services
  that own their transactions and anchor the row on their first business commit (`SyncLedger`). The ADR lists all 41.
  - The payload hash is key-order independent; pre-O0 idempotency records still replay.
  - Replays survive the loss of idempotency records.
  - The same opId with a different payload → `OP_ID_REUSED`.
  - A failed attempt that committed nothing frees its key, so the same opId can run again.
- **Push results** carry `code` and `retryable` on failed ops.
  - Ops may send `originChain` and `supersedesOpId`.
  - A batch `Idempotency-Key` is honoured.
  - One request per device works on ops at a time, and nothing runs behind an op that is still pending: a batch sent again
    while the first one is running answers `replayed` or `OPERATION_PENDING` per op (ADR-S083, "A batch sent again while
    the first one is still running").
  - The receipt of a sale carries the device and the number the till printed, like its invoice and order.
  - A `stock.count` 409 is `COUNT_CONFLICT`, definitive.
- **Dead-letter workflow** `open → investigating → resolved | retried | discarded`.
  - New routes `POST /sync/dead-letters/{id}/investigate`, `/retry` and `/recover` (POS__OVERRIDE).
  - Dead letters written before V593 are `LEGACY_UNKNOWN` (never retried server-side).
  - Additive list and count members.
- **Device lifecycle.**
  - Token expiry (`sync.deviceTokenTtlDays`, default 30): an expired token cannot pull.
  - Protocol-2 rotation on pull, with a 24 h grace for the previous token.
  - A revoked or expired device's pushes are never applied on its word (`occurredAt` is not evidence): already-applied
    ops replay, everything else is quarantined (`DEVICE_REVOKED` / `DEVICE_TOKEN_EXPIRED`) for supervisor recovery,
    which checks server sequence state (`lastAcceptedSeq`, gaps) and is audited.
  - `POST /sync/devices/{id}/policy` lowers the offline window per device.
- **Pull** adds `protocolVersion`, `serverId`, `offlinePolicy`, `deviceTokenExpiresAt`, `deviceBranchId`, and
  `deviceToken` (protocol 2 only).
  - `X-Sync-Protocol` is checked: an unsupported version gets 426 on pull, while push always accepts.
  - Protocol 2 deltas include tombstones for soft-deleted rows. This supersedes the "kept on purpose" note below for
    protocol-2 clients only.
- **Snapshots:** `POST /sync/snapshot`, `GET /sync/snapshot/{id}/page`, `POST /sync/snapshot/{id}/complete`. Paged,
  checksummed, resumable, and expiring after 1 h. Completion returns the delta cursor.
- **Menu-child triggers** bump `MenuItem.updatedAt` when its variants, modifier or accompaniment links, modifiers or
  options change.
- **Cash-session close (deviation, owner-requested 2026-11-21):** an open or investigating dead letter of a money op
  that belongs to the shift (payload names it, or it came from the shift's device) blocks `POST /cash-sessions/close`
  and `/{id}/force-close` with 409 `SYNC_DEAD_LETTERS_OPEN`. Nest only logged a warning. Override: optional
  `syncOverrideReason` with `pos:override`, audited. Client-reported pending ops still only warn.
- **Contract:** `contract-tests/sync-protocol/contract.json`, checked by `SyncProtocolContractIT` (no Nest
  counterpart).
- **Snapshot page bytes (O1):** `rows` is written into the page response as the exact bytes the checksum was computed
  over, so a client can verify a page against the raw body.
- **Web client (O1):** `web/src/lib/offline/` — see ADR-S083 "O1 — Web sync engine".
- **Cross-batch references (O2):** a client id in `cashSessionId` / `sessionId` / `invoiceId` / `reservationId`
  resolves through the applied-op ledger when the creating op was applied in an earlier batch (its `opId`, or a
  `cash_session.open` mapping key; same organization and device). Index: V595. Test: `SyncCrossBatchIT`.
- **Web POS (O2):** see ADR-S083 "O2 — Web POS on the protocol".
- **Read-only cached web app (O3):** client only, no wire change; see ADR-S083 "O3 as built" under S3.
- **Warehouse ops (O4):** push op types `transfer.dispatch`, `transfer.receive`, `stock.adjust`, `grn.receive`; the
  push result gains `outcome {state, reason?}` for them. `uomConversions` rows also say `pack` (ADR-S115: full ones have the pack
  price in this company), and then `salePrice` and `variantPrices {variantId: price}`. Pull scopes `openPurchaseOrders`, `transfers`, `lots`,
  `serials`, `uomConversions` are sent only when named and are limited to the device's branch; `stockLocations` rows
  gain `branchId`. New route `GET /sync/stock-discrepancies` (`inventory:read`). Columns `recordedOffline` /
  `occurredAt` on `StockTransfer`, `StockAdjustment`, `GoodsReceiptNote` (V596). See ADR-S083 "O4 as built".
- **Field sales (O5):** push op types `salesOrder.create`, `quote.create`, `payment.receive` (money); their result
  carries `outcome {state, reason?, total}`. Pull scopes `priceLists`, `paymentTerms`, `customerCredit`,
  `openSalesOrders`, `openInvoices` (named only, full sets, device branch; `priceLists` without lists that state another
  currency than the company's); `offlinePolicy` gains `offlineOrderCap`
  and `varianceTolerance`. New routes `GET /sync/sales-reviews`, `POST /sync/sales-reviews/{id}/resolve`,
  `GET /sync/payment-reconciliation`. V597: `recordedOffline` / `occurredAt` on `SalesOrder`, `SalesQuotation`,
  `Payment` (+ `offlineActorId`), table `SyncReviewItem`, `guard_payment` allows the one-time stamp. See ADR-S083
  "O5 as built". `GET /sync/payment-reconciliation` gives amounts in the company's currency, at the rate each payment
  was booked at; refused payments in another currency have no rate, so they are counted in `refusedForeign` and are not
  in `refusedAmount` (2026-12-22).
- **Android alignment (O6):** a protocol-2 push refuses a `deviceSeq` already used by another opId of the same device
  (409 `SEQ_REUSED`, dead letter, not retryable; V598 index). Protocol-1 clients are exempt. Android now sends
  protocol 2 (rotation, tombstones, S1 retries, corrections with `supersedesOpId`). Web/Android parity fixtures:
  `contract-tests/sync-protocol/parity/`. See ADR-S083 "O6 as built".
- **Branch relay node (O7):** `erp.sync.mode=branch` serves `/sync/pull`, `/sync/snapshot*` and `/sync/push` to a
  branch's tills from a mirror of HQ and a relay outbox, and forwards ops to HQ. New routes: `GET /sync/relay/feed`
  (HQ, branch devices only), `GET /sync/branch/status` and `GET /sync/branch/shift-report` (branch node only; 404 at
  HQ). Device platform `branch` (requires `branchId`; token not rotated). Failure codes `ORIGIN_NOT_ALLOWED` (HQ) and
  `SYNC_DEAD_LETTERS_OPEN` (branch close). Pull response member `relay` at a branch. V599. See ADR-S083 "O7 as built".
- **Till sales on account (2026-12-24):** `sale.checkout` and `tab.settle` with `settleMode: credit` are applied when
  the total differs from the server's or the customer is over the limit, on hold or without a limit. The result carries
  `priceVariance` / `creditProblem {reason, limit, owed, amount}`, and `SyncReviewItem` gets a `price_variance` or
  `offline_cap` item with `documentType` `pos_invoice` (for the second: `expectedAmount` = limit, `actualAmount` = owed with
  this sale). Test `SyncOfflineTillIT`.
- **Price lists at the till (ADR-S113, [pos-retail.md](pos-retail.md) "Price lists"):** the pull scope `priceLists`
  gains `tillSelectable` (a cashier may choose the list), and `customerCredit` gains `categoryPricelistId` (the list of
  the customer's category). The rules of a list come in the order in which the server prefers two equal ones, without
  those for the deliveries to one zone, which price no till sale. `sale.checkout` takes `pricelistId`, the list chosen
  by hand. The sale is priced, and the list judged, by the day it was made; one that was not valid then is left out, and
  one that is no longer offered, or was switched off or deleted since, still prices the sale. Without `pricelistId` a
  sale is priced on the day it arrives, as before.
- **Staff of a role that changed (ADR-S113):** `staff` also sends everybody again whose role was changed since the
  cursor. What a manager may approve at a till without a connection comes from it.
- **What a manager approved at a till without a connection (ADR-S113):** `sale.checkout` and `tab.settle` take
  `tillApproval {approvedById, kinds, reason?, approvedAt?}`; a till asks for `price_list`, `price_change` and
  `discount`. It is the till's word, because nobody but the till saw the PIN. The server keeps it as a `PosSaleApproval`
  row with `source: till_reported`, the device and `opId` it knows from the push itself (for a sale that a branch server
  passes on: the till that made it), and whether that manager holds the rights now. It is never treated as
  `overrideById`, and the PIN is not sent. The time counts only when it is not after the sale and not older than 31
  days. For a parked sale the till names the approval the server keeps as well: the server goes by its own, unless a
  price changed since. The sale is applied in any case. `SyncReviewItem` gets an item of the new kind `till_approval`
  when no approval came for a list that needs one, when it could not be verified, when the named manager may not give it
  or is unknown, or when the list is not offered or not valid any more (`GET /sync/sales-reviews?kind=till_approval`;
  `reason` says which, `details` whom the till named and for what). Older clients send none of this, and their discounts
  and changed prices are noted as before. Tests `PosPriceListOfflineIT`, `SyncOfflineTillIT`.
- **Post-restore reconciliation (C2):** `POST /sync/reconciliation/run`, `GET /sync/reconciliation/runs`,
  `GET /sync/reconciliation/runs/{id}`; nightly and at start-up; V600. See ADR-S083 "C2 reconciliation".
- **Sync status (S9):** `GET /sync/status`; web Settings → Sync Status. See ADR-S083 "S9 as built".
- Tests: `SyncLedgerIT`, `SyncO0IT`, `SyncLedgerCoverageIT`, `SyncRevocationIT`, `SyncCashCloseIT`,
  `SyncProtocolContractIT`, `SyncOpCatalogTest`, `SyncInventoryIT`, `SyncSalesIT`, `SyncSeqReuseIT`,
  `SyncClientParityIT`, `SyncBranchRelayIT`, `SyncPhoneInboxIT`, `SyncPriceChangeIT`, `SyncReconciliationIT`, `SyncStatusIT`; the `SyncIT` authorization matrix now covers 28 routes.

## The inbox (ADR-S119)

A branch node (`erp.sync.mode=branch`) as the online inbox of a main server that stands in the shop. Additions to O7:

- **Pull answers that are not whole.** `GET /sync/pull` carries at most 500 `openPurchaseOrders`, 500 `transfers`, 5,000 `customerCredit`, 1,000 `openSalesOrders` and
  2,000 `openInvoices`. When there are more, the answer has the member `incomplete`, e.g. `{"openInvoices": {"sent": 2000}}`; without the member
  every list is whole. A snapshot (`POST /sync/snapshot`) has all rows of these lists, in pages. A client that is told a list is incomplete must not treat missing rows as
  closed or deleted. Messages page as before (`messagesHasMore` in the cursor). `openSalesOrders` is by definition the last 90 days.
- **Order.** A relayed operation does not overtake one that waits for a retry and is of the same device, the same shift, or is named by it. Within one relay push the main server answers
  such a one with 409 `EARLIER_OPERATION_WAITING`, `retryable: true`.
- **`POST /sync/relay/known`** (main server, branch devices only): `{"opIds": [...]}`, at most 1,000 → 201 `{"known": [...]}`. The inbox uses it to find what a
  restore of the main server lost, and sends that again.
- **`GET /sync/relay/feed`** gains `deviceTokenTtlDays`. A branch server's own token has no end date (`tokenExpiresAt` is null).
- **`GET /sync/branch/status`** gains `waiting`: the operation that keeps others back (`opId`, `opType`, `deviceId`, `attempts`, `failureCode`, `failureMessage`, `nextAttemptAt`), or null.
- **`GET /sync/branch/shift-report`**: `cashTabs`, `cashRefunds`, `drawerExpenses` (part of `payOuts`), `otherCashExpenses` (paid in cash from another account, not in `expectedCash`), `otherCurrencies`
  (`[{currency, expectedCash}]`), `refundsEstimated`, `refundsWithoutAmount`. `expectedCash` is the drawer in the company's currency. A refund is estimated from the bill until the main server has
  posted it. Tips are not in the report.
- Push results of `sale.refund` and `sale.void` gain `cashRefund`: what left the drawer, in the company's currency.

## Changing a price from a phone: `price.change` (ADR-S119)

One operation changes one selling price. It is an ordinary operation of `POST /sync/push`, sent to the main server or to
the online inbox in the same way.

```json
{
  "opId": "6a0c…", "deviceSeq": 41, "type": "price.change",
  "actorUserId": "<user>", "occurredAt": "2027-01-02T09:15:00.000Z",
  "payload": {
    "productId": "<product>",
    "pricelistId": null,
    "variantId": null,
    "uomId": null,
    "price": "8.40",
    "was": "8.10"
  }
}
```

| Member | Needed | Meaning |
|---|---|---|
| `productId` | yes | |
| `price` | yes, may be `null` | The new price: a decimal as a string (preferred) or a number, 0 or more, at most 12 digits before and 6 after the point. `null` takes the price away (see the table below) |
| `was` | yes, may be `null` | The price the person saw when they typed the new one: same format, `null` when there was none. This is the version check. A payload without the member is refused |
| `pricelistId` | no | The pricelist. Absent or `null`: the normal price (Retail) |
| `variantId` | no | One variant. Absent or `null`: the product |
| `uomId` | no | The unit the price is for: a pack of the product. Absent, `null` or the stock unit: one stock unit |

No other member is accepted. Prices are in the company's currency, or in the one of the pricelist. A till price list with another
currency is not sent to a device, so it cannot be changed from there.

**Which price, and what to send as `was`.** Take the value as it was pulled, never a calculated one:

| `pricelistId` | `variantId` | `uomId` | Price | `was` from the pull | `price: null` means |
|---|---|---|---|---|---|
| – | – | – | Sales price of the product | `products[].salesPrice` | no price |
| – | – | pack | Price of the pack | `uomConversions[].storedSalePrice` (row of product and unit) | worked out from the single price |
| – | set | – | The variant's own price | `productVariants[].ownPrice` (not `price`, which is what it costs in the end) | product price plus the variant's extra |
| – | set | pack | The variant's pack price | `uomConversions[].storedVariantPrices[variantId]`, missing = `null` | none |
| set | – or set | – or pack | The product's own price on that list | `value` of the plain rule, none = `null` | what else the list says holds |

`storedSalePrice`, `storedVariantPrices` and `ownPrice` are new members. `salePrice` and `variantPrices` keep their meaning: what a
till prices with, empty while full packs have no price of their own.

A **plain rule** is the row in `priceLists[].items[]` with `scope: "product"`, `compute: "fixed"`, `minQuantity` 0, this `productId`, the same
`variantId` and `uomId` (the stock unit may also stand as `null`), and without `partnerId`, `partnerCategoryId`, `branchId`, `validFrom` and
`validTo`. Any other rule is a special one; `price.change` does not touch it.

**What the main server does.** In one transaction, with the rights the person has at that moment:

1. Rights: `product:update` for a normal price, `sales:pricing:manage` for a price on a list. Without: `403 PERMISSION_DENIED`.
2. It locks the row and compares the stored price with `was` (8.1 and 8.10 are the same).
3. Equal: the price is changed through the services the product page uses, so audit and price history are the same. It counts **from the
   moment it arrives**, not from `occurredAt`; sales already made keep their price.
4. Different: `409 PRICE_CONFLICT`, nothing is changed. Exception: when the stored price already is the wanted one, there is nothing to decide, and the
   result is `unchanged`.

**Results** (as for every operation; `hq_…` only through the inbox):

```json
{ "opId": "6a0c…", "status": "applied", "httpStatus": 201, "error": null, "outcome": { "state": "changed" } }
{ "opId": "6a0c…", "status": "applied", "httpStatus": 201, "error": null, "outcome": { "state": "unchanged" } }
{ "opId": "6a0c…", "status": "applied", "httpStatus": 202, "error": null, "relayState": "accepted_local" }
{ "opId": "6a0c…", "status": "failed", "httpStatus": 409, "code": "PRICE_CONFLICT", "retryable": false,
  "error": "The price of Tea was changed to 8.25 meanwhile (8.10 was expected, 8.40 was asked for). Nothing was changed." }
```

- `relayState` `accepted_local` or `pending_hq` means: kept by the inbox, **not yet in force**. Show it as waiting. Send the same operation (same `opId`,
  same payload) again to ask for the final result; that never runs it twice.
- A refused change waits under Sync dead letters for a person, who closes it with a note. Whoever still wants the new price sends a **new**
  operation with the present price as `was` and the refused `opId` as `supersedesOpId`; that closes the old one.
- Two changes of the same price one after the other: the second has the first one's `price` as `was`. They are applied in this order, also through the inbox.
- Other refusals: `400` (`BUSINESS_RULE`) for a payload that is not as above or a unit that is no pack of the product, `404` (`BUSINESS_RULE`) for an
  unknown product, variant or list. None is retryable.

### The price in `product.upsert`

`product.upsert` carries every field of a product, the price too. For a **new** product the price is taken. For one that **exists** it is written only when the phone is
known to have had the present price; otherwise the server's price stays, all other fields are applied, and the result says `"outcome": {"salesPrice": "kept"}`. It is known when one of these holds:

1. The payload has `salesPriceWas` (optional: decimal, or null for no price), the price the phone had before the edit, and it is the present one. When the member is there, nothing else is looked at.
2. Without it (phones in use before this rule): the present price was never changed since the history of prices began, or this phone set it, or the phone has read from the server after the last change and
   before the edit (`occurredAt`), or the last change is longer ago than a device may be without the server (`offlineWindowHours`). For an operation that came through an inbox only the first two count.

A missing `salesPrice` leaves the price of an existing product as it is (it meant "no price" before); null still means no price and is checked the same way. New clients send `salesPriceWas` and change prices
with `price.change`, which goes to a person when the prices do not match.

### Products from a device: who may

`product.upsert` and `product.delete` follow the rights of the person, as the product page does (deviation: Nest does not ask here):

| Operation | Right |
|---|---|
| Change an existing product | `product:update` |
| Add a new one | `product:create` or `product:update`, the same rule as on the phone: the new product may have been sold there already |
| Delete | `product:delete` |

Without it: 403 `PERMISSION_DENIED`, nothing is written, and the operation waits under Sync dead letters. Test: `SyncProductRightsIT`.

### Entries from a device: who may

The same for the other entries a device makes (deviation: Nest does not ask here). One of the named rights is enough; where the phone opens its screen with another right than the web page, that one counts too. Table in code: `SyncEntryRights`.

| Entry | Add | Change | Delete |
|---|---|---|---|
| Customer | `partner:create` or `pos:checkout` (a seller adds the customer of a sale) | `partner:update` | `partner:delete` |
| Menu category | `menu_categories.create`, `product:create` or `product:update` | `menu_categories.edit` or `product:update` | `menu_categories.delete` or `product:delete` |
| Menu item | `menu.create`, `product:create` or `product:update` | `menu.edit` or `product:update` | `menu.delete` or `product:delete` |
| Modifier and accompaniment groups | `product:create` or `product:update` | `product:update` | `product:delete` |
| Tax | `tax:create` or `tax:update` | `tax:update` | `tax:delete` |
| Product category | `product_category:create`, `product:create` or `product:update` | `product_category:update` or `product:update` | `product_category:delete` or `product:delete` |
| Table | `tables:create` or `tables:edit` | `tables:edit` | `tables:delete` |
| Till | `cash_register:create` or `cash_register:update` | `cash_register:update` | `cash_register:delete` |

| Entry | Right |
|---|---|
| `reservation.*` | `tables:reserve` |
| `stock.in` | `inventory_doc:create` or `purchase_order:receive` |
| `stock.out` | `inventory_doc:create` |
| `stock.count` | `inventory_count:count` |
| `expense.create` | `expense:create` |

Not in the table: sales, cash and drawer entries record what has happened at the till; refunds and voids need an approver's PIN; `setting.set`, prices, transfers, goods receipts, orders, quotes and payments ask for their right themselves. Test: `SyncEntryRightsIT`.

## Notes

- Push ops run in a tenant context built from the verified actor (current role permissions) and through
  `IdempotencyService.executeWithKey(opId)`, calling the same Java services as the online routes.
- `product.upsert` hands `ProductService` a record built from the payload; `EntityPatch.withPresentKeys` makes the
  explicit nulls Nest sends (`sku: payload.sku ?? null`) clear columns exactly as Prisma would.
- Like Nest, delta scopes read through the tenancy predicate, so soft-deleted rows of `SOFT_DELETE` models never reach
  a device (only `staff` reads raw and ships tombstones). Kept on purpose.

## Status

8/8 Nest routes + 6 ADR-S083 extension routes. `SyncController` + `SyncDevicesService`, `SyncPullService`, `SyncPushService`, `SyncDeadLetterService`
(`com.inventoryerp.sync.application`). Device-token transport auth reuses the kernel `AuthenticationFilter`
(`X-Device-Token` → sha256 lookup); the guard (401) runs before push-body validation, as in Nest.
Tests: `SyncIT` (8 — registry, revoke, pull scopes + cursor + staff revocation (`sync-staff-revocation.spec.ts`),
push shift/sale/close with provisional → final numbers, replay, 424 dependency, dead letters, master data, stock ops
with approver PIN, push validation, authz matrix) and `SyncInventoryReplayIT` (5 — `pos-offline-inventory-replay.spec.ts`).
`sync-cash-inventory.spec.ts` is covered by both against the shared DEMO org.
