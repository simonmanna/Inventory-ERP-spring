# Operations

## 1. Deployment topologies

| Topology | Stack |
|---|---|
| Single café (LAN server / mini-PC) | `docker compose up -d --build` → Postgres 16 + API + nginx web on :8080; terminals use the server's LAN IP (`CORS_ALLOW_LAN=true`) |
| Hosted (VPS) | same images behind Caddy (TLS, zstd/gzip) — see `docs/legacy/DEPLOYMENT.md` and `deployment/demo` in the legacy repo |
| Branch relay node (ADR-S083 O7) | same image on a branch mini-PC with its own Postgres, `ERP_SYNC_MODE=branch` (see §1a); the branch's tills sync to it over the LAN; HQ stays the system of record |
| A shop's own server | installer, tested but not in use: one computer, two disks, https without internet, continuous backup (`infra/shop/`, [runbook](runbooks/shop-server.md), [ADR-S117](adr/ADR-S117-shop-server-package.md)) |
| Online copy of a shop's own server | tested but not in use: logical replication through an encrypted line, API with `READ_ONLY_MODE=true`, one address for shop and copy (`infra/shop/online/`, [ADR-S118](adr/ADR-S118-online-copy.md)) |

Minimum server: 2 vCPU, 4 GB RAM, SSD. Recommended: 4 vCPU, 8 GB. JVM heap = 75 % of container RAM.

## 1a. Branch relay node (ADR-S083 O7)

1. At HQ, register the branch server as a device: Settings → Devices, or `POST /sync/devices/register` with
   `{"name": "...", "platform": "branch", "branchId": "<branch>"}`. Keep the returned token. Register the branch's tills
   at HQ too, bound to the same branch.
2. On the branch machine run the API with its own database and:
   `ERP_SYNC_MODE=branch`, `ERP_SYNC_SERVER_ID=<unique, e.g. branch-arusha>`, `ERP_SYNC_BRANCH_HQ_URL=https://<hq>/api/v1`,
   `ERP_SYNC_BRANCH_TOKEN=<token>`, `ERP_SYNC_BRANCH_ORGANIZATION_ID=<org id>`, `APP_JOBS_ENABLED=false`
   (Spring relaxed binding of `erp.sync.*`). Optional: `ERP_SYNC_BRANCH_INTERVAL` (PT10S), `ERP_SYNC_BRANCH_PULL_INTERVAL`
   (PT30S), `ERP_SYNC_BRANCH_TIMEOUT` (PT10S).
3. Point the tills at the branch server's LAN address. Within a minute the branch has HQ's master data and the tills.
4. Watch `GET /sync/branch/status` (any till token): `pendingHqPosting` should drain whenever the WAN is up;
   `lastError` says why it does not. Rejections appear at HQ under Sync dead letters (device = the branch server).
5. Back up the branch database nightly with WAL (§7c). After a restore just start it: it reads HQ's feed first.

### Compose: HQ and a branch on one machine (demo, drill) or a branch machine

```bash
# .env: BRANCH_HQ_ADMIN_EMAIL, BRANCH_HQ_ADMIN_PASSWORD, BRANCH_CODE (an HQ branch code), optional BRANCH_HQ_ORG (DEMO),
#       BRANCH_SERVER_ID (branch-1), BRANCH_PORT (3003; Grafana uses 3002), BRANCH_HQ_URL (default: this file's api service)
docker compose --profile branch up -d --build          # HQ + branch; Android tills use http://<host>:3003,
                                                        # browser tills open http://<host>:8081 (BRANCH_WEB_PORT)
infra/docker/branch/drill.sh                            # cut the link, restore the branch, compare HQ (needs curl, jq)
# On a branch machine with a remote HQ:
BRANCH_HQ_URL=https://hq.example.com/api/v1 BRANCH_HQ_ORIGIN=https://hq.example.com \
  docker compose --profile branch up -d branch-db branch-enroll branch-api branch-web
```

Browser tills at the branch: open the branch web app (:8081) while HQ is reachable, sign in (sign-in goes to HQ), then
Settings → Offline Devices → This browser, choose the branch, register. With HQ down the app shows its offline banner
and the POS keeps selling through the branch server.

`branch-enroll` registers the branch once and keeps its token in the `branchenroll` volume. To re-enrol (token
revoked at HQ): `docker compose --profile branch run --rm --entrypoint rm branch-enroll /enroll/branch.env`, then start
the profile again.

## 2. Configuration

All configuration is environment variables (`.env.example` documents every key). Profiles:
`dev` (default in compose), `prod` (JSON logs, strict secrets check, no error detail), `seed`.
Same variable names as POS-CAFE, plus `JDBC_DATABASE_URL`, `DB_USER`, `DB_PASSWORD`,
`APP_ENCRYPTION_KEY`, S3/SMTP/Twilio/VAPID keys.

**Time zones** ([ADR-S105](adr/ADR-S105-company-time-zone.md)). Each company has its own time zone (Settings, stored in
`Organization.timezone`). It decides "today", report days, weeks and months, due dates and receipts. Set `APP_TIMEZONE`
to the zone of the installation (e.g. `Africa/Kampala`): a new company starts with it, work without a company uses it,
and the time filter of the dashboards counts "today" by it (compose passes it on; native: `docs/integrations.md`). Use a
name, never an offset. The JVM and the database session stay UTC; stored times do not change. Changing a company's zone
is refused while it would move a posted entry into or out of a closed period.

**Tills that take other currencies** ([ADR-S106](adr/ADR-S106-pos-multi-currency-tender.md)).
`POS_MULTI_CURRENCY_ENABLED` is `false` by default: till currencies, their rates and drawer accounts cannot be set up
(409 "Taking payment in other currencies is not switched on for this installation") and tills are told of no currency.
The feature is built in phases; leave the variable off until the ADR's reconciliation gate (MC-3.5) has passed and the
owner has signed it off. Switching it off again later stops new set-up and hides the currencies from the tills; rows
already stored stay.

**Opening balances with a cut-off date** ([ADR-S108](adr/ADR-S108-opening-balances-and-migration.md)). Three variables,
all `false` by default; a change needs a restart.

| Variable | While it is `false` |
|---|---|
| `OPENING_BALANCE_MIGRATION_ENABLED` | No company can set a cut-off date (409 "Moving old balances with a cut-off date is not switched on for this installation"); the Opening Balances page posts directly, as before |
| `OPENING_BALANCE_DECLARED_VAT_ENABLED` | An old advance whose VAT was already declared is refused. Switch it on only with the written approval of a tax accountant |
| `OPENING_BALANCE_EFRIS_TESTED` | A company that sends its invoices to EFRIS cannot set a cut-off date (409). Set it once the sandbox test of that connection has passed |

Leave the first one off until the owner has released the feature: it is built in steps, and the reports and reminders
learn about old balances in the steps after the first. Switched off again later, nothing new is entered; what was posted
stays, and can still be reversed. Going back to an older version of the application does not undo posted balances.

Optional modules load only when their flag is on (`ENABLE_BEVERAGE`, `ENABLE_HR`, ...; mirror with
`VITE_ENABLE_*` for the web build) and are then gated per tenant by its `OrganizationModule` rows.
Performance & Goals (ADR-S104) is an add-on of HR: it is on wherever `ENABLE_HR` is on and needs no variable of its own.
`ENABLE_PERFORMANCE=false` leaves it out of an installation, and Settings → Modules switches it off for one company. Its
job `performance-figures` runs at 20 minutes past every hour (`app.performance.figures-cron`) and calculates a company
once, after that company's midnight. A run that fails is counted in the job metrics and tried again an hour later.
Figures it could not read keep their last value and are marked on the scorecard.
Deploying the release and setting a company up: [runbook](runbooks/performance-goals.md).

Beverage control (bar bottle weighing) organization settings, all optional:

| Setting key | Default | Effect |
|---|---|---|
| `beverage.varianceToleranceG` | `5` | Grams of variance per line before it is flagged (product `varianceToleranceG` wins). |
| `beverage.requireAllBottlesWeighed` | `false` | `true`: a count with unweighed bottles that hold stock can only be submitted with a reason and manager approval (ADR-S004). |

Customer portal (ADR-S011 S10, licence `customerPortal`): `APP_PORTAL_BASE_URL` (e.g. `https://erp.example.com`)
is the web address put in e-mailed portal links when staff do not supply one. Never set
`APP_PORTAL_ALLOW_TEST_PAYMENTS=true` in production — it lets customers "pay" with the mock mobile-money gateway.

Document management (ADR-S044 / S046): files stay in the kernel vault (`STORAGE_DRIVER`, `UPLOAD_MAX_BYTES`), so
backups already cover them. `APP_PUBLIC_WEB_URL` is the web origin used in share links (`<url>/share/<token>`).
OCR of scanned PDFs / images needs `DMS_OCR_ENABLED=true`, the `tesseract` binary on `PATH` and the language packs
named in `DMS_OCR_LANGUAGES` (e.g. `eng+ara`). Jobs: `dms-text-extraction` (5 min), `dms-expiry` (daily 06:15),
`dms-legacy-index` (10 min); all ShedLock-guarded. Helpdesk replies and e-mail dispatch use the SMTP settings.

Automatic exchange rates (FX-8, ADR-S082) are **off by default**; no outbound call is made unless both are set:

| Variable | Default | Effect |
|---|---|---|
| `FX_RATE_FETCH_ENABLED` | `false` | `true` turns on the daily fetch and `POST /currencies/rates/fetch`. |
| `FX_RATE_PROVIDER_URL` | (empty) | JSON endpoint with `{base}` replaced by the company's functional currency, answering `{"rates": {"USD": 0.00027, ...}}` or `conversion_rates` (units per one functional unit; the stored rate is the inverse). |
| `FX_RATE_FETCH_CRON` | `0 30 6 * * *` | When the daily job runs (server time); ShedLock `fx-rate-fetch`. |
| `FX_RATE_PROVIDER_NAME` | `provider` | Stored as the rate's `source`. |
| `FX_RATE_FETCH_RATE_TYPE` | `market` | Rate type the fetched rates are stored under (`official`, `bank`, `cash`, `market`). |

A rate already on file for the day and type (for example entered by hand) is never replaced. A company policy
that requires approved rates of that type leaves fetched rates `pending` until a second person approves them.

Reverse proxy and CRM public routes (CRM production-readiness, 2026-11-22):

| Variable | Default | Effect |
|---|---|---|
| `SERVER_FORWARD_HEADERS_STRATEGY` | `native` | The client address and scheme come from `X-Forwarded-*` only when the connection is from a trusted proxy (Tomcat RemoteIpValve). Rate limits, the audit trail and customer quote acceptance use that address. `none` turns it off. |
| `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES` | Tomcat default (loopback + private ranges) | Regex of the proxies trusted for `X-Forwarded-For`. Set it when nginx is on a public address. A direct client can never spoof its address. |
| `APP_CRM_WEB_LEAD_ORG_DAILY_LIMIT` | `1000` | Website lead-form submissions per organization per rolling 24 h (each form also has its own `dailyLimit`, default 200). Over it the form answers 429. |
| `APP_CRM_EMAIL_OUTBOX_DELAY_MS` | `30000` | How often the CRM e-mail outbox sends due rows (ShedLock `crm-email-outbox`). Without `SMTP_HOST` a CRM e-mail is recorded as "Not sent: outgoing email is not set up" and the sender is notified; nothing is reported as sent. |

Marketing messages (ADR-S109). Accounts are not set here: each company connects its own under CRM & Marketing →
Marketing Settings. Passwords and keys are stored encrypted with a key made from `JWT_ACCESS_SECRET` (or from
`ENCRYPTION_KEY` when that is empty): after a change of that secret every company has to enter them again.

| Variable | Default | Effect |
|---|---|---|
| `ONLINE_COPY_CLOCK` | `false` | `true` on a shop's own server that has an online copy: writes the time and the document counters once a minute (ADR-S118). |
| `APP_CRM_MARKETING_SENDING` | `true` | `false` stops every marketing message and follow-up of all companies. **Set it on every copy of a live database** (tests, drills, restores), or the copy writes to real customers. |
| `APP_CRM_MARKETING_ALLOW_PRIVATE_SMTP` | `false` | `true` allows a mail server in the installation's own network. Everybody with `crm:configure` can then make the server open connections there. |
| `APP_CRM_MARKETING_SEND_CRON` | `*/15 * * * * *` | How often waiting messages are sent (ShedLock `crm-marketing-send`). |
| `APP_CRM_MARKETING_FOLLOW_UP_CRON` | `20 */15 * * * *` | How often follow-ups look for people who are due (ShedLock `crm-marketing-follow-ups`). |
| `APP_CRM_MARKETING_WHATSAPP_BASE`, `…_AFRICASTALKING_BASE`, `…_AFRICASTALKING_SANDBOX`, `…_TWILIO_BASE` | the providers' addresses | Only for tests against a stand-in, or when a provider changes its version. |

The provider reports deliveries and replies to addresses under `/api/v1/public/crm/marketing/callbacks/`, and links in
messages open `/u/…` and `/api/v1/public/go/…`. All of them must be reachable from the internet over https. nginx needs no
extra rule: they are part of the site.

Grant `beverage:approve` only to supervisors: they approve flagged counts and unweighed exceptions and cannot
approve a count they started.

## 2a. HTTPS for the web till (needed for offline mode)

The web till's offline mode (service worker, offline queue) needs a secure origin. Without HTTPS the till works only
while the server is reachable.

- **With a domain name (customer sites):** point the name at the server and issue a normal certificate
  (`certbot --nginx -d <name>`); nginx serves the same site on 443.
- **Without a domain (bare public IP address):** Let's Encrypt issues certificates for IP addresses on its
  `shortlived` profile (about 6 days). This is how the live test server runs since 2026-12-19:

  ```bash
  snap install --classic certbot                      # 5.4 or newer for --ip-address with webroot
  mkdir -p /var/www/letsencrypt
  # nginx, in the :80 server:  location ^~ /.well-known/acme-challenge/ { root /var/www/letsencrypt; }
  certbot certonly --webroot -w /var/www/letsencrypt --ip-address <server address> \
    --required-profile shortlived --cert-name inventory-erp-ip --deploy-hook 'systemctl reload nginx'
  ```

  The site's nginx configuration is one snippet included by two `server` blocks (`listen 80` and `listen 443 ssl`),
  so the two listeners cannot drift.

  **Pages on https, `/api/` also on http** (this server since 2026-12-23): the installed Android app calls `/api/` on
  the http address, so only the pages move.
  - The `:80` server answers `location /` with `return 302 https://$host$request_uri;` and keeps `/api/`,
    `/downloads/`, the ACME path and the static files. 302 and no HSTS: no browser remembers it, there is a way back.
  - A dashboard served over http does not show inside an https page. Serve the Superset port with the same certificate
    (`listen 8088 ssl;` and `error_page 497 =302 https://$host:8088$request_uri;` for old links), and use the https
    address in `SUPERSET_PUBLIC_URL`, `SUPERSET_FRAME_ANCESTORS` and the allowed domains of the embedded dashboards
    (`SUPERSET_EMBED_ALLOWED_DOMAINS` of `tools/superset-provision`).
  - Share links: `APP_PUBLIC_WEB_URL` with the https address. Old links are sent on.
  - For the browser https is another site: everybody signs in again and each till chooses its register again. Sales
    that still wait in the offline queue of a till must be sent before the switch.
- **API settings:** none. The web app calls the API on its own origin, and nginx passes `X-Forwarded-Proto`
  (`SERVER_FORWARD_HEADERS_STRATEGY=native`), so `CORS_ORIGINS` stays unset.
- **Renewal:** certbot's timer (`snap.certbot.renew.timer`, twice a day) renews and reloads nginx. A short-lived
  certificate leaves little slack: if renewal fails for a few days the https address shows a certificate error
  (http keeps working). Check with `certbot certificates` and `certbot renew --cert-name inventory-erp-ip --dry-run`;
  alert on a certificate with less than 2 days left.

## 3. First install

```bash
cp .env.example .env            # fill secrets: openssl rand -base64 48
docker compose up -d db
docker compose run --rm api --spring.profiles.active=prod,seed   # fresh DB only
docker compose up -d --build
curl -fsS http://localhost:3001/api/v1/health/ready
```

The `seed` profile is for demos: it creates the company `DEMO` with sample staff whose passwords and PINs are in this
repository. For real customers leave it out and follow `docs/runbooks/inventory-production-server.md`.

Creating a company (`POST /api/v1/organizations/bootstrap`) is a step for the server itself: nginx answers it with 404
(the web image's `infra/docker/nginx.conf`, and the site snippet on the live test server since 2026-12-22). Call it on the
server against `http://127.0.0.1:3001`, as the runbook's step 5 shows. The demo seeders in `tools/demo-data` already
use that address.

## 4. Upgrade and rollback

Scripted (Linux/macOS: `scripts/upgrade.sh`, Windows: `scripts/upgrade.ps1`):

1. Preflight, then a **pre-upgrade `pg_dump`** inside the db container (`var/upgrade-backups/pre-upgrade-<ts>.dump`
   + `.sha256`). The script aborts before touching anything if the dump is empty.
2. The running api/web images are tagged `inventory-erp-{api,web}:rollback`.
3. Build from the checkout (default) or pull published images (`IMAGE_TAG=x.y.z scripts/upgrade.sh --pull` with
   `COMPOSE="docker compose -f docker-compose.yml -f docker-compose.prod.yml"`).
4. Recreate api + web; Flyway applies new `V{n}` migrations at startup.
5. Wait for `/api/v1/health/ready` (default 240 s). **If the new version never becomes ready the previous images are
   restored automatically** (`scripts/rollback.sh`); the database is left as is.
6. Smoke test: login, PIN login, open a shift, one sale, X-report.

Rollback after a bad release: `scripts/rollback.sh` (images only). Migrations are additive by policy, so the previous
image normally runs on the new schema. If a migration must be undone: `scripts/rollback.sh --restore-db <dump>` —
**destructive**: replaces the live database with the pre-upgrade dump and loses every write made since (asks for
confirmation; `ROLLBACK_CONFIRM=yes` for automation).

### 4a. Migrations V14 to V120 on an existing database

Merge everything first, then migrate once. `out-of-order` is off, so a database that took a higher version cannot accept a
lower one merged later. Reviewed by reading (Phase 6), not yet run:

- **Expand only.** New tables and nullable columns. Nothing dropped, renamed or retyped, and no new `NOT NULL` without a
  default, so the previous image keeps working on the new schema and `scripts/rollback.sh` (images only) stays valid.
- **Existing tables that gain columns:** `Activity`, `ApprovalStep`, `ApprovalWorkflow`, `BankStatementLine`, `Deal`,
  `InventoryLocation`, `ProductionOutput`, `PurchaseOrder`, `PurchaseRequest`. No POS table changes.
- **Short exclusive locks:** each `ADD COLUMN`, and V95 swapping the check on `CrmSavedFilter`. V62 adds a foreign key on
  `InventoryLocation`, which also locks `Branch` for a moment. Run it outside a shift.
- **V120** builds 14 indexes inside the Flyway transaction, blocking writes to each table while it builds. On a large
  copy, run them first with `CREATE INDEX CONCURRENTLY` under the same names: V120 uses `IF NOT EXISTS` and then skips them.
- **Two POS-table indexes are a manual step, on purpose.** Not in a migration because a plain build blocks tills and
  Flyway's default transactional lock can hang on `CONCURRENTLY`. Run them off-peak once volumes justify it:

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS "Order_org_partner_idx" ON "Order" ("organizationId", "partnerId");
CREATE INDEX CONCURRENTLY IF NOT EXISTS "Invoice_org_open_idx" ON "Invoice" ("organizationId") WHERE "amountResidual" > 0;
```

  They serve the customer portal, credit exposure and the receivables aging. Check for an `INVALID` index afterwards
  (`\d "Order"`) and drop and rebuild it if a build was interrupted.

### 4b. Separate migration step and backup role (finance readiness audit B4)

In production the API must never hold the schema owner's login. Three roles:

| Role | Used by | Rights |
|---|---|---|
| owner (`FLYWAY_USER`, e.g. `erp`) | the migrate step only | owns the schema |
| API (`DB_USER`, e.g. `erp_app`) | the API | read/write rows, owns nothing; row-level security applies (refused at start otherwise) |
| backup (`DB_BACKUP_USER`, e.g. `erp_backup`) | `pg_dump` and restore tests (`PGUSER`/`PGPASSWORD` in the API env) | `pg_read_all_data`, `BYPASSRLS` (pg_dump needs it), `CREATEDB`; cannot write live tables |

- **Migrate:** `java -jar app.jar --migrate-only` (or `APP_MIGRATE_ONLY=true`) runs the same Flyway migrations as the
  API (same `application.yml`: locations, placeholders, baseline, `afterMigrate`) in a minimal context and exits: 0 when
  the schema is current, 1 on failure. It needs `JDBC_DATABASE_URL`, `FLYWAY_USER`/`FLYWAY_PASSWORD`, and `DB_USER`/
  `DB_PASSWORD` (the API role is created and granted by `afterMigrate`). It forces Flyway on as a command-line
  argument, so `SPRING_FLYWAY_ENABLED=false` in a shared env file does not stop it (builds before this fix need
  `SPRING_FLYWAY_ENABLED=true` in `migrate.env`, which is read after `api.env`). Check its log for
  `Successfully applied` or `Schema ... is up to date`, not only the exit code.
  - The API role creates and owns the document-number sequences (`seq_<org>_<key>`) at run time. Since Wave D9
    `afterMigrate` grants only on sequences the owner may grant on, so an owner that is not a superuser needs no
    membership in the API role. On a build before that, such an owner needs `GRANT <API role> TO <owner>` once
    (as a superuser), or every start after the first document fails with "permission denied for sequence …".
- **API:** `SPRING_FLYWAY_ENABLED=false`, no `FLYWAY_USER`/`FLYWAY_PASSWORD`, `PGUSER`/`PGPASSWORD` = the backup role.
  An API started against an unmigrated schema stops at Hibernate validation, so a skipped migrate step fails safe.
- **Backup role:** `afterMigrate` creates it when `DB_BACKUP_USER`/`DB_BACKUP_PASSWORD` are set and the owner is a
  superuser (the Docker image). Otherwise create it once as a superuser:
  `CREATE ROLE erp_backup LOGIN PASSWORD '…' BYPASSRLS CREATEDB; GRANT pg_read_all_data TO erp_backup;`

**Compose:** `docker-compose.prod.yml` runs a one-shot `migrate` service; `api` waits for it to complete successfully.

**systemd (native install):** a oneshot unit holds the owner login in its own root-only environment file, and the API
unit requires it, so every API start migrates first:

```ini
# /etc/systemd/system/inventory-erp-migrate.service
[Unit]
Description=Inventory ERP database migrations
After=postgresql.service
[Service]
Type=oneshot
User=ierp
EnvironmentFile=/etc/inventory-erp/api.env
EnvironmentFile=/etc/inventory-erp/migrate.env      # FLYWAY_USER, FLYWAY_PASSWORD (mode 0600, root)
ExecStart=/opt/inventory-erp/jdk/bin/java -jar /opt/inventory-erp/app.jar --migrate-only

# /etc/systemd/system/inventory-erp-api.service, [Unit]: Requires= and After=inventory-erp-migrate.service
# /etc/inventory-erp/api.env: drop FLYWAY_USER/FLYWAY_PASSWORD; add SPRING_FLYWAY_ENABLED=false, PGUSER, PGPASSWORD
```

Switch-over: rehearse on a restored copy first; keep the old unit and `api.env` as a backup for rollback (restore them
and `systemctl daemon-reload`). After the switch, take a backup from the app and run a restore test to prove the
backup role works.

## 5. Cut-over from POS-CAFE (Nest) to Spring

1. Rehearse on a copy of the production database: start Spring against it — Flyway baselines at 2
   and applies V3+ (additive tables only).
2. Run the parity harness smoke scenarios against the copy; run a Z-report comparison for the
   last 7 business days (Nest vs Spring) — totals must match to the cent.
3. Production: announce downtime (~10 min), close all cash sessions, take a backup.
4. Stop the Nest API container, start the Spring API container on the same port with the same
   `.env` secrets (existing JWTs/refresh tokens/PIN hashes/MFA secrets stay valid).
5. Smoke test: login, PIN login, open session, one sale, KDS ticket, receipt print, X-report.
6. Rollback path: stop Spring, start Nest (schema unchanged except Spring-only V3 tables).
7. Android devices keep their device tokens (`PosDevice`) — no re-registration needed.

## 6. Backups (module `backup`)

- Scheduled full `pg_dump` (custom format) + uploads mirror + `.env` capture, AES-256-CBC/PBKDF2-600k encryption
  (openssl-compatible: `openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 -in x.enc -out x`), sha256
  sidecars, verified copies to secondary folders, cloud copies through `aws`/`az`/`rclone`/`scp`/`curl`, retention
  (keep-last / keep-by-age / grandfather-father-son, never below the 3 newest), healthchecks.io ping, email on failure.
  Schedule and settings: **Admin → Backups** (`/admin/backups/settings`), stored server-wide.
- Set `BACKUP_ENCRYPTION_PASSWORD` (kept out of the config backup) and at least one secondary destination
  (USB / NAS / cloud) — `/health/ready` reports `degraded` until both are in place.
- On a systemd (non-Docker) install set `BACKUP_ENV_FILE` to the unit's environment file (several: comma-separated).
  The nightly config backup captures it; without it the job fails with "no .env file found".
- **`PG_BIN` must point at PostgreSQL client tools of the same major version as the server** (16). Newer `pg_restore`
  (17+) emits `SET transaction_timeout`, which a 16 server rejects. The API image ships `postgresql16-client`.
- Every scheduled full backup is followed by a **restore test** into a throwaway database (row/table/migration counts
  compared with live, then dropped). Manual: `POST /api/v1/admin/backups/restore/test`.
- Restores always go into a **new** database (`POST /admin/backups/restore {scope:"database", backupFile,
  targetDatabase}`); switching the café to it is an operator step with the API stopped (`docs/legacy/backup-recovery.md`).
- Several API instances: the scheduled jobs take a ShedLock lock (`backup:<job>`), so only one instance backs up.
- Coverage of new data: `pg_dump` takes the whole database, so every table to V120 and the `reporting` schema are in the
  archive without a table list to maintain. The automatic restore test compares `public` tables only: the restore drill
  in `docs/VERIFY_CHECKLIST.md` checks `reporting` by hand.

## 7. Monitoring

- Scrape `GET /api/v1/metrics` (Prometheus text) with `Authorization: Bearer $METRICS_TOKEN` (required under the
  `prod` profile). Ready-made stack: `infra/monitoring/` — `prometheus.yml`, `alerts.yml` and the Grafana dashboard
  "AXEN ERP — API" (`docker compose -f docker-compose.yml -f infra/monitoring/docker-compose.monitoring.yml up -d`,
  Grafana on :3002).
- Metrics: Micrometer HTTP (`http_server_requests_seconds{uri,status}`), JVM, GC, Hikari, process CPU, plus
  `erp_stock_posting_jobs_pending` (pending or processing), `erp_stock_posting_jobs_failed`,
  `erp_inventory_integrity_open{kind}` (open `integrity_*` findings, all organisations, refreshed every minute),
  `erp_sync_dead_letters_open`, `erp_sync_push_ops_total{status}`,
  `erp_sync_lag_seconds_max` (devices active in the last 7 days), `erp_sync_devices_stale` (not heard from for 24 h),
  `erp_event_publications_incomplete`,
  `erp_pos_print_jobs_failed` (kitchen tickets failed or possibly not printed), `erp_pos_print_jobs_stuck` (queued
  for more than 10 minutes), `erp_pos_fiscal_failed`, `erp_pos_fiscal_stuck` (POS fiscal operations unanswered for
  more than an hour),
  `erp_backup_health` (0/1/2), `erp_backup_last_full_age_seconds`, `erp_job_failures_total{task}` (a scheduled job failed
  for one organization: replenishment scan, contract expiry, mobile money poll, alert scans, telematics sync) and
  `erp_provider_failures_total{provider}` (mobile money). These jobs carry on with the next organization, so their
  errors never reach the HTTP metrics.
- Alerts (`alerts.yml`): API down, 5xx > 2 %, checkout p95 > 1.5 s, Hikari pending, heap > 90 %, GC > 10 %,
  stock-posting backlog, failed stock-posting jobs, open inventory integrity findings (value kinds critical), open
  sync dead letters, stale or lagging sync devices, stuck outbox, failing scheduled job, failing external provider, backup
  critical / older than 36 h.
- `/api/v1/health/ready`: `critical.database` (503 when down) and `advisory.backup` (`degraded`, never 503).
- Logs: JSON to stdout under `prod`; ship with Loki/Promtail or the Docker logging driver. Search by `requestId`.

## 7a. Disaster-recovery drill (release gate)

`ADMIN_EMAIL=… ADMIN_PASSWORD=… node scripts/dr-drill.mjs` against a running stack: encrypted full backup through the API →
restore into a new scratch database → a second API container boots on it → trial balances of live and restored
system must be identical → scratch database dropped. Run it before every release and quarterly.

## 7c. Disaster recovery for offline sync (ADR-S083 C2)

Targets. These are owner-adjustable defaults:

| | HQ | Branch server (O7) |
|---|---|---|
| Backup | Continuous WAL archiving + point-in-time recovery | Nightly base backup + WAL |
| RPO | ≤ 5 minutes | ≤ 15 minutes |
| RTO | ≤ 4 hours | ≤ 4 hours |

Rules:

1. **The applied-op ledger (`SyncAppliedOp`) is not a backup.** Lost business records come back only from a database
   restore, never by re-creating them from the ledger.
2. **After any restore, keep devices and branches pointed at the restored server.** They re-push every op they have
   not seen acknowledged. Normal dedup decides apply or replay:
   - an op whose ledger row was lost with the restore is applied again, because its business rows were lost too
   - an op whose ledger row survived is replayed
3. **Run the post-restore reconciliation.** It runs by itself a few minutes after the API starts and nightly; to run it
   now: `POST /sync/reconciliation/run` (needs `organization:update`), then read `GET /sync/reconciliation/runs/{id}`.
   Administrators get an in-app alert when its findings change. Its checks: device and branch watermarks ahead of the
   ledger, stale `committed` ledger rows, unbalanced posted journals, AR/AP subledger vs control accounts, `StockItem`
   vs stock movements, open dead letters. What to do with each finding:
   - `watermarks`: the device acknowledged ops the restore lost; make sure it is online and syncing (it re-pushes them),
     then run again
   - `committedOps`: verify the business rows of each op; it is also an `OPERATION_INCOMPLETE` dead letter
     (or `PARTIAL_COMMIT`); once that dead letter is resolved or discarded with a note, the check stops reporting it
   - `unbalancedJournals`, `receivables`, `payables`: hand to accounting before the period is closed
   - `stock`: rebuild or count the listed cells (Inventory → reconciliation)

   Record what you found in the incident note.
4. **Revoke and re-register a device whose token was in a lost backup window**, if it can no longer pull. Ops it
   pushes after revocation are held as `DEVICE_REVOKED` dead letters; recover the genuine ones (see the runbook row
   "Device revoked or token expired with unsynced sales").

WAL archiving and PITR are infrastructure tasks for the hosting environment. They are not configured by the application.

## 7b. Performance

- Load suite: `tests/load/` (k6: checkout, tab edits, Z-report + trial balance, tables SSE fan-out);
  `tools/perf/checkout-smoke.mjs` without k6.
- Construction routes: `tools/perf/construction-load.mjs` (dispatch board, weighbridge, production runs, stock, reports;
  p95 < 300 ms). Start the API with `THROTTLE_ENABLED=false` or it measures 429s.
- JVM: heap = 75 % of the container memory (`MaxRAMPercentage`), `ExitOnOutOfMemoryError`; give the API container
  ≥ 2 GB. `DB_POOL_SIZE` (default 20) must stay below Postgres `max_connections` minus maintenance headroom.
- Discuss (ADR-S064): presence, typing and live messages travel over the in-process SSE fan-out of
  `/communication/stream`. Running more than one API instance needs sticky sessions for that path (for example
  nginx `ip_hash` or a cookie). Otherwise users on different instances see each other as offline and only get
  messages on the next poll (30 s). Department channels resync hourly (`DiscussDepartmentSyncJob`, ShedLock).
- Index review: enable `pg_stat_statements` (`shared_preload_libraries`) on the server, run the load suite, then
  `SELECT query, calls, mean_exec_time FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 20`.
- Commit durability: business transactions always commit synchronously. Two bookkeeping writes commit with
  `synchronous_commit = off` (no WAL flush wait): outbox ship/fail marks (a mark lost in a database crash only
  re-delivers the event — delivery is at-least-once anyway) and fire-and-forget audit rows (`AuditService.record`,
  login-type events; money paths use `recordInTx`). A database crash can lose at most the last ~0.6 s of these.
- Most of the checkout latency under load is COMMIT (WAL flush). On a server with a slow disk, put `pg_wal` on fast
  storage before anything else; `synchronous_commit = off` server-wide is NOT recommended (money rows).
- Measured results: see the table in `docs/releases/v1.0.0.md`.

## 8. Runbooks

| Symptom | Action |
|---|---|
| POS shows "offline" | `curl /api/v1/health`; check API container; offline queue replays automatically when back |
| Stock not deducted after sales | `/pos/posting-monitor` → jobs/exceptions; retry; check `stock-posting-drain` lock |
| Cannot close cash session | 409 `SYNC_DEAD_LETTERS_OPEN`: a money op of this shift was rejected by sync — resolve it in `/sync/dead-letters` (retry, recover, or discard with a note), or a supervisor with `pos:override` closes with `syncOverrideReason` (audited). Pending stock postings: posting monitor |
| Device revoked or token expired with unsynced sales | its pushes are held as `DEVICE_REVOKED` / `DEVICE_TOKEN_EXPIRED` dead letters, never applied automatically. Check each against paper receipts, then `POST /sync/dead-letters/{id}/recover` with a note, in device-sequence order. A sequence gap (ops that never arrived) needs `acknowledgeGap: true`. Every recovery is audited |
| Printer not printing | `pos.printerHost/Port` setting; `nc -vz host 9100`; reprint from receipts screen. Without that setting (server in the cloud) the till's own computer prints: set the receipt printer as its default printer, paper 80 mm. Chrome started with `--kiosk-printing` prints without the print window. The cash drawer opens through the printer driver ("open drawer before printing") |
| Login lockout | `POST /users/:id/unlock` (admin) |
| Disk full | prune old backups (`/admin/backups/cleanup`), check `var/uploads` |
| `/health/ready` says `degraded` | read `advisory.backup.error` — usually no encryption password, no second destination, or a stale/failed backup |
| Backup fails with `transaction_timeout` | `PG_BIN` points at newer client tools than the server — use the server's major version |
| Upgrade did not come up | `scripts/upgrade.sh` already rolled the images back; read `docker compose logs api`, fix, retry |
| Offline device sales missing | `/sync/dead-letters` (open items block shift close); device registry `/sync/devices` |
| Web till must sell through an outage | Register it once while online: Settings → Offline devices → "This browser" (needs `organization:update`); it must sync once before it can work offline (ADR-S083 O2) |
| Offline receipt shows `OFF-XXXX-000123` | Provisional number of a sale recorded offline; the POS sync badge shows the final invoice number once it posts |
| Back office shows "Offline: data as of …" | The server is unreachable; screens show what this browser saved (per user, 24 h–7 days by kind) and writes are refused with "Needs connection". It clears by itself within ~10 s of the server answering (ADR-S083 O3) |
| Offline stock work shows "Held for a supervisor" | The server kept the document but refused its posting (e.g. not enough stock at the source, or the user may not post receipts). Find it in Inventory → Offline stock discrepancies, then complete or reverse the document in the back office and resolve the exception in the Posting Monitor (ADR-S083 O4) |
| A transfer receipt says "Waiting for the dispatch to sync" | The receiving tablet synced before the sending one. It is applied automatically within ~2 minutes of the dispatch reaching the server (`SyncStockJob`); nothing to do unless it stays open |
| Posting Monitor shows an `integrity_*` exception, or period close refused: "open inventory integrity finding(s) on stock value" | The daily inventory integrity monitor (03:10 UTC, `InventoryIntegrityJob`) found a broken invariant. Open Inventory → `GET /inventory/reports/integrity` to see every row of the check (5,000 max). Nothing was corrected: investigate the rows (the read-only queries in `docs/audits/2026-11-22-inventory-data-checks.sql` help for history), fix through documents or an owner-approved repair, then resolve the exception; the next run re-raises it if the check still fails. Only `integrity_valuation_vs_subledger` / `integrity_valuation_vs_gl` / `integrity_valuation_vs_gl_by_product` hold the period close (`InventoryTieOutMonitor.INTEGRITY_VALUE_KINDS`) |
| Period close refused: "stock work recorded offline was refused…" | Open stock dead letters for the period. Correct or discard them in Settings → Offline devices → Rejected, then close (ADR-S083 O4) |
| A field order shows "Price differs — in review" | The server priced the order more than `sync.varianceTolerance.salesOrder` % (default 0.5) away from what the rep's tablet showed — usually a price change or a rule the tablet cannot see. The order is a draft: check it in Sales → Offline sales review, confirm or correct it, then resolve the item (ADR-S083 O5) |
| A field order is "On hold — Offline order cap exceeded" | The rep confirmed more from offline orders within the offline window than `sync.offlineOrderCap` allows. Release the order if it is fine, resolve the review item; raise the cap in Settings if reps legitimately sell more offline |
| A field payment is "Posted — part left on account" | An invoice the rep allocated to was paid or credited meanwhile. The full amount received is posted; the remainder sits unallocated on the customer's account. Allocate it from Customer Receipts and resolve the item; the Offline payments report shows it per rep and day |
| An Android till says "has not synced for more than N hours" and refuses sales | The offline window (`sync.offlineWindowHours`, default 72, or the device policy) has lapsed since its last pull, or its clock reads earlier than the last sync. Connect it and sync (More → Sync); fix the date and time if it was wound back. Queued sales are still pushed (ADR-S083 O6) |
| An Android till says "This device's token expired" | The token passed `sync.deviceTokenTtlDays` without a pull. Nothing on the till was deleted; its queued work is pushed and held as `DEVICE_TOKEN_EXPIRED` dead letters. Re-enroll the device, then recover the held ops under Sync dead letters |
| A dead letter with code `SEQ_REUSED` | A protocol-2 client sent a device sequence it had already used for another op (an old copy of its data, or a bug). Nothing was applied. Check the device's other op with that sequence; discard the duplicate unless it is a genuine, different sale — then re-enter it as a new sale |
| A branch server or inbox holds back the operations of one device | `GET /sync/branch/status` → `waiting` names the operation the main server cannot process yet. Solve its cause, or close it under Sync dead letters at the main server; the later ones then go on (ADR-S119) |
| A branch server's `pendingHqPosting` keeps growing | HQ unreachable or refusing the branch token: `GET /sync/branch/status` → `lastError`. Fix the WAN / URL; a 401 means the branch device was revoked at HQ — register a new branch device and update `ERP_SYNC_BRANCH_TOKEN`. Tills keep selling meanwhile; nothing is lost |
| A dead letter with code `ORIGIN_NOT_ALLOWED` | A branch server relayed an op that names no till of its own branch (a till moved to another branch, or a misconfigured branch). Nothing was applied; move the till back or re-enter the sale at the right branch |
| A branch till cannot close its shift: "rejected sync operation(s) involving money" | A money op of that shift was rejected at HQ. Resolve or discard its dead letter at HQ; the branch learns it within one relay cycle and the close goes through. At HQ, any open money rejection from that branch blocks closing that branch's shifts (ADR-S083 O7 deviation 5) |

### 8a. Inventory recovery runbook (hardening R5b, gate G4)

Nothing below corrects data by itself. Every fix goes through a document (reversal, adjustment, count, transfer) or
an owner-approved repair plan.

**Read the integrity report first.** `GET /api/v1/inventory/reports/integrity` (`inventory_valuation:read`;
`?locationId=` narrows the per-location checks) answers `{checkedAt, locationId, ok, rowLimit, checks[]}`. Each check
has `key`, `ok`, `skipped` (a check that cannot run, e.g. the GL tie-out while `inventory.glTieOut.enabled` is off),
the failure count and up to `rowLimit` (5,000) failing rows. Checks:

| key | Fails when | Usual cause, first step |
|---|---|---|
| `ledger_vs_quant` | Σ ledger quantity ≠ `StockItem.quantity` per cell | a write outside the engine; compare the cell's ledger with its quant, find the first divergent row |
| `quant_vs_lots` | Σ open lots ≠ quant of a lot-tracked cell | lot written outside the engine or a legacy import; count the cell per lot |
| `quant_vs_serials` / `serial_state` | in-stock serials exceed the quantity, or a serial's status / location disagrees with its last movement | reconcile with a per-serial count; never edit `InventorySerial` by hand |
| `valuation_vs_subledger` | Σ signed ledger value ≠ quantity × average per product (0.01 tolerance) | an AVCO residue of 1.00 or more, or a value written outside the engine; find the product's value-only rows |
| `valuation_vs_gl`, `valuation_vs_gl_by_product` | stock control accounts ≠ stock value (per product from the V613 cutover) | a manual journal on a stock account, or a posting that failed; read the account's journals for the period |
| `transit` | open transfer quantities ≠ the transit location | a transfer received or recalled outside the engine; open the transfers listed |
| `reservations` | reservations exceed on-hand + incoming (`over_reserved`) or point at a closed source | release or consume the stale reservation on the reservation screen |
| `offline_queue` | offline stock work waiting too long or held | see the offline section below |

The daily monitor (03:10 UTC, `InventoryIntegrityJob`) raises one Posting Monitor exception `integrity_<key>` per
failing check with the count and first rows. Only `integrity_valuation_vs_subledger`, `integrity_valuation_vs_gl`
and `integrity_valuation_vs_gl_by_product` hold the period close (`InventoryTieOutMonitor.INTEGRITY_VALUE_KINDS`).
Resolve the exception after the fix; the next run raises it again if the check still fails.

**Held postings (`offline_held_posting`).** A transfer dispatch, adjustment or receipt recorded on a device that the
server kept but could not post (for example not enough stock at the source, or the user may not post it). Inventory →
Offline stock discrepancies (`GET /sync/stock-discrepancies?kind=offline_held_posting`) lists them. Complete or reverse
the document in the back office, then resolve the exception in the Posting Monitor
(`POST /pos/posting-monitor/exceptions/{id}/resolve`). The ledger detail shows such movements with
`recordedOffline: true`.

**Other `offline_*` exceptions.** `offline_negative_stock`: an offline issue took a quant below zero (allowed by the
policy); count or receive the item, then resolve. `offline_awaiting_dispatch`: a receipt synced before its dispatch;
`SyncStockJob` applies it within about two minutes of the dispatch arriving, so act only if it stays open (find the
sending device and sync it). `offline_cap`: an offline sales order over the cap; release or cancel it in Sales.

**Data checks for history.** `docs/audits/2026-11-22-inventory-data-checks.sql` holds read-only queries that look for
damage written before the hardening (see the comment above each query). They contain no `UPDATE` / `DELETE`, but running them on a live database still needs the owner's approval
each time (load, and the results are business data). Any repair they suggest needs its own owner-approved plan.

### 8b. IPR rehearsals (R7)

Recovery and migration safety for the Inventory Production Readiness program. Scripted in Phase 0, rehearsed in
Phase 5 (gate G5) on a **restored copy** of the latest live backup, never on live. Details and the Phase 5 order:
`scripts/ipr/README.md`.

| Rehearsal | Tool | Passes when |
|---|---|---|
| Backup restore | `scripts/ipr/restore-copy.sh <dump> <port>` (throwaway `postgres:16`, checksum, row counts), then `scripts/dr-drill.mjs` (§7a) | restore exits 0; table and row counts are plausible against live; the DR drill's trial balances are identical |
| Data checks on the copy | `scripts/ipr/run-data-checks.sh <port> <sql>` (one `READ ONLY` transaction, results file) | every query runs; the results go to the owner per org |
| Migration apply and rollback | `scripts/ipr/rehearse-migration.sh <dump>` with `CANDIDATE_JAR` / `PREVIOUS_JAR` | the candidate migrates and starts; the previous jar starts on the new schema (migrations additive); `rollback.sh --restore-db` semantics on the copy bring back the old head and row counts, and the previous jar starts there |
| Failed stock-posting job | `scripts/ipr/rehearse-failed-job.md` (automated twin: `PosStockPostingRecoveryIT`) | API killed mid-drain, failing line, retry and abandon from the Posting Monitor: one issue row per posted line, no new integrity finding on the products involved. After a crash, draining resumes by itself once the dead process's `stock-posting-drain` ShedLock expires (up to 5 min). A "no recipe" job cannot be fixed by retry (the job keeps its recipe snapshot): abandon it and adjust |

The alerts these rehearsals exercise (`alerts.yml`): `StockPostingJobsFailed` (`erp_stock_posting_jobs_failed` > 0
for 15 min), `InventoryIntegrityFindingsOpen` (warning) and `InventoryIntegrityValueFindingsOpen` (critical,
`erp_inventory_integrity_open{kind=~"integrity_valuation_.*"}`), each after 1 h. The monitors' in-app alerts go to
every user holding the related permission. Integrity and Posting Monitor: `inventory_valuation:read` and
`pos:reports`. GL tie-out and ledger integrity: `report:accounting`.

### 8c. Inventory go-live checklist (IPR Phase 4, T33, gate G4)

Use this for every organisation that starts keeping stock, and again (the last two rows) before every release. Tick
each row in the organisation's go-live record with the value chosen and who signed it off. Settings are in Settings →
Inventory (`/settings`, key in brackets); defaults are those of `SettingRegistry`.

| # | Item | What to decide or check | Where | Sign-off |
|---|---|---|---|---|
| 1 | Costing method | AVCO, FIFO, STANDARD or SPECIFIC for new products (`inventory.defaultCostingMethod`, default AVCO) and per product. Changing it once a product has stock is a revaluation event: decide before the opening stock is loaded. STANDARD products need an approved and active standard cost before their first receipt | Settings; Inventory → Costing Policy | finance |
| 2 | Negative stock | `inventory.allowNegativeStock` (default **on**: sales never block). Off makes stock-outs follow the item stock policy (`block` refuses). Note: with it off, offline sales are still accepted and flagged (P15-1), and open P2 C-4 / X-4 become go-live blockers for the organisation (feature map) | Settings | operations + finance |
| 3 | Serial and expiry policies | `inventory.serialPolicy` (`capture_optional` default, or `required`), `inventory.expiredStockPolicy` (`allow` default, or `skip_expired`), `inventory.defaultPickingStrategy` (FEFO), and the per-product tracking flags (`inventory.defaultBatchTracking` / `defaultExpiryTracking` / `defaultSerialTracking` for new products). Set tracking flags before the first receipt: a product with stock should not change tracking (open P2 C-8) | Settings; product form | operations |
| 4 | Separation of duties | New organisations are created with the `stock_adjustment`, `stock_write_off` and `inventory_valuation` pairs **active** (P15-6, `docs/spec/kernel.md` S2). Existing organisations are unchanged: switching them on is an owner decision. With a pair on, the maker cannot clear their own document; make sure every location has at least two people holding the checker permissions | Settings → Approval controls → SoD rules | owner |
| 5 | Thresholds | `inventory.transitLossApprovalThreshold` (default 0: every transit loss with a value needs a reason, an approver and a PIN), `inventory.stockInApprovalNeeded` / `stockOutApprovalNeeded` (default on), the approval limits and workflows for stock-outs, waste and count submission, and the time limits `inventory.maxFutureEffectiveMinutes` (5) and `inventory.maxBackdateDays` (7) of ADR-S088 | Settings; Approval controls | owner + operations |
| 6 | Tolerances | `inventory.glTieOut.enabled` (on) and `inventory.glTieOut.tolerance` (default 1, base currency; set the go-live value, 0.01 is the release-gate value), the stock reconciliation tolerance (`GET /inventory/reports/reconciliation?tolerance=`) and the landed-cost re-approval tolerances (`costing.landedCost.reapprovalTolerancePct` / `Amount`) | Settings | finance |
| 7 | Opening stock | Load it with the **opening-stock import** (IPR R5, §8d: CSV upload, preview with the exact journal, approval bound to the preview token, one atomic batch per location). Only into locations with no ledger history. Never type opening stock as a count (owner decision D5: an `opening` count posts to retained earnings; to Opening Balance Equity in a migration, ADR-S108) or as direct stock-in | Opening-stock import (wave 3; screen and route land with it) | finance |
| 8 | First integrity run | After the opening import: Inventory → Reporting → **Integrity & Reconciliation** (`/inventory/integrity`). Every integrity check passing, GL tie-out within tolerance, the opening-import reconciliation equal (Σ ledger value = journal = valuation delta). Report-only checks are read and explained (`feature_risk` lists the open P2s, row 10) | `/inventory/integrity` | finance |
| 9 | Alert recipients | The daily monitors alert every active user holding the permission: integrity and Posting Monitor `inventory_valuation:read` and `pos:reports`, GL tie-out and ledger integrity `report:accounting`, approvals the approver roles. Name at least one person per permission in this organisation and confirm one test alert reached them (`alerts.yml` for Prometheus: `InventoryIntegrityFindingsOpen`, `InventoryIntegrityValueFindingsOpen`, `StockPostingJobsFailed`) | Roles and permissions; Grafana | operations |
| 10 | Feature-usage re-check (**mandatory release step**) | Before go-live **and before every release**: open the feature table on `/inventory/integrity` (or `GET /inventory/reports/feature-usage`) for every organisation. Every P2 listed under "Open P2s on features in use" is a go-live blocker for that organisation (R6, gate G6) until it is fixed or the owner accepts it in writing. The daily job raises `integrity_feature_risk` when an organisation starts using such a feature | `/inventory/integrity`; `docs/spec/inventory-feature-risk-map.md` | integrator + owner |
| 11 | Day-1 check | On day 1 after go-live: rows 8 and 10 again, and the Posting Monitor empty of `integrity_*` and `gl_tieout_variance` findings, or each one explained | `/inventory/integrity`; `/inventory/posting-monitor` | finance |

Every failing check on the page links to its Posting Monitor findings (`/inventory/posting-monitor?kind=integrity_<check>`).
The page is read-only; it never corrects data. Fixes go through documents or an owner-approved repair (§8a).

### 8d. Opening-stock import (IPR R5, ADR-S090)

The go-live step that loads opening stock into **empty** locations (no ledger row, no open count). Web: Inventory →
Configuration → *Opening stock import* (`/inventory/opening-stock`); API: `/api/v1/inventory/opening-stock/*`.

1. Set costing method, lot / expiry / serial flags, variants, cost prices and STANDARD costs first: any change after
   the preview makes the import 409 "Preview is stale — preview and approve again".
2. Check the account mapping `retained_earnings` (opening equity) and that today's fiscal period is open.
3. Download the CSV template (product, variant, location, quantity, unit_cost, lot, expiry, serials; quantities in the
   base unit; serials separated by `|`), fill it, upload it and **Preview** (`inventory_valuation:manage`). Fix every
   row error; check the journal (Dr stock / Cr opening equity) and the total.
4. **Approve and import** (`inventory_valuation:post`). Each batch (at most 2,000 rows of one location) posts on its
   own. A new company separates duties: whoever previewed the file first cannot import it; a second person opens the
   same file, previews it and imports it. For a formal approval step as well, configure an approval workflow for entity type `opening_stock_import` (the approval is bound
   to the preview token).
5. If the run is *partial* or *failed*, open it, read the batch error, fix the cause and **Retry** the batch (a stale
   batch shows its journal as it would post now; approve it again). The same file cannot be imported twice.
6. The run's **Reconciliation** must say *Reconciled* (stock ledger = journal = valuation change = previewed value).
   Then run the integrity report (`GET /inventory/reports/integrity`) and the GL tie-out
   (`GET /reports/inventory/gl-tieout`): both green before the first sale.

Wrong opening stock is corrected with a count or adjustment; there is no reversal of an import.
