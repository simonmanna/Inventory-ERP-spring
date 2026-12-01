# POS retail readiness audit — 2026-12-01

## Context
The owner asked whether the **retail POS** (counter shop: supermarket / hardware / pharmacy) is production ready.
Retail is the `retail` capability profile of the shared POS engine (`PosCapabilities`: no tables/KDS, hold/recall
on), served by `web/src/pages/pos/RetailTerminal.tsx` and the Android POS. The 2026-11-29 audit + W1–W8 covered
restaurant/cafe only. This audit is read-only, on **origin/main fe8b499c (= live)**; the local `main` checkout
(9a6bd5d6) is 178 files behind and must not be used for the fix work.

## Verdict
**Not production ready for retail.** The money core is sound (server-side pricing, idempotent checkout/refund,
invoice row lock, exact tender check, locked credit limit, X/Z, audited refunds). Blockers are at the edges a
busy retail counter hits on every sale: scanning, offline, Android discounts, rounding, fiscal receipts.
A low-volume pilot is possible only after Wave R1.

## Findings (headline items verified by hand in code)

### P0 — wrong money/stock or blocks go-live
| # | Finding | Where |
|---|---|---|
| 1 | **Android discounted sales dead-letter on sync** — Android never sends `discountReason`/override; `PricingPolicy.assertAuthority` refuses the replay ("A discount reason is required" / 403). Paid sale missing from books, drawer short. No sync IT sends a discount. (verified) | `android/.../TerminalViewModel.kt:772`, `SaleRepository.kt:55-113`; `PosService.java:135`, `PricingPolicy.java:150-166` |
| 2 | **Web scans get lost** — scanner Enter ignored, 300 ms debounce; `setSearch('')` after an async lookup wipes the next scan's digits → item not charged. (verified) | `RetailTerminal.tsx:455-490`, `scanner-debounce.ts` |
| 3 | **Scanner has no focus after first sale** — no `focus()` anywhere; after payment/receipt dialogs scanner keystrokes go to `body`. (verified) | `RetailTerminal.tsx`, `Topbar.tsx` |
| 4 | **Network drop mid-sale freezes the web till** — retail carts become server orders; `/pos/orders/:id/settle` has no offline op form (`opFor` covers only `/pos/checkout` + tab settle). (verified) | `pos-ops.ts:33-48`, `RetailTerminal.tsx:294-316` |
| 5 | **Retail void/delete leave no server audit** — line removed locally; autosave replaces the order, reason lost (cafe terminal records voids). Loss-prevention gap. (verified) | `RetailTerminal.tsx:503,904`; `PosOrdersService.saveItems` |
| 6 | **No cash/currency rounding** — net rounded to 6 dp; a 15 % discount on 3,333 UGX = 2,833.05 must be tendered exactly; refunds pay 6-dp cash; shift variance. (to confirm with a failing IT first) | `TaxCalculationService.java:56-77`, `PosInvoiceService` tender check / refund |
| 7 | **No EFRIS fiscalisation** — `fiscalizeInvoice` is a stub (`fiscalStatus=pending`). Blocks any VAT-registered retailer (owner had deferred). | `PosInvoiceService` fiscalizeInvoice, `sales/application/FiscalAdapters.java:11` |
| 8 | **Serial-tracked items** — POS never passes serials: `serialPolicy=required` fails the post-payment stock job; default policy records an arbitrary serial. | `PosInvoiceService.issueLine`, `StockService.java:718` |

### P1 — operational / financial risk
- Catalog capped at **200 products**, category filter client-side, not offline-cached (`features/pos/api.ts:44-52`) (verified).
- Name search hijacked by the scan path (pause 300 ms → exact lookup → "No product matches", box cleared).
- Pack/case barcodes rejected on web; Android pack qty sent in base units with `uomId=salesUomId` (wrong qty when sales UOM ≠ base).
- `/pos/lookup`: unescaped `ILIKE`, no ORDER BY, menu items first, no variant barcodes; client takes first row (`PosSettingsService.java:56-66`).
- Loyalty: `POST /pos/loyalty/earn` lets a cashier mint any amount (verified); points not reversed on refund; redeem deducts points but never reduces the sale.
- Offline sales re-priced at today's price (deviation 15) → receivable / cash-over noise at retail price-change rates.
- Default receipt header is "Abiliz Cafe and Patisserie" + real phone (verified, `PosReceiptsService.java:351-354`); single "Tax:" line; approver printed as raw id.
- Refund cash can be taken from another cashier's open drawer (`allowSessionOwnerMismatch=true`).
- Stock checked after payment by default (`atpMode=post_commit`); two tills can sell the last unit; expired lots pickable, no expiry warning (pharmacy).
- Android: TCP-9100 printing only (no Bluetooth/USB), drawer kick never called, HID scanner works only while search has focus, unpaged first sync + unindexed `products` (barcode lookup = table scan).
- Web: Reprint button permission mismatch + always says "queued"; returns/cash ops only in back office; `PendingCashOperations` never mounted; non-409 autosave errors swallowed.
- Invoice-number year computed in UTC (`PosInvoiceService:449`) — 00:00–03:00 Kampala on 1 Jan gets last year.
- Tests: no IT sells with `posMode=retail`; nothing covers barcode→checkout, discounted offline sale, pack/serial/lot sales, rounding, loyalty reversal; no web tests for RetailTerminal/scan/PaymentDialog; no retail drill/runbook.

### P2 — missing retail features
Price lists / customer pricing not used by POS; no promotions (BOGO, mix&match, happy hour); no price override / open price; no tax-exempt customers; no weighed/price-embedded (scale) barcodes or PLU; no gift cards/vouchers; no refund-to-store-credit, no-receipt return, exchange, return window; no quick-cash buttons, Enter doesn't settle, no auto-print, no email/SMS receipt button; customer display never shows paid/change; no-sale openings need no approval; blind close off in retail profile.

## Fix plan (waves; each = one PR off origin/main, failing test first, stop for owner review)
Work in a fresh worktree from `origin/main` (e.g. `/home/ierp-retail-r1`, branch `phase/R-retail-r1-…`), own Testcontainers DB.
Scan all refs for the next free V-migration / ADR numbers before using any.

**R1 — till correctness (pilot gate)**: P0 1–6 + catalog cap + lookup hardening.
- Android sends `discountReason`; offline replay accepts within-tier discounts and *flags* (like price differences) above-tier ones instead of dead-lettering (needs owner deviation). Sync IT with a discounted offline sale.
- Web scanner: Enter-terminated scan buffer independent of the search box, global key capture with refocus after dialogs, queue scans sequentially; name search stays a search.
- Offline: retail sells via `/pos/checkout` (offline-capable) instead of order-backed settle, or add an `order.settle` op; vitest for network drop mid-sale.
- Retail void/delete → server void route with reason (reuse cafe `Terminal.tsx:1233` path).
- Currency rounding of line/total and refunds to currency decimals + optional cash-rounding setting (reuse split-bill rounding helper from #120).
- `/pos/catalog` paged/server-filtered + offline cached; `/pos/lookup` escaped, ordered, products before menu items, variant + packaging barcodes.
**R2 — retail integrity**: loyalty earn restricted to server (settle) + reversal on refund + redeem as tender/discount; pack barcodes with correct UOM (web+Android); serial capture at till for serial-tracked items; refund drawer must be caller's own (or explicit manager override); receipt header without Abiliz fallback + per-rate tax lines; invoice year in org timezone; expiry warning/block option.
**R3 — Android retail hardening**: paged first sync, Room indexes on barcode/sku, Bluetooth/USB ESC/POS + drawer kick, global HID scanner capture, unit tests for CartEngine/BarcodeLookup/SaleRepository.
**R4 — retail evidence**: retail ITs (`posMode=retail` barcode→discount→split tender→refund→Z), web tests for RetailTerminal/PaymentDialog, `tools/demo-data/retail` seed + `drill.py` retail drill on a non-prod copy of live, `docs/runbooks/pos-retail-pilot.md`.
**Owner decisions needed** (block R2+/go-live): EFRIS adapter scope & timing (P0-7); cash-rounding unit (e.g. 50/100 UGX?); serial/lot capture at till vs. keep pharmacy/hardware out of pilot; P2 features wanted (price lists, promotions, weighed barcodes, gift cards, exchanges).

## Verification
Per wave: `./gradlew compileJava compileTestJava -q`, `fastTest --tests` on affected POS/sync ITs on a fresh DB; web `pnpm --filter web typecheck` + vitest; Android compile + unit tests (ANDROID_HOME=/root/android-sdk, stop Gradle daemon first). No full build, no deploy. After R4: retail drill on non-prod stack must pass before any go-live talk.

