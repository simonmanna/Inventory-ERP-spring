# Inventory: new production server, step by step

For the first real customers (retail, restaurant, wholesale, manufacturing) at a small size: up to about 2,000
products and a few hundred stock movements a day. The demo server stays a demo server: never copy its database,
its users or its secrets here.

Work through the steps in order and tick each one in the go-live record, with the date and the name of whoever did it.
Steps marked **owner** need a decision before the step can start.

## 1. Before you start (owner)

| Needed | Why |
|---|---|
| A server: 4 processor cores, 16 GB memory, 160 GB SSD, Ubuntu 24.04 | The API, PostgreSQL 16, nginx, a week of local backups and the log archive. 8 GB works without the dashboards (Superset) |
| A domain name pointing at it | A normal 90-day certificate. The tills need https to work offline |
| A second place for backups (cloud storage or another site) | A backup on the same machine is lost with the machine |
| An outgoing e-mail account (SMTP) | Invitations, backup failures, approvals |
| A licence key | Without one the installation is a 14-day trial and then turns read-only |
| Per company: currency, time zone, costing method, negative stock on or off, approvers, who receives alerts | Steps 6 and 8 |

## 2. Server and network

1. Create a personal login with a key for each operator. Turn off password login and root login over ssh.
2. Firewall: allow 22 (from your own addresses), 80 and 443. Nothing else. PostgreSQL and the API listen on
   `127.0.0.1` only.
3. Turn on automatic security updates and time synchronisation (`timedatectl` must say *synchronized: yes*; the tills
   compare their clock with the server).
4. Certificate: `certbot --nginx -d <name>`. Follow `docs/OPERATIONS.md` §2a, "With a domain name". Unlike the demo
   server, redirect http to https here: no old client uses the http address.
5. nginx must pass `X-Forwarded-For` and `X-Forwarded-Proto`, as in `infra/docker/nginx.conf`.

## 3. Secrets

Generate every value on the new server. Never reuse one from the demo server or from an example file.

```bash
openssl rand -base64 48     # JWT_ACCESS_SECRET, JWT_REFRESH_SECRET, JWT_POS_SECRET: three different values
openssl rand -base64 32     # APP_ENCRYPTION_KEY
openssl rand -hex 24        # METRICS_TOKEN, BACKUP_ENCRYPTION_PASSWORD and each database password
```

- Keep `APP_ENCRYPTION_KEY` and `BACKUP_ENCRYPTION_PASSWORD` in a password manager **outside** the server. Without the
  second one, the encrypted backups cannot be opened.
- Files with secrets: owner root, mode 0600.
- `SPRING_PROFILES_ACTIVE=prod` refuses to start with weak or default secrets.
- Set `APP_TIMEZONE` to the shop's zone, for example `Africa/Kampala`.

## 4. Database and application

Follow `docs/OPERATIONS.md` §4b. Three separate database logins: the owner (migrations only), the API (never owns a
table) and the backup login.

1. Install PostgreSQL 16, create the three roles and an **empty** database.
2. Run the migration step and read its log: `Successfully applied … migrations`.
3. Start the API with the `prod` profile. **Do not use the `seed` profile.** The command in `docs/OPERATIONS.md` §3
   starts `prod,seed`, which creates the demo company `DEMO` with sample staff and sample
   passwords.
   Give the API at least 1 GB of heap (`-Xmx1g` or more): with 700 MB it stopped at startup with `OutOfMemoryError`.
4. Set the safety limits on the API role (`docs/runbooks/sales-go-live.md` §1).
5. Build the web client with `VITE_API_URL=` (empty: same origin) and the `VITE_ENABLE_*` flags that match the API's
   `ENABLE_*` flags. Switch on only the modules the first companies use.
6. Check: `curl -fsS https://<name>/api/v1/health/ready`.
7. Check that no demo company exists: `SELECT code FROM "Organization";` must return no rows.

## 5. Create the real company, then close the sign-up route

`POST /api/v1/organizations/bootstrap` creates the first company. It is a setup step for the server itself: close it to
the internet **before** the domain goes live.

The web image's nginx (`infra/docker/nginx.conf`) already does this. On a server with its own nginx, add the same
rule to the site, above `location /api/`:

```nginx
location ~* ^/api/v1/organizations/bootstrap { return 404; }
```

From the server:

```bash
curl -fsS -X POST http://127.0.0.1:<api port>/api/v1/organizations/bootstrap -H 'Content-Type: application/json' \
  -d '{"organizationCode":"<CODE>","organizationName":"<name>","timezone":"Africa/Kampala","currencyCode":"UGX",
       "adminEmail":"<owner e-mail>","adminFirstName":"<first>","adminLastName":"<last>"}'
```

Without `adminPassword` the owner receives an invitation by e-mail and sets their own password. The company starts
with the chart of accounts, the posting rules, the fiscal year and the stock separation-of-duties rules switched on.
It holds no products, partners or sample staff.

Roles: the company gets the office role templates (sales, finance, operations) but **no till roles**. Create them under
Settings → Roles if it has a till, with the lists in `SeedRunner.java` (`CASHIER_PERMS`, `WAITER_PERMS`,
`SUPERVISOR_PERMS`, `KITCHEN_PERMS`) as the starting point, and give each till user their own PIN.

Then: turn on two-step login for the administrator, activate the licence (Settings → Licence), and check from another
machine that the sign-up address answers 404.

## 6. Company settings (owner + finance)

Work through `docs/OPERATIONS.md` §8c rows 1 to 6 for each company and write down the chosen values. Decide the
costing method and the batch, expiry and serial flags **before** any stock is loaded: changing them later is a
revaluation. Suggested starting points:

| Company type | Costing | Negative stock | Also set |
|---|---|---|---|
| Retail / liquor | AVCO | Off | Crate and carton units with their own barcodes; a PIN per cashier |
| Restaurant | AVCO | On (sales never wait for a late receipt) | Recipes name the variant; a daily look at the Posting Monitor |
| Wholesale | AVCO or FIFO | Off | Batch and expiry flags; a location per warehouse; goods-in-transit accounting |
| Manufacturing / quarry | STANDARD or AVCO | Off | Approved standard costs before the first receipt; a quality-hold location |

Roles: give each person the smallest role that fits, and limit branch staff to their own locations. With separation of
duties on, every location needs **two** people who can approve. The same holds for a stock count: the person who typed
the counts cannot submit them when they change stock. Only people who may see purchase costs get
`inventory_valuation:read`.

## 7. Backups and recovery

1. Admin → Backups: nightly full backup, encryption on, and the second place as a destination. `health/ready` says
   `degraded` until both are set.
2. Point-in-time recovery: `docs/runbooks/wal-pitr.md`. It limits the loss after a disk failure to about five minutes
   instead of a day. Copy the log archive off the server every hour.
3. **Prove it before go-live:** restore last night's copy *from the second place* on another machine and compare the
   trial balance and the stock value (`scripts/dr-drill.mjs`, `docs/OPERATIONS.md` §7a). Repeat every quarter.

## 8. Monitoring and alerts

1. Start the stack in `infra/monitoring/` (`docs/OPERATIONS.md` §7), bound to `127.0.0.1`.
2. Give Alertmanager a receiver that reaches a person. At least: API down, database down, backup older than 26 hours,
   certificate with less than 14 days left, disk over 80 %, `StockPostingJobsFailed`,
   `InventoryIntegrityFindingsOpen` and `InventoryIntegrityValueFindingsOpen`.
3. Add an outside check of `https://<name>/api/v1/health` from a service that does not run on this server.
4. Inside the app, name at least one person per company for each alert permission (§8c row 9).
5. Send one test alert of each kind and confirm that it arrived.

## 9. Opening stock and the first check (finance)

1. Enter products, units, variants and cost prices, then customers and suppliers.
2. Count the shelves. Load the count with Inventory → Configuration → **Opening stock import**
   (`docs/OPERATIONS.md` §8d). Never type opening stock as a count or as direct stock-in. **Two people:** a new company
   separates duties, so one person previews the file, and a second person with `inventory_valuation:post` opens the same
   file, previews it and imports it.
3. The run must say *Reconciled*.
4. Inventory → Reporting → **Integrity & Reconciliation**: every check green, and stock value equal to the stock
   accounts. Read the list of open risks on features in use. Each one is fixed or accepted in writing (§8c row 10).
5. Take a backup by hand. This is the point to return to if the first day goes wrong.

## 10. Trial with real staff (owner)

Half a day, in the shop, on the real devices. Use a separate trial company on this server, deactivated afterwards.

- Scan a bottle, a carton and an unknown barcode. Print a receipt and a kitchen ticket. Open the drawer.
- Receive a delivery, move stock to a second location, count one shelf, write off one breakage.
- Switch the network off during a sale and back on: one sale, one receipt, one stock movement.
- A cashier, a storekeeper and a supervisor each do their own work with their own login.

## 11. Go-live day and day 1

1. Freeze stock movements, load the final opening count (step 9), open the first shift.
2. After the first hour: the Posting Monitor is empty.
3. After closing: shift totals match the cash, and the integrity page is green.
4. The next morning: last night's backup is in the second place, the integrity run (03:10 UTC) raised nothing, and §8c
   rows 8, 10 and 11 are ticked.

## 12. If something goes wrong

| Problem | Do this |
|---|---|
| A new version misbehaves | Go back to the previous version (`scripts/rollback.sh`, or the previous jar and web files). Migrations only add, so the older version runs on the newer database. This change set adds no migration |
| A bad import or a mass mistake | Stop the API. Recover to the minute before into a **new** data directory (`docs/runbooks/wal-pitr.md` §3), compare, then switch |
| The server is lost | New server, steps 2 to 4, then restore from the second place |
| Stock and accounts disagree | Correct nothing by hand. Open the integrity page and follow `docs/OPERATIONS.md` §8a |
| Sales go through but stock does not move | Posting Monitor → failed jobs: fix the cause, then Retry |

Restoring a backup loses everything recorded since it was taken. Going back a version does not.
