# AXEN ERP — Android (offline-first)

Native Kotlin POS terminal that works **fully offline** and syncs with the
AXEN ERP **Spring Boot** backend (`backend/`, module `com.inventoryerp.sync`)
when it reconnects. It runs standalone: its own encrypted database, its own
receipt printing, its own cash sessions.

Migrated unchanged from `POS-CAFE/apps/android` (which synced with the NestJS API).
The Spring API keeps the Nest wire contract, so the app only needed its defaults
and docs retargeted — same package (`com.poscafe.pos`), so it installs over the
old build. A device enrolled against the Nest server must be **re-enrolled**
against Spring (new server URL, device id and token).

Protocol: [`docs/legacy/sync-protocol.md`](../docs/legacy/sync-protocol.md) ·
contract: [`docs/CONTRACT.md`](../docs/CONTRACT.md) §10.
Setup on a real phone: [`docs/legacy/lan-deployment.md`](../docs/legacy/lan-deployment.md).

## App shell: sign-in, dashboard, POS (2026-11-23)

The app opens like a normal phone app, not straight into the till:

```
setup ──► login ──► dashboard (app grid) ──► Point of Sale: PIN ──► POS terminal
          │                     └──────────► Products, Inventory, CRM, Barcode, … (as the signed-in person)
          └─ no connection / standalone: staff PIN instead
```

- **Sign in** with the ERP account, as on the web: organization code, email, password, then the authenticator
  code when MFA is on (`POST /auth/login`, `/auth/mfa-login`). The session stays signed in across restarts until
  **Sign out** (tokens in the encrypted device prefs). At start-up, if the phone is online, one refresh checks that the
  account still stands; a refused refresh signs out. Offline the app keeps working with the saved session.
- **Offline / standalone**: the login screen offers *Use PIN instead*; the PIN user opens the dashboard.
- **Company guard**: on an enrolled device only accounts of the device's company are accepted (the organization it
  was enrolled into, else the synced staff list).
- **POS always asks for a PIN**: opening Point of Sale, Tables or Orders shows the PIN pad (the signed-in person is
  pre-selected). Leaving the till for the dashboard, **Lock**, or the org's idle timeout locks it again. The idle timeout
  locks the till only; the app session stays (owner decision: stay signed in).
- **Set up by signing in**: a fresh phone asks for the server URL and an administrator's account
  (`organization:update`); the app registers itself (`POST /sync/devices/register`), pulls, and signs that account out
  again, so a shared till never sits on an administrator's session. Staff then sign in themselves.
  *Device code* (manual id + token) and *Standalone* remain under "Other ways to set up".
- **CRM** reuses the account session when the same person is signed in (no second sign-in); the account owns the
  tokens so a rotated refresh token is never held twice.

### Barcode scanning and quick add

- Camera scanner: viewfinder, torch, beep + haptic, *Continuous* mode (stays open, shows "Added …" /
  "No product for …", with a second, lower tone for a code that was not found), and *Type code* for damaged labels.
- A label is read once each time it is shown (`CameraScanGate`): held in view it is not sold again; for a second
  piece of the same item take the phone away for a moment and show the label again, or change the quantity on the
  sale. With several labels in the picture the one nearest the window is taken (`ScanAim`). The camera looks for
  the kinds of code a shop uses (EAN, UPC, Code 128/39/93, ITF, Codabar, QR, Data Matrix), as the web till does.
- A code resolves offline as product barcode/SKU → variant barcode/SKU → multipack barcode (`BarcodeLookup`).
- An unknown code at the till offers **Add product** with the barcode pre-filled. The **New item** chip in the POS
  header opens the same quick-add form (needs `product:create` or `product:update`): retail creates a product
  (`product.upsert`), a cafe till a menu item (`menuItem.upsert`); both are local-first, sell at once offline and
  reach the server ahead of the sale that uses them. A barcode/SKU another product already carries is refused.
- The **Barcode** app looks up price, category and on-hand for any scanned code and can create a missing product.
- The Products editor has a scan button on its barcode field.

## Sync protocol 2 (ADR-S083 O6)

The app sends `X-Sync-Protocol: 2.0`. A rejected op is never re-sent under a new key: a retryable failure goes again
under the same opId (backoff, then **Retry** on the Sync screen); a definitive one is **Discarded** or **Resubmitted**
as a correction (manager PIN) that names it in `supersedesOpId`. The token rotates on every pull; an expired token
stops the pull without wiping anything (re-enroll). Past the org's offline window (default 72 h without a pull) the
till stops taking sales until it syncs; PIN lockout and the idle sign-out follow the org's offline policy.

## Server URL

Point the setup screen at the API base including `/api/v1`:

| Deployment | URL |
|---|---|
| Full stack (`docker compose up -d --build`, nginx) | `http://<host-ip>:8080/api/v1` |
| API only (`cd backend && ./gradlew bootRun`) | `http://<host-ip>:3001/api/v1` |
| Hosted VPS (TLS, private CA) | `https://169.58.5.88:8443/api/v1` |

Enroll in the web back office (Settings → Offline devices, `POST /sync/devices/register`);
copy the device id, the one-time token and the prefix into the tablet.

### Two addresses: in the shop and outside

A phone can keep a second address (More → Server address): the shop's own server and the one outside. Only one is used at
a time, and a person changes over with a manager PIN. The device, its token and every operation id stay the same, so the
servers see one and the same operation and never book it twice. The phone does not change over by itself:

- The change is refused while an operation waits on the phone, or while the shop's server still holds one of this phone
  (`relayState` `accepted_local` or `pending_hq`, until a pull says `relay.pendingHqPosting` 0). A refund sent outside before
  its sale has arrived from the shop would be refused there.
- The main server gives a new token with every pull. A shop server that is itself cut off may not know the newest one and
  answers 401; the phone then stays where it is, and nothing is lost.
- The place in the changes (`cursor`) belongs to the server that gave it: the first sync after the change is a full one.

## Build (no Android Studio needed)

Requires the Android SDK and a JDK 17+ to launch Gradle. The Gradle daemon itself runs
on JDK 25 (`gradle/gradle-daemon-jvm.properties`); Gradle provisions it if missing.

```bash
cd android
export JAVA_HOME="/c/Program Files/Java/jdk-25.0.5"   # or any JDK 17+
./gradlew :app:assembleDebug          # → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest      # pricing parity, cart maths, sync, PIN lockout (Robolectric)
./gradlew :app:lintDebug              # new lint issues fail; old ones live in app/lint-baseline.xml
```

### On-device tests (real phone, real server)

`androidTest` holds the Room `MigrationTest` and `e2e/PosDeviceE2ETest`, which
drives the installed app through its UI with UiAutomator: server change,
re-enrolment, cash sale (`-e table "'Table 1'"` for dine-in, else takeaway),
table-first floor, another cashier's shift, PIN lockout across a restart,
revocation. Server
details are instrumentation arguments; a test without them is skipped.

Run them with `am instrument`, **not** `connectedDebugAndroidTest` — Gradle
uninstalls the app afterwards, which deletes the till's data:

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.poscafe.pos.MigrationTest   com.poscafe.pos.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e class com.poscafe.pos.e2e.PosDeviceE2ETest#cashSale   -e cashierName "'Sarah Cashier'" -e cashierPin 1111 -e item Eclair   com.poscafe.pos.test/androidx.test.runner.AndroidJUnitRunner
```

Failure screenshots land in `/sdcard/Android/data/com.poscafe.pos/files/e2e/`.
On MIUI the system `uiautomator dump` never reports idle; the suite sets the
idle wait to 0 and launches the app through the shell for that reason.

### Release builds

To run the device E2E suite against the signed, minified release, build both
APKs with `-Ppos.testBuildType=release` (it adds `proguard-release-under-test.pro`,
which keeps the libraries the test APK shares with the app) and run
`am instrument` as above. Rebuild without the flag before shipping.

`assembleRelease` refuses to run unsigned. Signing comes from the environment or
`~/.gradle/gradle.properties`, never the repo:

```properties
POS_KEYSTORE_FILE=C:/keys/pos-release.jks
POS_KEYSTORE_PASSWORD=...
POS_KEY_ALIAS=pos
POS_KEY_PASSWORD=...
```

`versionCode` is the git commit count (override with `-Ppos.versionCode=N`),
`versionName` comes from `-Ppos.versionName=x.y.z`. CI
(`.github/workflows/android.yml`) runs tests + lint on every change under
`android/` and builds a signed APK for tags `android-vX.Y.Z` from the secrets
`POS_KEYSTORE_B64`, `POS_KEYSTORE_PASSWORD`, `POS_KEY_ALIAS`, `POS_KEY_PASSWORD`.
Keep the keystore backed up: a different key cannot update installed tills.

`local.properties` must point at your SDK (git-ignored):

```properties
sdk.dir=C:/Users/Simon/AppData/Local/Android/Sdk
```

Install it:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Toolchain: Gradle 9.9 · AGP 9.5 · Kotlin 2.4 · targetSdk 36 · minSdk 26 (versions in `build.gradle.kts`).

## Stack

| Concern | Choice |
|---|---|
| UI | Jetpack Compose (Material 3) |
| DI | Hilt |
| Local DB | Room over **SQLCipher** (key in Android Keystore) |
| Network | Retrofit + OkHttp + kotlinx.serialization |
| Background sync | WorkManager (periodic 15 min + on demand) |
| Offline login | bcrypt verified on-device against the synced `pinHash` |
| Printing | ESC/POS 48-col over TCP 9100 |

## How it works

1. **Enroll once.** A manager registers the device in the web back office
   (Settings → Offline devices) and gets a token shown *once*. Enter the server
   URL, device id, token and prefix on the tablet's setup screen; the first
   pull seeds the catalog.
2. **Sell offline.** In cafe/restaurant mode (`pos.mode` = `cafe`, the default)
   the Sell tab opens on the **table floor**, as on the web terminal: a dine-in
   order starts by picking a table, and the menu and cart only appear after
   that. Takeaway is an explicit button, never the default. Back, the table
   picker's **Floor** button, saving a tab and settling all return to the floor;
   a table's order stays on its tab. Retail mode has no tables.
   Only the cashier who opened the shift can charge on it: the server rejects
   any other cashier's sale ("This register is open under another cashier...")
   unless the org runs a shared drawer, a setting devices are never sent. So the
   till shows who owns the shift and refuses the charge up front; the other
   cashier closes that shift (More → Close session) and opens their own.
   Menu, cart and checkout run entirely from Room. Each sale
   gets a provisional number (`D1-000042`, printed with an OFFLINE marker) and
   is appended to the op queue.
3. **Sync.** `SyncWorker` pushes the queue (`POST /sync/push` — per-op
   idempotency, so a re-push never double-charges), then pulls catalog deltas.
   The response maps provisional → final invoice numbers.
4. **Failures stay visible.** Ops the server rejects are dead-lettered
   server-side and flagged locally on the Sync screen. Money is never silently
   dropped.

## Pricing parity — important

The device prices a cart offline and prints a receipt; the server re-prices the
same cart on sync. **They must agree.** Both sides assert the same golden file,
`app/src/test/resources/cart-vectors.json`:

- Android: `CartVectorParityTest` (Kotlin `CartEngine`)
- Spring: `backend/src/test/java/com/inventoryerp/invoicing/CartVectorParityTest.java`
  (real `TaxCalculationService` + the `PosInvoiceService` discount folding)

```bash
cd backend && ./gradlew test --tests "*CartVectorParityTest"
cd android && ./gradlew :app:testDebugUnitTest
```

After a deliberate server pricing change, update the expected totals so the
backend test passes, then make the Android test pass too.

Phase I6: `CartEngine` computes the total the way the server does — decimal
maths, tax rounded per line to the organisation currency's decimals (sent as
`currency.decimalPlaces` on every pull, stored as `DeviceConfig.taxScale`),
inclusive tax backed out as `amount − tax`, inclusivity taken from the tax row,
menu lines taxed by `MenuItem.taxId` (`ServerExactTotalsTest`). The sale sends
that total as `expectedTotal`, and the tender legs settle it exactly (cash
overpay becomes change; a non-cash overpay is refused on the device). If the
server still prices the sale differently (a stale catalog), the sale is **kept**
at the server's price: an overpay is trimmed off the cash, a shortfall stays on
account (`paymentMode=credit`), and the invoice is flagged
"Offline price difference …" with an audit row — the op no longer fails.

All prices on the wire are MAJOR units, `MenuItem.basePrice` included (the
server's checkout and the web terminal use it as the unit price as is; the seed
stores 7000 for a UGX 7,000 item). Builds before catalog-units v1 wrongly
treated basePrice as MINOR (÷100 on pull, ×100 on push) and sold menu items at
1/100 of their price. On upgrade, an enrolled device rescales its queued
`menuItem.upsert` ops once and does one full catalog re-pull
(`SyncRepository.ensureCatalogUnits`, `CATALOG_UNITS_VERSION`). Sales rung up
by an old build are not rewritten — that is what was charged; void them in the
back office if needed.

### Price lists and full packs (ADR-S113, ADR-S115)

`PriceEngine` prices retail lines like the web till and the server; all three pass the examples in
`contract-tests/sync-protocol/parity/till-prices.json` (`PriceEngineParityTest`). The pull scopes `priceLists` and `customerCredit`
are full sets; a server that does not know them is asked without. `TillPriceLists` says which lists a till offers and when a
manager has to approve one: the PIN is checked on the phone and the sale carries `tillApproval`, never the PIN. A product
marked "ask for the unit" opens piece, packet or carton; the answer only says how many are added. What only the server knows
(agreements, promotions, prices from the cost) it applies when the sale arrives, and it flags a difference.

### On the customer's account

With the right `pos:credit`, a whole bill can go on the customer's account, offline too: `sale.checkout` with `settleMode: credit`
and no tenders. The till refuses it on credit hold, without a limit, or above what was left at the last sync less what this
phone sold on account since (`TillCredit`). A sale that turns out to be over the limit at the server is kept there and waits under
Sync reviews. Reports show it as *On account*; it is in no drawer.

### Changing prices

Retail products → a product → **Change prices…** sends one `price.change` per price (ADR-S119, `PriceChanges`). It carries the
price the person saw; the server refuses it when somebody changed that price first. The tills of the phone keep the old price
until the server sends the new one. A change that a shop server or inbox took is shown as waiting, and the phone asks for the
answer with the same operation at each sync.

## Other currencies and cash in whole steps (ADR-S106)

A till can take dollars or pounds next to the company's currency and rounds its cash to the smallest coin, by the rules of
the server and the web till:

- `TillCurrencyEngine` (sums, exact decimals), `TillPayment` (a bill paid in several currencies: what is left, what goes
  back, what the sale sends), `PaymentDesk` (what this till may take right now). All three are pure Kotlin.
- The rates, drawers and the rounding come with the `settings` scope of every pull (`pos.tillCurrencies`, `pos.cashRounding`).
  Other currencies are taken only while the last sync is at most 24 hours old and in a shift opened with a drawer for them.
- `app/src/test/resources/till-currency-vectors.json` is one file for the server, the web and the phone. It is generated:
  change `tools/till-currency-vectors/generate.py`, never the file (`--check` says whether it is up to date).
- `contract-tests/sync-protocol/till-currency/`: `pull.json` is written by the backend test `PosTillCurrencyPhoneIT`,
  `android.json` by `TillCurrencyGoldenTest` with it; the backend test then replays `android.json`. After a wanted change run
  them in that order with `UPDATE_GOLDEN=1`, then the backend test once more without it.

## Networking

Plain HTTP is accepted only for local-network servers (private, loopback and
Tailscale IPs, `localhost`, `*.local`, `*.lan`, `*.internal`, `*.home.arpa`);
anything public must be `https://` (`ServerUrlPolicy`, checked at setup and on
every request so the device token never crosses the internet in clear).
Debug builds, and release builds made with `-Ppos.allowPublicCleartext=true`,
also accept public HTTP — a stopgap for a server not yet behind TLS.
`network_security_config.xml` still permits cleartext because it cannot express
IP ranges. The server URL is device config and can be changed at any time
without reinstalling (`DynamicHostInterceptor`).

### Hosted server TLS

The VPS's ports 80/443 belong to another site, so the POS stack is served over
TLS on `:8443` by its own nginx (`/opt/ierp/tls`, outside the source tree so
re-deploys never touch it). The certificate comes from a private CA:

- `/opt/ierp/tls/certs/ca.key` — CA key, never leaves the VPS. Back it up.
- The CA is name-constrained to `IP:169.58.5.88`; it cannot sign for anything else.
- `res/raw/ierp_vps_ca.pem` is that CA's certificate. `network_security_config.xml`
  trusts it **only** for `169.58.5.88`, and forbids cleartext to that address.
- Server cert expires **2029-01-27** (CA: 2036). Renew before then on the VPS by
  re-running the `openssl x509 -req … -days 825` step with the same CA, then
  `docker restart ierp-tls`; tills need no update. A new CA (or a domain with a
  public certificate) needs an app release with the new `ierp_vps_ca.pem`.

Browsers show a warning on `https://169.58.5.88:8443` because they don't know the
CA; staff use the web back office on `http://169.58.5.88:8093` until the server
has a domain name.

## Device security

- **Revocation.** When a device that has synced before gets a 401 on
  `/sync/*`, it deletes every staff row (PIN hashes), forgets its token and
  returns to setup. The rest of the database is cleared only if nothing is left
  to sync; otherwise unsynced sales stay encrypted and upload after re-enrolment.
- **PIN lockout** is stored on the device, so restarting the app does not reset
  it: after 3 wrong PINs each attempt waits 15 s, 30 s, 60 s, …; after 10 the
  account is locked until a manager resets that PIN in the back office (the
  new PIN hash arrives with the next sync). A plain sync or restart does not
  clear a lockout.
- **Key store loss.** If Android loses the Keystore key, the encrypted config
  and the database (whose key lived there) cannot be read; the app wipes both
  and returns to setup with a notice instead of crashing on every launch.
- **Re-enrolment** (More → Server address… → Re-enroll, manager PIN with
  `organization:update`) keeps every local row. The first pull of a new
  enrolment ignores the old server's cursor and is a full snapshot, which
  removes the previous server's staff (their PINs stop working) and catalog;
  rows referenced by unsynced ops are kept.
- **Shift references:** sales and cash ops name their shift by its local id.
  The server only maps that id within the batch that opened the shift, so ops
  pushed later are rewritten to the server id before their first push.
- **Schema upgrades** never wipe data: there is no destructive fallback, and
  `MigrationTest` upgrades a v2 database to the latest schema.
- **Rejected ops** stay on the Sync screen and block closing the shift. The
  server locks an op's idempotency key after any failure (Nest behaviour), so a
  plain resend only ever gets 409 "needs recovery". **Retry** therefore resends
  an op whose first rejection was definitive (400/403/404/422/424 — the server
  committed nothing) under a fresh key (`op_queue.wireOpId`); ops that failed
  with 5xx or 409 keep their key, as the server requires for possibly-committed
  work. Typical case: "A session is already open on register X" — close the
  other shift in the back office, then Retry all. If the server will never
  accept an op, **Discard…** with a manager PIN holding
  `pos:override` marks it `discarded`: it stops resending, leaves the shift
  totals, and the receipt shows "Discarded by <manager>". The server keeps its
  own dead-letter copy. Re-ring a sale if the money was taken.
- **Uninstalling deletes everything,** including unsynced sales: Android removes
  the Keystore key, so even a file backup cannot be decrypted. Use tills as
  dedicated devices (kiosk/MDM, or at least screen pinning) and keep them online.
- **Pushes right away.** Every newly queued op enqueues a sync job at once
  (`QueueWatcher`), so sales reach the back office within seconds instead of on
  the 15-minute periodic run; offline, the job waits for a network.
- **OEM force-dark** (MIUI "dark mode for all apps") is disabled for the app:
  Compose already draws its own dark theme, and the forced pass broke contrast.
- **Crash reports** are written to app storage and shown on the Sync screen,
  where staff can share them. Nothing is uploaded automatically.

## Cash & inventory sync

The till pulls the org's tender tiles, ledger accounts (pre-classified by
role), expense categories, stock locations and stock levels, and pushes ops
the server's shift and stock rules accept (see the protocol doc):

- **Shift**: open checks the float against the drawer ledger (extra float needs
  a funding account + reason); cash in/out picks its counterpart account;
  cash-outs need a manager PIN; close counts every shift-tracked wallet, asks
  for a reason on any difference and a manager PIN when the server will.
- **Terminal**: payment tiles come from the server; each tender carries its
  receiving account; cash change is sent as `amountTendered`.
- **Stock** (retail products): purchases, waste and adjustments sync as
  `stock.in` / `stock.out` with an approver; physical counts sync as a server
  spot count. On-hand shows the server figure plus unsynced local movements.
  A product with variants is shown, moved and counted per variant (`variantId`
  on the movement and the op). Local movements carry the op id; when a manager
  discards a rejected stock op, its local movements are removed.
- **Variants** (Phase I6): the `productVariants` pull scope fills
  `product_variants` (effective price, barcode, SKU; tombstones remove rows).
  Tapping a product with variants opens a picker; a variant barcode/SKU scan
  adds that variant. Sales send `variantId`, `taxId` and the product's sales
  unit as `uomId` (the server POS prices and sells in its own sales unit).
- **Refunds** (Phase I6): pick the quantity per line and one disposition —
  back to stock, waste or not returned. Lines go to the server as
  `lineNumber` (position in the sale). Mixed dispositions = refund again; a
  void needs an untouched sale. Only "back to stock" restocks the device.
- **Fire** sends the new lines of a table's order to the printer set up on the device. Without one nothing is sent and
  nothing is marked as sent: a kitchen screen gets the order when it is paid.
- **Kitchen voids** (Phase I6): taking a line off a tab after its KOT asks for
  a reason and a manager PIN (`pos:override` + `pos:void`) and queues
  `kitchen.void`; the server wastes the recipe / product once. "Clear" is
  refused while fired lines are on the tab.
- **Expenses**: from the drawer (a cash-out), from a safe/bank/wallet, or on
  credit (`expense.create`).

Managers holding the permission approve their own stock movements without a
PIN; everyone else needs a manager PIN, verified on-device and again on replay.
Menu-item stock stays device-local (the server tracks ingredients via recipes).

## Backup & restore

Sidebar → Device → **Backup & Restore** (managers: `organization:update`, or `admin` on a standalone
till). The live database key lives in the Keystore and dies with an uninstall, so a backup is
re-encrypted (`sqlcipher_export`) under a passphrase the owner sets, into one `.posbak` file that also
carries the receipt profile and sale counter; it restores on any phone. Save it anywhere via the
system file picker, or pick a folder (e.g. Google Drive) for an automatic daily backup that keeps the
newest 7 (`BackupWorker`). Restore shows what the file holds and how many unsynced changes would be
lost, replaces the database, and restarts the app. A synced till's device token is never in the
backup: an unenrolled phone restored from it must be enrolled again.

The drawer lists only what the signed-in staff member may open (`allowed` in `HomeSidebar.kt`):
synced staff by their server permissions, standalone staff by their `admin` / `cashier` role.

## POS report

Sidebar → POS → **POS Report** opens on **Sales records**: each receipt of the period with its
customer, time, amount and status (Paid, Pending sync, Sync failed, Part refund, Refunded, Voided),
searchable by receipt number, customer, cashier or item. A receipt opens to its lines, tax,
payments, refunds, cost and gross profit, and whether the back office has it. Total Sales, Total
Profit and Total Orders are compared with the period before (yesterday, last week, last month, or
the same number of days before a custom range). Under them three lines read **Sales**, **Refunds**
and **Net sales**, label and amount joined by dots as on a till slip, the same three lines as on the
Summary's sales card. The bell lists what needs a look: rejected or
unsynced receipts, refunds and voids, drawers closed short or over, and shifts left open from an
earlier day. The other tabs are the overview, items, item groups, shifts and cash flow.

Periods are today, this week, this month or a custom range, with filters by shift, cashier, payment
method, order type and item group, and CSV export. The bottom bar goes home, to the till (behind the
POS PIN) and, for staff who may change the organization, to settings. It reads the till's own
database, so it works offline and covers what this device sold. Line amounts are allocated from each
sale total, so items, groups and payment methods reconcile with net sales (`PosReport`, tested in
`PosReportTest`; the screen in `PosReportScreenTest`, which can save screenshots to
`$POS_SNAPSHOT_DIR`).

When a payment-method filter is on, a sale paid with two methods counts under each method with the
same share of its cost as of its amount. Before this, the whole cost landed under each method, so a
filtered profit could go wrong, even negative.

Refunds and voids count on the day they were given. Total Profit, the gross margin and the tax
collected are after refunds: a refund takes back its share of the sale's value and tax, and the cost
of goods put back on the shelf comes off the cost of goods, while wasted or unreturned goods stay a
cost. The profit a refund takes back lands in the hour and day it was given, so the profit trend
still adds up to Total Profit. Under a cashier, payment-method, order-type or item-group filter, a
refund counts when its sale matches the filter, whatever day that sale was made, so the filtered
figures add up to the whole till; a payment-method filter takes that method's share of the sale. A
shift filter counts the refunds given in that shift, as the shift's Z report does. The cash-flow tab's
cash refunds keep their own rule. Items and item groups show what was sold, before refunds.

## Summary

The dashboard's **Summary** tile, and the first entry in the POS sidebar, open a one-page summary of
the period. It has four cards:

- **Sales**: what customers paid and kept: sales less refunds and voids, tax included. It shows the
  change from the period before and a small trend line, then three lines, **Sales**, **Refunds** and
  **Net sales** (the same as under the POS report's totals), then receipts, the average sale and the
  tax in the amount.
- **Expenses**: the total, then the biggest categories as bars. A category typed in different cases
  counts once, and the smallest ones fold into *Other*.
- **Sales vs cost of goods**: one bar splits the sales without tax into the cost of goods and the
  gross profit, with the cost share and the margin.
- **Profit after expenses**: gross profit less expenses, in red when the expenses are bigger.

The filters are kept short: Today, This Week, This Month or Custom (quick picks such as last month,
or two dates), plus a cashier and a payment method. Both filters narrow sales and expenses alike.
Each figure is compared with the period before. The share icon exports the summary as CSV; a typed
category or name that starts like a spreadsheet formula (`=`, `+`, `-`, `@`) is written as text.

The Summary reads the same records through the same engine as the POS report and nets refunds the
same way (see the POS report above), so its net sales and gross profit are the POS report's Net sales
and Total Profit for the same period and filters.

Only expenses recorded on this till are included: expenses entered in the web ERP are not synced
down to the device, and the screen says so. Expenses the server refused and a manager discarded are
left out. The sums run off the main thread; if the till's records cannot be read, the screen says so
and offers *Try again*. The figures are in `PosSummary` (tested in `PosSummaryTest`), the periods in
`ReportWindow` (`SummaryLogicTest`), the loading in `SummaryViewModel` (`SummaryViewModelTest`, on an
in-memory database), and the screen is tested in `SummaryScreenTest` (phone, small phone, tablet,
large text, right-to-left, dark, empty and failed). It replaces the old Reports screen. That screen
also listed purchases, stock in and out, and waste; the web ERP still covers those.

**Whole shop.** Who is signed in with an account that holds `pos:reports` can switch from *This till* to *Whole shop*: the
figures of all tills, read from the server in use (`/pos/reports/sales-summary`, and `/pos/reports/profit-loss` with
`sales:cost:read`), and a *Whole shop today* card on the dashboard. They need a connection. When the server is a copy, "Data as of"
says how far it has come (`GET /server/mode`; an older server answers 404 and nothing is shown).

## Not built yet

- Bluetooth SPP printing (TCP 9100 works; the transport seam is in place)
- Branch stock transfers from the device (back office only)
