# Migration and ADR number registry

- Status: active (IPR Phase 0, task T01, requirement R8). Owner: the shared-engine owner (see
  `docs/ARCHITECTURE.md` §11). Changes to this file need owner review (`.github/CODEOWNERS`).
- Scope: Flyway migrations of the main API, `backend/src/main/resources/db/migration/`, and ADR numbers in
  `docs/adr/`. The licence server (`license-server/src/main/resources/db/migration/`, V1–V5 today) has its own
  database and its own number space. It is not covered here.

## Why a registry

Flyway applies versions in order and refuses a version below the highest applied one unless out-of-order is on.
Several streams work in parallel worktrees. Two branches that pick the same `V{n}` both pass CI alone and collide at
merge, or one is silently skipped on a database that already has the other. This has happened before: PLM was
built as V640–V644 and renumbered to V670–V674 before merge, and LP0 had to renumber to V520.

## Rules

1. **Reserve before you write.** Add a row to "Reservations" in the same PR that adds the first migration of the
   range, or earlier in a docs PR. A number that is not in this file is not yours.
2. **Rescan all refs before using a number.** A reservation is a plan, not proof. Immediately before you create a
   `V{n}__*.sql` file, run the scan below and confirm no ref already holds `V{n}`. Do it again before you rebase or
   merge.
3. **Never reuse a burned number.** A number that exists on any ref, including archive tags, is burned, even if
   main never had it. A test or demo database may already record it in `flyway_schema_history`.
4. **Never edit a merged migration.** `V1__baseline.sql` and `V2__reference_data.sql` are never edited (AGENTS.md
   §8). A correction is a new migration.
5. **Additive by default.** A migration in a reserved IPR range adds nullable columns, indexes or new tables. It
   does not rewrite data. It never runs `UPDATE` or `DELETE` on `"InventoryLedger"` (the append-only trigger
   `guard_inventory_ledger` refuses it anyway, `V1__baseline.sql:2204`, `:17176`).
6. **ADR numbers** follow the same rule: next free `ADR-S0nn` after a scan of all refs, recorded in the table below.

### Scan command

Run from any worktree of the repository:

```bash
git fetch --all --prune --tags
for r in $(git for-each-ref --format='%(refname)' refs/heads refs/remotes refs/tags); do
  git ls-tree -r --name-only "$r" -- backend/src/main/resources/db/migration docs/adr
done | sort -u > /tmp/refscan.txt
# highest migration number on any ref
grep -oE 'V[0-9]+__' /tmp/refscan.txt | tr -dc '0-9\n' | sort -n | tail -1
# is my number free? (prints nothing when free)
grep -E '/V700__' /tmp/refscan.txt
# highest ADR number on any ref
grep -oE 'ADR-S[0-9]+' /tmp/refscan.txt | sort -u | tail -1
```

Uncommitted files in other worktrees are not refs. Also check `git worktree list` and
`git status --porcelain -- backend/src/main/resources/db/migration` in each worktree before you pick a number.

## Last scan

- Date: 2026-11-27. Base: `origin/main` 0e670f12.
- Refs scanned: 42 (17 local heads, 15 remote refs, 10 tags including `archive/*`).
- Uncommitted migration or ADR files in the 12 worktrees: none.

| Item | Highest | Where |
|---|---|---|
| Migration on any ref | **V696** `V696__purchase_line_value_checks.sql` | `main`, `origin/main`, `origin/fix/purchase-readiness`, `feat/procurement-analytics-dashboard`, the four `fix/ipr-p0-*` branches |
| Migration on `main` | V696 (282 files) | – |
| ADR on any ref | **ADR-S087** `ADR-S087-quality-control.md` | `main` and all branches |
| Non-S ADR | `ADR-PROCUREMENT-001.md` | separate series |

Migration numbers used from V640 upward, on any ref:

| Numbers | Use | Ref |
|---|---|---|
| V640–V644 | PLM (first numbering) | archive tags only (`archive/feat/plm-app`, `archive/wip/plm-owner-adjustments`). **Burned.** |
| V650–V656 | finance hardening, ledger insertion order (V654 `seq`) | main |
| V660–V661 | quality control (ADR-S087 reserves V661–V669) | main |
| V670–V674 | PLM (renumbered) | main |
| V675–V683 | sales quotations, delivery, dunning, gapless numbers, sales policy | main |
| V690, V692, V696 | purchase readiness | main |

Free gaps below V700 (V662–V669, V684–V689, V691, V693–V695, V697–V699) are **not** for new work. V662–V669 stay
with ADR-S087. The others are left as they are, so that out-of-order branches never land below an applied number.

ADR numbers: S067–S069 were never used (the series jumps from S066 to S070). S011 is used twice
(`ADR-S011-advanced-multistage-manufacturing.md`, `ADR-S011-sales-o2c.md`). Do not reuse either gap. The next ADR
is **ADR-S088**.

## Reservations

| Range | Owner / stream | Planned use | Status |
|---|---|---|---|
| ADR-S088 | IPR integrator | Stock movement effective time (`docs/adr/ADR-S088-stock-movement-effective-time.md`) | Proposed (Phase 0) |
| V700 | IPR engine owner, Phase 1b (T10) | `InventoryLedger."effectiveAt"` `timestamp(3)` **nullable, no default, no backfill** (ADR-S088); `InventoryCountSession."freezeLocation"` freeze flag; `InventoryCountLine."measuredSeq"` (count spec §1) | **Written** (`V700__stock_effective_time.sql`, branch `fix/ipr-1b`) |
| V701 | IPR engine owner, Phase 1b (T12) | Partial unique index: one draft count session per location (S4); partial unique index on late count corrections `("organizationId", "sourceLineId", "referenceId") WHERE "referenceType" = 'inventory_count_late_correction'` (count spec §4.4); count type default `cycle` (S1) | **Written** (`V701__count_session_guards.sql`, branch `fix/ipr-1b`) |
| V702 | IPR Phase 2 stream C (X-9 partial output) | `V702__production_partial_output.sql`: new table `ProductionPartialOutput` (one row per partial receipt of a simple order's main output: quantity, WIP credit, overhead absorbed, ledger code), index on (org, order), RLS `tenant_isolation`. New table only; no existing row changed; ledger trigger untouched | Written on `fix/ipr-2` |
| V703–V705 | IPR Phase 2 stream C, then stream H (Phase 1a / 2 residuals, `fix/ipr-12-residuals`) | spare | Reserved, not written: **not needed by stream H** (every residual fix is code or seed only) |
| V706–V707 | IPR Phase 1a stream B (delivery and returns) | as needed | Reserved; **not needed by stream B** (`fix/ipr-1a`) |
| V708–V709 | IPR Phase 4 stream F (`fix/ipr-4`: M-7, M-23, S-6, T33) | as needed | **Not needed by stream F**: M-7 marks the counter-return move with the ledger's existing `sourceLineId`, M-23 is a row lock, S-6 a connection setting. Free for the integrator |
| V710–V714 | IPR Phase 3 (security and controls: SoD seeding, transit-loss approval, reservation source types) | as needed | Reserved; **not needed by stream D** (`fix/ipr-3`): SoD seeding runs in org bootstrap, the threshold is a setting, no schema change |
| V715 | IPR Phase 4 stream G (opening-stock import, R5, ADR-S090) | `V715__opening_stock_import.sql`: new tables `OpeningStockImportRun` (unique `(organizationId, importHash)` and `(organizationId, runCode)`) and `OpeningStockImportBatch` (unique `(organizationId, importHash)` and `(runId, batchNo)`, at most 2,000 rows, rows as JSONB), RLS `tenant_isolation` on both. New tables only; no existing row changed; ledger trigger untouched | Written on `fix/ipr-4-opening` |
| V716–V719 | IPR Phase 4 stream G | spare (not used) | Reserved, not written |

Phase 0 of IPR adds **no** migration (Phase 0 rules). The first V7xx is written in Phase 1b, after the owner
accepts Phase 0. Each IPR migration must leave the trigger `inventory_ledger_append_only` enabled; a test checks
`pg_trigger` (R1).

| V720–V721 | IPR Phase 1c/1d stream E2 (serial/lot, restock links), allocated after V700–V719 filled | as needed | Reserved |
| V722 | IPR review 1 stream R1 (finding 5: opening-import separation of duties) | `V722__opening_stock_import_preview.sql`: new table `OpeningStockImportPreview` (who previewed which `previewToken`; index `(organizationId, previewToken)`), RLS `tenant_isolation`. New table only; no existing row changed; ledger trigger untouched | Written on `fix/ipr-review1` |
| V742 | POS restaurant readiness W2 (ADR-S096 print-job outbox) | `V742__pos_print_jobs.sql`: new tables `PosPrinter`, `PosPrintJob`, RLS `tenant_isolation`. New tables only; no existing row changed | Written on `phase/R-pos-w2-printing` |
| ADR-S105, V864 | Company time zone (`docs/adr/ADR-S105-company-time-zone.md`) | `V864__company_time_zone.sql`: functions `company_zone`, `company_today`, `company_day`, `company_day_start`, `company_between`, `postgres_zone`; view `bi.company_zones`; 12 `bi` / `reporting` views recreated with the same columns; six date defaults. One data change: a `Document.dueDate` at exactly local midnight becomes the same date at UTC midnight | Written on `feat/company-time-zone`. This change is deployed first and `out-of-order` is off, so it takes the lowest free number; the performance module (ADR-S104), which had reserved V864–V867, takes V865–V868 |
| V743 | POS restaurant readiness W3 (ADR-S097 realtime) | `V743__pos_stream_tickets.sql`: new table `PosStreamTicket` (one-time SSE tickets, hash only), RLS `tenant_isolation`. New table only; no existing row changed | Written on `phase/R-pos-w3-realtime` |
| ADR-S104, V865, V866, V868 | Performance and goals (`docs/adr/ADR-S104-performance-goals.md`, `docs/spec/performance.md`) | V865 organisation teams, attendance rules, approval delegation (PR 1); V866 KPI library, scorecards, goals, values (PR 2); V868 evaluations, actions, review-cycle and appraisal columns (PR 4); V867 is not used. New tables and columns, and one data change in V865: a salesperson stored as an employee id on `Document` or `Partner` becomes that employee's login | V865 written on `phase/PERF-1-foundation`. First reserved as V864–V867; V864 went to the company time zone. Checked against every branch on 2026-12-20 |
| V869 | Delivery and returns fixes (`docs/spec/fleet.md`, "Delivery order fixes") | `V869__delivery_order_after_short_close.sql`: unique index `FleetDeliveryOrder_source_key` recreated, it also leaves out closed delivery orders. No row changed | Written on `fix/delivery-returns-readiness`. First V867; renumbered because V868 reached main before it |
| ADR-S106, V870–V879 | POS multi-currency tender (`docs/adr/ADR-S106-pos-multi-currency-tender.md`) | MC-1: `CurrencyRate` rate types `till_buy` / `till_sell`, columns `reason` and `previousRate`, a no-overwrite guard for till rates; `FxRatePolicy` context `pos`; new tables `PosTillCurrency`, `CashRegisterCurrencyAccount`, `CurrencyDenomination`. MC-2: nullable tender columns on `Payment`, a new table of cash-out lines. MC-3: new tables for a shift's currencies. New tables, nullable columns and wider CHECK lists only; no existing row changed | Reserved on `docs/pos-mc-adr-s106` (docs PR, 2026-12-21). **V870** (`pos_till_rates`) and **V871** (`pos_till_currencies`) written on `phase/POS-mc-1`; **V872** (`pos_cash_movement_change`: enum value `change`, alone because a new enum value cannot be used in the transaction that adds it) and **V873** (`pos_tender_currency`: tender columns on `Payment`, `guard_payment` lets `tenderRefundedAmount` grow, `PosCashOutLine`, `CashCurrencyMovement`, both append-only with row security) written on `phase/POS-mc-2`; **V874** (`pos_shift_currencies`: `CashSessionCurrency`, one row per shift and drawer of another currency, frozen once counted, row security) written on `phase/POS-mc-3`; V875–V879 not written yet, each is taken by the phase that uses it. Checked against every branch on 2026-12-21: highest on any ref V869 and ADR-S105 |
| V876 | Sales reports, speed on large data (`docs/spec/sales-reports.md`, "Speed") | `V876__company_between_estimates.sql`: function `company_between` (V864) recreated with the same answers in a form Postgres can estimate. No table and no row changed | Written on `fix/sales-reports-filters`. From the range of ADR-S106, which ended with V874; V875 is taken by another branch |
| ADR-S108, V877–V879, V890–V899 | Opening balances and the move from the old books (`docs/adr/ADR-S108-opening-balances-and-migration.md`) | `V877__journal_entry_balance_date.sql`: nullable column `JournalEntry."balanceDate"`, a CHECK and a partial index. `V878__opening_balance_migration.sql`: new tables `OpeningBalanceMigration`, `OpeningBalanceBatch`, `OpeningBalanceLine`, RLS `tenant_isolation`; the CHECK of `CustomerDeposit.source` also allows `opening_balance`; constraint trigger `journal_entry_opening_lock` on `JournalEntry`, which only acts in a company with a cut-off date. `V879__opening_balance_permissions.sql`: one data change, it adds `opening_balance:create`, `:approve` and `:close` to the finance and sales role templates. `V879_1__reports_without_old_balances.sql` (step 2a): views only, nothing is stored. `reporting.sales_lines`, `reporting.sales_register` and `bi.sales_lines` leave old invoices out; `bi.sales_invoices` and `bi.vendor_bills` get `isOpeningBalance`, `reporting.journal_lines` and `bi.journal_lines` get `balanceDate`, each as the last column. `V879_2__opening_balances_of_suppliers_and_accounts.sql` (step 6a): `OpeningBalanceLine` gets `side` and `paymentId` (empty on every row there is), a CHECK and two indexes; `bi.payments` leaves advances to suppliers from the old books out. V890–V899 for the later steps | `V879_1` and `V879_2` are versions 879.1 and 879.2, after 879 and before 880: the Decision Center (V880–V887, not merged) keeps its numbers. V877–V879 written on `phase/OB-1`, first as V890–V892. Renumbered before the merge: `out-of-order` is off, and V880–V889 belong to the Decision Center (open pull requests), so lower numbers of this step leave its numbers usable. From the range of ADR-S106, which ended with V874. Checked against every branch on 2026-12-23 |
| ADR-S109, V879_0_1 | CRM & Marketing (`docs/adr/ADR-S109-crm-marketing.md`, `docs/spec/crm.md`, "Marketing") | `V879_0_1__crm_marketing.sql`: new tables `CrmCampaign`, `CrmCampaignCost`, `CrmAudience`, `CrmMarketingSettings`, `CrmMarketingAccount`, `CrmContactPreference`, `CrmMarketingMessage`, `CrmFollowUp`, `CrmMarketingDelivery`, RLS `tenant_isolation` on each; nullable column `Deal."campaignId"`; columns `campaignId` (nullable) and `askConsent` (false) on `CrmLeadForm`. One data change: it adds `crm:marketing:read`, `:write` and `:send` to the Administrator roles | Written on `feat/crm-marketing`. The version is **879.0.1**, after 879 and before 879.1: `out-of-order` is off, and neither ADR-S108 (879.1, 879.2) nor the Decision Center (V880–V889) was released when it was. It reaches a database before them or together with them. A test database that has 879.1 and not 879.0.1 refuses it: make that database new. The highest version of a database is `ORDER BY string_to_array(version, '.')::int[] DESC`, never a cast to a number. Checked against every branch on 2026-12-24 |
| ADR-S107, V880–V889 | Decision Center (`docs/adr/ADR-S107-decision-center.md`, `docs/spec/decision-center.md`) | V880 `decision_center_foundation`: new tables `DcBaselineSnapshot` (frozen state JSONB + SHA-256) and `DcAuditEvent` (append-only), row security `tenant_isolation`, seven `decision:*` permissions, all given to Administrator. V881 `decision_center_settings`: new tables `DcSetting` (one row per company) and `DcCostClass` (FK `Account`, CHECKs on behaviour, directness and step capacity), row security. V882 `decision_center_scenarios`: new tables `DcScenario` (FK baseline, RESTRICT), `DcScenarioVersion`, `DcScenarioRun` (FK version; assumptions, inputs and result with SHA-256), row security; its kind list already holds the DC-2 kinds. V883 `decision_center_forecasts`: new tables `DcJob` (queue with lease token, CHECK running ⇔ lease), `DcForecastRun` (inputs and result with SHA-256), `DcForecastPoint` (CHECK lo95 ≤ lo80 ≤ point ≤ hi80 ≤ hi95; actual of ended months), `DcForecastAccuracy`, row security. V884 `decision_center_demand_customers`: `DcJob` kind list widened to `scores`; new tables `DcItemDemand` and `DcCustomerScore` (FK `DcJob`, CASCADE; one row per job and product / customer; status, band, churn and segment CHECKs; evidence JSONB), row security. V885 `decision_center_insights_health`: new tables `DcInsight` (FK `DcJob`, CASCADE; kind, severity and audience CHECKs; evidence JSONB), `DcHealthScore` (FK `DcJob` SET NULL, kept one per month), `DcHealthWeight` (area CHECK, weight 0–100), row security. V886 `decision_center_decisions`: `DcJob` kind list widened to `montecarlo`; new tables `DcRecommendation` (one per company and source, status and audience CHECKs, evidence JSONB), `DcDecision` (status CHECK, FK `DcScenarioRun` and `DcRecommendation` SET NULL, approval request id), `DcDecisionMetric` (FK `DcDecision`, CASCADE; metric and month CHECKs; expected, frozen baseline, frozen actual), row security. New tables and permission rows only; no existing row changed | Reserved 2026-12-22 on `phase/DC0-foundation`; V880–V881 written there (DC-0); V882 written on `phase/DC1-scenarios` (DC-1); DC-2 needs none; V883 written on `phase/DC3-forecasts` (DC-3); V884 written on `phase/DC4-demand` (DC-4); V885 written on `phase/DC5-insights` (DC-5); V886 written on `phase/DC6-decisions` (DC-6); V887 written on `phase/DC7-advisor` (DC-7). V882 scenarios, V883 jobs and forecasts, V884 demand/customer, V885 insights/health, V886 decisions, V887 advisor, V888–V889 spare; each is taken by the phase that uses it (spec DEV-1, DEV-3). Checked against every branch and worktree on 2026-12-22: highest ADR S106, highest migration V875 |
| V887_1 | Purchases, payment timing and method (`docs/spec/procurement.md`, "Payment timing and method") | `V887_1__purchase_payment_method.sql`: nullable columns `method` (CHECK) and `accountId` on `PurchasePayment`; function `purchase_payment_not_over_po` (V1) recreated, it caps the payments of every order. One data change: `PurchaseOrder."paymentStatus"` becomes `not_paid` where it was null on a cash order | Written on `feat/purchase-payment-timing`, first as V879_2_1. Renumbered on 2026-12-25, because V880–V887 reached main before it. The version is **887.1**, after 887 and before 888: `out-of-order` is off, and V888–V889 (Decision Center) and V890–V899 (ADR-S108) stay usable. Checked against every branch on 2026-12-25 |
| ADR-S111, V887_2 | Site measurements (`docs/adr/ADR-S111-field-measurements.md`, `docs/spec/sales.md`, "Site measurements") | `V887_2__sales_measurements.sql`: new tables `SalesMeasurementSheet`, `SalesMeasurementVersion`, `SalesMeasurementGroup`, `SalesMeasurementRow`, `SalesMeasurementPhoto`, `SalesQuotationMeasurement`, RLS `tenant_isolation` on each; triggers that refuse a change to a submitted version; column `SalesSettings."measurementOfflineDays"` (14). One data change: it adds `sales:measurement:*` to the Administrator, Salesperson and Sales Manager roles and a role template "Field Operator" | Written on `feat/field-measurements`. The version is **887.2**, after 887.1 and before 888: `out-of-order` is off, and V888–V889 and V890–V899 stay usable. Checked against every branch on 2026-12-25 |
| ADR-S111, V887_3 | Phones of field operators (`docs/adr/ADR-S111-field-measurements.md`, step 2) | `V887_3__field_devices.sql`: new tables `FieldDevice`, `FieldRecoveredJob`, `FieldRecoveredPhoto`, RLS `tenant_isolation` on each; nullable column `RefreshToken."fieldDeviceId"`. One data change: it adds `sales:field_device:manage` to the Administrator roles | Written on `feat/field-app`. The version is **887.3**, after 887.2 and before 888, for the same reason. Checked against every branch on 2026-12-25 |
| ADR-S111, V887_4 | Questions about site measurements (`docs/adr/ADR-S111-field-measurements.md`, step 3) | `V887_4__measurement_questions.sql`: nullable columns `askedById`, `askedRows`, `answer` and two CHECKs on `SalesMeasurementVersion`. No row changed | Written on `feat/field-step3`. The version is **887.4**, after 887.3 and before 888, for the same reason. Checked against every branch on 2026-12-25 |
| ADR-S110, V887_4_1 | Moving a company from QuickBooks Desktop (`docs/adr/ADR-S110-quickbooks-migration.md`) | `V887_4_1__quickbooks_list_import.sql`: new tables `QuickbooksImportRun` and `QuickbooksLink`, RLS `tenant_isolation` on both. New tables only; no existing row changed | Written on `phase/QB-2-import-screen`, first as V879_3. Renumbered on 2026-12-25 before the merge, because live was already at 887.3: `out-of-order` is off, so a lower number would stop the release. The version is **887.4.1**, after 887.4 (site measurements, step 3) and before 887.5 (taken on `feat/inventory-ease`), so that number stays usable. Checked against every branch on 2026-12-25 |
| V887_5 | Product view order (`docs/spec/core.md`, "Product view order") | `V887_5__product_view_order.sql`: nullable column `Product."viewOrder"` with a CHECK (0–999999). No row is changed | Written on `feat/inventory-ease`. The version is **887.5**: the next free number after 887.4.1. Checked against every branch and worktree on 2026-12-25, again on 2026-12-26 |
| ADR-S111, V887_7 | Stone, thickness and customers on site (`docs/adr/ADR-S111-field-measurements.md`, points 23-26) | `V887_7__measurement_stone_and_thickness.sql`: nullable columns `stoneProductId`, `thickness` on `SalesMeasurementSheet`; permission `sales:measurement:customers`, given to Administrator, Salesperson and Sales Manager | Written on `feat/field-app-polish`. The version is **887.7**: the next free number after 887.6. Checked against every branch and worktree on 2026-12-27 |
| ADR-S106, V887_8 | A supplier paid with cash of another currency (`docs/adr/ADR-S106-pos-multi-currency-tender.md`, section 21) | `V887_8__purchase_payment_tender.sql`: nullable columns `tenderCurrencyId`, `tenderAmount`, `tenderRate`, `changeAmount` on `PurchasePayment` with a CHECK (all or none; cash only). No row is changed | Written on `feat/pay-suppliers-in-dollars`. The version is **887.8**: the next free number after 887.7. Checked against every branch and worktree on 2026-12-27 |
| V887_9 | Rights of the document engine (`docs/spec/documents.md`, "Registry seeding") | `V887_9__document_rights_of_built_in_roles.sql`: no table is changed. One data change: built-in roles (`isSystem`) without `role:update` lose their `document:*` permissions, in every company; administrators and the roles a company made itself keep theirs | Written on `fix/pos-phone-rehearsal`. The version is **887.9**: the next free number after 887.8. Checked against every branch and worktree on 2026-12-28 |
| ADR-S113, V887_10 | Price lists chosen at the till (`docs/adr/ADR-S113-till-price-lists.md`, `docs/spec/pos-retail.md`, "Price lists") | `V887_10__till_price_lists.sql`: column `Pricelist."tillSelectable"` (false on every row there is), nullable columns `Order."pricelistId"` and `Invoice."pricelistId"` with a partial index; new table `PosSaleApproval` (append-only through `guard_finance_append_only`, RLS `tenant_isolation`); `SyncReviewItem_kind_check` also allows `till_approval`. No existing row is changed, and the version before it runs on the new database | Written on `feat/pos-price-list-selector`. The version is **887.10**: the next free number after 887.9 (Flyway orders the parts as numbers, so 10 comes after 9). `out-of-order` is off, and V888 and up stay usable. Checked against every branch and worktree on 2026-12-29 |
| ADR-S114 | A scanned barcode must belong to the item (`docs/adr/ADR-S114-item-check.md`), step 0: a test app | None | Written on `feat/item-check-proof`. Only the ADR number is taken. Checked against every branch on 2026-12-29 |
| ADR-S115, V887_12 | One place for every selling price (`docs/adr/ADR-S115-one-price-system.md`) | `V887_12__pack_pricing.sql`: column `PricingPolicy."packPricing"` (false everywhere); new table `ProductVariantUomPrice` (RLS `tenant_isolation`), empty. No row is changed | Written on `feat/one-price-system`. The version is **887.12**, for the reason given at V887_10. Checked against every branch on 2026-12-30 |
| ADR-S115, V887_13 | One place for every selling price, step 3 (same ADR, "Migration") | `V887_13__one_price_system.sql`: **drops** `PriceList`, `PriceListItem`, `PriceListAssignment`, `CrmPriceRule` (it stops when one holds a row); turns default lists that only repeat pack prices into the switch `PricingPolicy."packPricing"` and deletes those rules (it stops at any other rule); unique index `PricelistItem_same_rule_key`; `pack_price` allowed on sales lines; permissions `crm:pricing:*` and `price_list:manage` go. The version before it does **not** run on the new database | Written on `feat/one-price-remove-old`. Checked against every branch on 2026-12-30 |
| ADR-S116 | A shop's own server as the main server, with an online copy | No migration. Proof and tools in `infra/shop/` | Written on `feat/shop-server-copy`. Number checked against every branch on 2027-01-02 |
| ADR-S115, V887_14 | One place for every selling price, step 4 (same ADR, "Price history") | `V887_14__price_history.sql`: four nullable columns on `SalesPriceHistory`; its RLS policy becomes the usual one (work without a company may write); triggers on `Product`, `ProductVariant`, `ProductUom`, `ProductVariantUomPrice`; the function behind the trigger on `PricelistItem` is replaced. No existing row is changed, and the version before it runs on the new database | Written on `feat/one-price-history`. Checked against every branch on 2026-12-30 |
| V887_15 | The till asks which unit is sold (`docs/spec/pos-retail.md`, "Which unit is sold") | `V887_15__ask_unit_at_till.sql`: column `Product."askUnitAtTill"` (false on every row there is). No till changes until somebody ticks it on a product, and the version before it runs on the new database | Written on `feat/till-unit-choice`. The version is **887.15**, for the reason given at V887_10. Checked against every branch on 2026-12-31 |
| ADR-S117 | The shop server package (`docs/adr/ADR-S117-shop-server-package.md`) | No migration | Written on `feat/shop-server-package`. Checked against every branch on 2027-01-02 |
| ADR-S118, V887_16 | The online copy of a shop's own server (`docs/adr/ADR-S118-online-copy.md`) | `V887_16__server_clock.sql`: one new table without company data. The version before it runs on the new database | Written on `feat/shop-online-copy`. Checked against every branch on 2027-01-02 |
| ADR-S119 | The online inbox for phones (`docs/adr/ADR-S119-online-inbox-for-phones.md`) | No migration (V887_17 was kept for it and is free) | Written on `feat/phone-inbox`. Checked against every branch on 2027-01-02 |

A stream outside IPR that needs a migration takes the next free number **above V722** and records it here.
