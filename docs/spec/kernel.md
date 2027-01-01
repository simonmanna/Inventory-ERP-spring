# Kernel (platform) — `kernel`

| | |
|---|---|
| Phase | P1 |
| Nest source | `reference/nest-api/src/kernel`, `reference/nest-api/src/health`, `reference/nest-api/src/observability` |
| Routes | 82 — full table: [generated/kernel.md](generated/kernel.md) |
| Feature flag | always on |
| Java package | `com.inventoryerp.kernel` |

## Purpose

Identity, staff, tenancy, authorization, idempotency, settings, audit, events/outbox, approvals, files, notifications, feature flags & module loader, recurring documents, webhooks, global search, reports access, three-way-match service, sequences, workflow/lifecycle registries, health and metrics.

## Functional areas

| Area | Endpoints / scope |
|---|---|
| auth | `/auth/*`: login, mfa-login, refresh, forgot/reset/change password, mfa enroll/verify/disable, me, sessions (list/revoke), permissions catalog |
| staff | `/roles` CRUD; `/users` CRUD + reset-password, PIN set/clear, unlock |
| settings | `/settings*`: scoped key/value (org/branch/user) with registry + resolver (`setting-registry.ts`, `setting-resolver.service.ts`), company, features, developer, inventory-defaults, effective view |
| approvals | `/approvals`, `/approval-policies`, `/approval-workflows`: multi-step approval engine used by expenses, procurement, cash variance |
| audit | `/audit-logs` read; `AuditService.log(entity, entityId, action, old, new)` called by every write service |
| files | `/files`: upload (multipart), list, signed URL, download, delete |
| notifications | `/notifications`, `/push`: in_app/email/sms/push, preferences, VAPID subscribe |
| feature flags / modules | `/feature-flags`, `/modules/*`: per-org module enablement (`OrganizationModule`), `@RequiresModule` guard |
| recurring | `/recurring`: recurring documents with pause/resume/end; tick job every 10 min |
| webhooks | `/webhooks/endpoints`, deliveries; HMAC-signed delivery, retry job every minute, secret rotation |
| search | `GET /search` global search across partners/products/documents |
| reports access | `/reports/access/*`: which report keys (`packages/shared/src/reports.ts`) each role may see |
| three-way match | `/procurement/three-way-match/*` (service lives in kernel in Nest; port into procurement module, keep paths) |
| health | `/health`, `/health/live|ready|startup` (done in P0) |

## Business rules to reproduce exactly

1. Login requires `organizationCode`; user must belong to that org, be active, not locked. 10 failed attempts → `lockedUntil = now + 15 min`; successful login resets the counter. Record every attempt in `LoginAttempt` (ip, user agent, success, reason).
2. MFA: if `mfaSecret` is set, login returns `{ mfaToken, requiresMfa: true }`; the mfaToken (24 random bytes, base64url) is stored hashed as an `IdempotencyRecord` row `mfa:<sha256>` (status `pending`, 5-minute window); `mfa-login` validates TOTP then issues tokens.
3. Refresh token rotation: each refresh revokes the old row and sets its `replacedById`; presenting an already-rotated (revoked) token returns 401 `Invalid or expired refresh token`. (The Nest code does **not** revoke the rest of the chain on reuse; kept identical.)
4. POS session check (`pos-session-check.ts`): valid `X-Pos-User` overrides actor; revoked/deactivated POS user → 401 + `X-Pos-Session: revoked` except on PIN routes.
5. POS eligibility (`pos-eligibility.ts`): which roles/users may PIN-login on a terminal (port spec `pos-eligibility.spec.ts`).
6. Role policy (`role-policy.spec.ts`): system roles cannot be deleted/renamed; a user cannot grant permissions they do not hold; last administrator cannot be removed.
7. Permissions guard requires ALL listed permissions; reads permissions from DB unless `PERMISSIONS_DB_LOOKUP=false`.
8. Idempotency: see CONTRACT.md §6; port `idempotency.service.ts`, `business-outcome.ts` and both specs exactly.
9. Tenancy: port `tenancy.extension.ts` semantics — which models are org-scoped, soft-delete filter, and the explicit escape hatches (`raw` client) — into the Hibernate filter setup.
10. Sequences: per-org per-document-type Postgres sequences with optional yearly key `:YYYY`; formatted `prefix + padStart(padding, "0")` (`sequence.service.ts`).
11. Read-only middleware: `READ_ONLY_MODE=true` rejects non-GET.
12. Rate limiting: `StaffAwareThrottlerGuard` 100/60 s, 600/10 min keyed by staff id when authenticated.
13. Encryption service: AES-GCM with IV + tag columns for MFA secrets — must decrypt existing data.

Error messages: copy verbatim from the "Error messages" table in the generated spec.

## Events

Emits `user.registered`, `user.logged_in`, approval events; outbox worker ships `EventOutbox` rows to webhooks.

## Scheduled jobs

outbox-ship 30 s, webhooks-retry 1 min, recurring-tick 10 min, cleanup-notifications hourly, cleanup-tokens daily.

## Notes and pitfalls

- Access tokens must NOT carry permissions (header size); login body still returns `permissions[]`.
- Seed (`SeedRunner`) belongs to this phase so the web login works on a fresh Spring DB.
- Organization bootstrap (`POST /organizations/bootstrap`) lives in core but creates kernel rows (roles, admin user, settings) — coordinate.

## Porting checklist

- [x] Read every file under "Source files to port" in the generated spec
- [x] Entities tuned (collections/locks/query methods) — generator marker removed where edited
- [x] DTO records with Bean Validation mirroring class-validator rules
- [x] Services: rules above + verbatim errors + same transaction/locking boundaries
- [x] Controllers: same paths/verbs/status/permissions/response shapes
- [x] Events published/consumed as in Nest
- [x] Jest specs ported; integration tests; authz + tenant isolation tests
- [ ] Parity scenarios `contract-tests/scenarios/kernel-*.json` — zero unexplained diffs
- [x] Web screens for this module work against Spring (no console errors)
- [x] `docs/PORT_STATUS.md` updated

## Implementation notes (Nest behaviour reproduced on purpose)

- `@Idempotent` routes (e.g. `POST /auth/login`) answer **200**, not 201: the Nest interceptor overwrites the
  route status with the handler result status (200) or the cached status on replay.
- Guards run after routing, in Nest order: unknown route -> 404 `Cannot GET /api/v1/...`; missing token ->
  401 `Authentication required`; missing permission -> 403 `Missing required permission(s): a, b`;
  `@RequiresModule` -> 403. The throttler (100/60 s + 600/10 min, x5 for signed-in staff, per route) runs last.
- HttpExceptions constructed with a plain string (`new HttpException('...', 403)`, `ThrottlerException`)
  are rendered by the Nest global filter as a bare JSON string body; reproduced.
- `PermissionsGuard` DB mode is the only mode (access tokens no longer carry permissions, CONTRACT section 7).
  Permissions are cached per user for at most 60 s and evicted on any role/user write.
- Validation errors are Nest-shaped (`message: string[]`, class-validator wording). An unknown property is
  reported alone (`property x should not exist`), not together with other violations.
- `POST /auth/reset-password` with an invalid token is an unhandled error (500) in Nest (`throw new Error`); kept.
- Webhook retries: like Nest, the tick only picks `pending` deliveries (a `failed` delivery is not retried).
- `POST /push/subscribe` requires `notifications:write`, as in Nest. The web client registers a browser only for people who
  hold it, and for the login of that browser, not for a PIN at the till; it runs on every page, so a refusal is not shown.
- Global search: the pg_trgm pass fails (the extension is not in the schema) and falls back to the substring
  hits, exactly like Nest.
- `/procurement/three-way-match/*` is ported in P4 together with the procurement tables.

## Deviations

Post-parity hardening (owner-approved 2026-11-10): `CredentialThrottle` (V442) + `CredentialGuard` for PIN lockouts;
an invalid / expired / foreign `X-Pos-User` token answers 401 `X-Pos-Session: revoked` instead of falling back to the
bearer identity (PIN screens excepted); `POST /users/:id/unlock` clears PIN counters; the outbox claim sets
`status = 'claimed'`. Details: `docs/spec/pos.md` "Post-parity hardening".

Bug fixes where the Nest code could never work (owner-approved 2026-11-27):

1. **MFA login / enrollment lookups** - Nest looked the pending `IdempotencyRecord` up with
   `organizationId: ''`, so `mfa-login` always answered `MFA token invalid or expired` and `mfa/verify`
   always `No MFA enrollment in progress`. Spring looks the row up by its unique key (`mfa:<sha256>`; for
   enrollment the caller's organization + key). Messages and flow are otherwise identical.
2. **MFA secret decryption** - Nest's `EncryptionService.decrypt` compared a 3-byte prefix with the 2-byte
   `v1` tag (always failing) and `readMfaSecret` passed an empty IV/tag. Spring writes the identical format
   (scrypt key, AES-256-GCM, `base64("v1"+ct)`, IV/tag columns) and decrypts it correctly; a unit test
   decrypts a ciphertext produced by `node:crypto` with the Nest parameters.
3. **Seed (P1 subset)** - `SeedRunner` seeds the kernel/login-critical part of `prisma/seed.ts` 1:1
   (currencies, permissions, DEMO org, Administrator, admin user, taxes, categories, partners, fiscal year,
   branch, table zones, staff roles + users + PINs, kitchen stations, POS tables). UoM/products/stock, chart
   of accounts, menu, DMS registry and approval workflows are added by the phases that own those modules.
4. **Entity listener** - assigns `organizationId` on persist for org-scoped entities (Nest tenancy
   extension) and refuses cross-organization updates; it does not auto-fill `createdBy`/`updatedBy` (Nest
   services set those explicitly; auto-filling would change the rows written).
5. **`/metrics` body** - same route, `@Public`, `METRICS_TOKEN` gate and messages (`Invalid metrics token`,
   `METRICS_TOKEN is not configured` under the `prod` profile) and content type as Nest. The `erp_process_*`
   gauges keep their names (JVM heap/non-heap instead of Node RSS); `erp_node_info` becomes `erp_jvm_info`,
   followed by the Micrometer Prometheus registry (JVM, HTTP, Hikari). Actuator web endpoints are not exposed.

Approval rules fail closed (owner decision 2026-12-19, [ADR-S061](../adr/ADR-S061-configurable-approval-rules.md),
"Amendment 2026-12-19"):

- **Deciders** (differs from Nest). A stage that names no approver permission asks for `approvals:decide`. Nobody can
  approve when the rule or stage is gone, broken or resolves to nobody. The requester never decides their own request.
- **Amount bands** (differs from Nest). Below the first band no approval is needed. Above the last one, or with a rule
  that has no stage, a request is opened that waits for a repaired rule.

SG-0 stabilization (2026-11-06), owner-approved 2026-11-27:

- **Global search is scoped.** Nest returned every type to any signed-in user. `GET /search` now returns only types the
  caller has read permission for, applies the caller's branch scope, and honours own-orders-only for sales orders. It
  also finds sales orders and quotations. Scope is checked after the per-type limit, so a restricted user can see fewer
  than five hits of a type.

Idempotency lease and fencing (owner-approved deviation OD-14, 2026-11-28, [ADR-S094](../adr/ADR-S094-centralized-sales.md)
§6, C1a, V730):

- **D-IDEM-1 fixed.** Nest deleted a money operation's pending record after 2 minutes without an outcome and ran the
  handler again, even while the first execution was still running. Spring gives every execution an attempt number,
  an owner token and a lease (120 s by default, `erp.idempotency.lease-seconds`). A retry inside the lease answers
  `OPERATION_PENDING` as before. After the lease, a retry takes the key over by compare-and-set only when the earlier
  attempt left no commit evidence (POS sale routes resume from their recovery evidence as before). Every write
  transaction of an attempt must still own the key when it commits (`IdempotencyTransactionListener`): the outermost
  one stamps `committedAttempt` under the record's row lock, a nested `REQUIRES_NEW` one writes an
  `IdempotencyEvidence` row (no lock, so no self-deadlock). A superseded attempt rolls back and answers 409
  `OPERATION_PENDING` with a "took this operation over" message, or the winner's stored response. Completion, the
  `safeToRetry` cache, release and the sync `releaseStale` only touch the record of their own attempt, never one with
  commit evidence. Contract text: `docs/CONTRACT.md` §6. Tests: `IdempotencyLeaseIT` (IL-1…IL-10, TP-6).
- **A lock or a check is no evidence** (2026-12-24). Settling a table or a saved order first locks it, and a payment is
  checked before anything is written, each in a transaction of its own that commits. Both stamped `committedAttempt`, so
  a refusal after them was kept as `OPERATION_PENDING` for good, where Nest answers `safeToRetry: true`. They run as
  `RETRY_SAFE_TX` now (`PosService`, `PosInvoiceService.preflightPayment`); the sync ledger leaves them out as well, so
  the same refusal of a synced sale is a `BUSINESS_RULE` that can be retried, not a `PARTIAL_COMMIT`. Test:
  `PosRefusedSaleIT`.
- **TA-6.** `VirtualLocationService.ensure` (find-or-create of system locations) runs its `REQUIRES_NEW` transaction as
  `RETRY_SAFE_TX`, so it neither holds a failed request's key nor passes through the fence. Saving the sales settings
  creates the default `SALES-QUARANTINE` location up front, so the first rejecting proof of delivery does not.

Owner-requested extension (2026-11-13), no Nest counterpart:

- **Sidebar menu.** Developer Settings (`/settings/developer`, card "Sidebar menu") lists the side menu as a tree of boxes: heading, module,
  page. A heading or module stands for everything below it. Kept in the `features` map of `PUT /settings/developer`: a page
  taken out has the key `menu:<module>:<address>` = `false`; a module's own switch goes off with its last page and on with its first
  (`web/src/lib/menu-visibility.ts`). The three POS pages with a switch in the POS settings keep using that one. Developer
  Settings itself cannot be taken out. This is about the menu, not about rights: a page left out still opens by its address.
- **Sidebar tagline.** `PUT /settings/developer` accepts `sidebarTagline` (string, at most 60 characters after
  trimming; blank or `null` clears it), stored in `Organization.settings.sidebarTagline`. `GET /settings/developer` and
  `GET /settings/features` return it (`null` when unset). The web sidebar shows it under the organization name and
  falls back to "Point of Sale". Tests in `SidebarTaglineIT`.


IPR Phase 3 (2026-11-27, awaiting owner approval; evidence `docs/audits/ipr-evidence/3-security-controls.md`):

- **S9: SoD approval aliases.** `assertSeparated` is also cleared by an approval through the engine whose entity type
  maps to the pair, when at least one approver made none of the document. The mappings are: stock write-off ←
  `stock_out`, `waste`, `stock_transfer_loss`; stock adjustment ← `inventory_count_submit`. Before, the exemption only
  matched when the entity type equalled the pair key, which never happened for these documents.
- **S2 (P15-6): default SoD pairs for new organisations.** `POST /organizations/bootstrap` seeds `stock_adjustment`,
  `stock_write_off` and `inventory_valuation` active. The list is set by property `erp.sod.new-org-active-pairs`.
  Existing organisations and the DEMO seed are unchanged; switching them on is an owner decision.
  Added to the default list since: `document_reversal`, `journal_reversal`, `vat_settlement`,
  `bank_statement_signoff` (accounting C5), `expense_payment` (EXP-R2), `pos_write_off` and
  `stored_value_write_off` (accounting D6; `docs/spec/accounting.md`).
- **OPS-1: notifications without a user.** The fiscal period coverage alert and the fleet reminders are now sent to
  the active holders of `fiscal_period:create` and `fleet:report` (`NotificationsService.sendToPermission`). Before,
  they were one notification row with no `userId`, which reached no inbox. `FleetReminderLog.notificationId` keeps the
  first notification id.
- **OPS-2: approver notifications** skip inactive and deleted users.
- **Setting** `inventory.transitLossApprovalThreshold` (number, default 0, cascades): see `docs/spec/inventory.md`
  S3.

IPR Phase 4 (2026-11-27, awaiting owner approval; evidence `docs/audits/ipr-evidence/4-golive-p2.md`):

- **S-6: tenant-bound connections (ADR-S093).** Every pooled connection gets `app.org_id` set to the caller's tenant
  (or `''` without one) when it is taken from the pool, so row-level security also restricts a tenant's statements
  outside a transaction. Before, only `TenantAwareTransactionManager` set it, so non-transactional reads ran
  unrestricted. Work without a tenant keeps the system mode (unrestricted): the remaining gap, an owner sign-off item.
  Property `app.tenancy.bind-connections` (default `true`) switches it off for an emergency. No API change.


### IPR review 1 (2026-11-27, awaiting owner approval)

- **Tenant data source unwrap (finding 6).** `TenantBindingDataSource.unwrap(DataSource.class)` answers the wrapper,
  not the raw Hikari pool (pool types and MXBeans still unwrap to the pool; Spring Boot reaches the pool for Flyway via
  `getTargetDataSource()`).
- **Alias approvals (finding 7).** `SegregationOfDutiesService.approvedByAlias` only considers the latest approved
  request not yet consumed (`consumedAt IS NULL`); an approval used by an earlier action no longer clears the pair.
- **`inventory.maxBackdateDays` text (finding 1).** The setting description states that till and device times (sync
  ops, POS sales and payments, cash sessions, cash drawer) are accepted and flagged, never refused.
- **Document permissions in roles (2026-12-03, owner request).** Nest validates role permissions against the fixed
  catalog only, yet seeded roles hold the document-engine keys the engine checks (`document:<type>:<action>`), so such a
  role could not be saved from the role editor. `POST/PATCH /roles` also accept `<base>:<type|category>:<action>` and
  `<base>:<action>` for every active `DocumentTypeDef` and engine action (`DocumentPermissionKeys`, implemented by
  `documents.DocumentPermissionCatalog`). `GET /auth/permissions` appends groups `document_<type>`,
  `documents_<category>_category` and `documents_any_type` (school types accepted but not offered).

### Emails of users (2026-12-26, branch `fix/retail-pos-e2e`; awaiting owner approval)

Nest compares emails letter by letter. Here one address is one person, whatever the capitals:

- Sign-in, password reset, company switch and approval by a manager's email find `Anna@shop.com` for `anna@shop.com`
  too (`UserAccounts.byEmail`). Two accounts made earlier that differ in capitals only each keep their own spelling.
- `POST /users`, `PATCH /users/:id` and `POST /organizations/users/invite` refuse such a second account with the message
  they had. The email is stored as it was typed.
- A removed user can be entered again. The email is unique in the company and stayed with the removed row, so the
  request ended in "This operation conflicts with one that was just completed". The removed row now gives the address up
  (`removed-<first 8 of the id>-<email>`, with an audit entry); the new user is a new row, the history stays with the
  old one.

Tests: `UserEmailIT` (3).

### A locked till PIN (2026-12-26, branch `fix/retail-pos-e2e`; awaiting owner approval)

Ten wrong PINs lock the PIN of that person for 15 minutes. Nest counted them on the user, so the staff list said "Locked"
and a new PIN or Unlock ended it. Since V442 they are counted in `CredentialThrottle` and both were lost: the list said
"Active" without an Unlock button, and a new PIN was refused until the 15 minutes were over, although the window for it
says that the lock is cleared. `lockedUntil` of `GET /users` and `GET /users/:id` is now the later of the login lock and
the PIN lock, and `POST /users/:id/pin` clears the wrong tries.

The sign-in list of the till shows the last name too when two people share a first name, and the staff list always does.

Tests: `PinLockIT`, `staff-name.test.ts`.

### First number of a new series (2026-12-26, branch `fix/retail-pos-e2e`)

Yearly numbers (`journal:GEN:2027`, `invoice:2027`, `payment:2027`, …) get their Postgres sequence with the first document
of the year. When several requests took that first number together, one of them could fail with "relation seq_… does not
exist" and was rolled back, about once in 2,300 tries (the `Acc0IdempotencyIT` [P1-d] flake of the CI).
`SequenceService` now lets one request at a time create a series, under an advisory lock on its name. Test:
`KernelIT.firstNumbersOfANewSeriesAtOnce`.

### Company time zone (ADR-S105)

Nest cuts days by the host's clock or by UTC. Here `Organization.timezone` cuts every business day
([ADR-S105](../adr/ADR-S105-company-time-zone.md) lists all deviations and the limits).

- **Java and SQL.** `BusinessZone` and the functions of V864 (`company_today`, `company_day`, `company_between`) are the
  only way to take "today" or the day of a moment. `CompanyDayGuardTest` refuses others.
- **Connections.** `TenantBindingDataSource` sets `app.time_zone` with `app.org_id`, in the same round trip.
- **Settings.** The company's zone is picked from a list under Settings → Company → Organization; the zone of the
  installation is `APP_TIMEZONE`. `PATCH /organizations/me/settings` answers 409 "The time zone cannot change to X: N
  posted journal entries would move into or out of a closed period. Reopen the period first." (`TimeZoneLock`). A change
  takes effect at once.
- **New company.** `POST /organizations/bootstrap` without `timezone` stores the zone of the installation
  (`APP_TIMEZONE`) instead of UTC.

## Status

P1 done: 79/79 routes (+17 routes the generator missed). `/procurement/three-way-match/*` (3 routes) moved to P4.

## Approval controls (CTRL-1)

Status: built, not compiled, not run. Tests in `ApprovalControlsIT`.

- **Conditions**: `ApprovalWorkflow` and `ApprovalStep` take `branchId` and `departmentId`, read from the snapshot keys of the same name. Without `departmentId` in the snapshot the requester's department is asked of `ApprovalOrgDirectory` (implemented by `hr`) and frozen on the snapshot. A conditioned workflow beats a general one, then `minAmount` decides as before.
- **Hierarchy**: step `approverScope = department_manager`. Without a head who can decide, the permissions chosen on the step decide; without those the request is blocked (ADR-S061, amendment 2026-12-19).
- **Limits**: `ApprovalLimitService`, `/approval-controls/limits`.
- **Separation of duties**: `SegregationOfDutiesService`, `/approval-controls/sod-rules`. The pair key is also the approval entity type. `decide` refuses makers named in the snapshot key `makerIds` (comma separated) while the pair is enforced. Audit entity `SodCheck`.
- **Hook for other modules**: `ControlledActionService.authorize(Action)` runs the approval gate, then separation of duties, and returns `Outcome`. Use `SegregationOfDutiesService.CREDIT_OVERRIDE` (lane C) and `SUPPLIER_BILL_APPROVAL` (lane D) as pair keys. The caller stops on `allowed == false` and reports `approvalRequestId`.
- **Stale approvals**: `ApprovalsService.checkOrRequestApprovalOfAmount` cancels an approval given for a lower amount.
- **Controlled changes**: `ControlledConfigService.holdIfControlled`, applied through `ConfigChangeApplier` beans on `approval.decided`.

### Configurable rules and approval hub (ADR-S061)

Status: built and compiled; `ApprovalConditionsTest` run; `ApprovalRulesIT` written, not yet run (needs Docker). Extension, no Nest counterpart, owner-approved 2026-11-27.

- **Rule conditions**: `ApprovalWorkflow.conditions` is an AND/OR tree (`ApprovalConditions`) on snapshot fields; `precedence` orders rules before specificity; `priority` is stamped on requests (snapshot `priority` wins).
- **Stage conditions and assignees**: `ApprovalStep.conditions` skips a stage when false; `approverScope` `user` / `role` with `approverUserIds` / `approverRoleIds`. Named scopes drop the requester and fall back to the permissions chosen on the stage; with none chosen the request is blocked (amendment 2026-12-19).
- **Who files and reads a request** (deviation, owner-approved 2026-12-20): only a document files one, through `ApprovalsService.requestApproval`; Nest's `POST /approvals/request` is not offered. `GET /approvals`, `/approvals/{id}` and `/approvals/{id}/timeline` answer its requester, whoever decided on it or may decide on one of its stages, and holders of `approvals:read`, `approvals:decide` or `approvals:manage`. For anybody else the request does not exist. Tests: `ApprovalFailClosedIT`.
- **Line managers, strict types and delegation** (ADR-S104, approved 2026-12-19; amendment of 2026-12-20 in ADR-S061):
  stage scope `line_manager`; `StrictApprovals` names the document types whose submission is refused when nobody can
  decide, whose rejection needs a reason, and whose approvals can be delegated (`/approvals/delegations`, V865). No
  other document type changes. Tests: `StrictApprovalsIT`.
- **Hub**: `ApprovalHubService` — `/approvals/inbox`, `/approvals/summary`, `/approvals/{id}/timeline`; builder helpers `/approval-workflows/meta`, `/approval-workflows/simulate`.
- **Wire**: additive JSON fields on approval requests, workflows and steps (see ADR). Migration V421.

## Document numbering (CTRL-2)

Status: built, not compiled, not run. Tests in `DocumentNumberingIT`.

`/document-numbering`: `GET` (permission `document_numbering:read`), `PUT /{key}`, `DELETE /{key}`, `POST /{key}/advance` (permission `document_numbering:manage`). `{key}` is a logical key of `DocumentNumberCatalog` (`po`, not `po:2026`). `SequenceService.next` keeps its signature. For a catalogue key it reads `DocumentNumberFormat` and, when a row exists, uses its prefix, suffix and padding instead of the arguments. Tokens: `{YYYY}`, `{YY}` (year of the key when it has one), `{MM}`. A new document type gets a format by adding one catalogue line.
