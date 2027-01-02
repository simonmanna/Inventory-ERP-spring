# ADR-S118 — The online copy in use

- Status: step 3 of the direction in ADR-S116. No shop uses it yet.
- Files: `infra/shop/online/` (online server), `axen-shop connect` (shop), `kernel/onlinecopy` (program).

## Decision

| Need | Choice | Why |
|---|---|---|
| The line | WireGuard in a container on both sides, opened by the shop. Only three ports pass: database and program towards online, files towards the shop's folder online | The shop needs no public address. Nothing on the computers themselves changes, and the database is never open to the shop network or the internet |
| The program must not write on the copy | Its database login can change only sign-ins and locks (`copy-rights.sql`). On a copied table a write of this login is ignored by a trigger: about 30 pages create their default rows on the first visit. A page that cannot do without such a row (12, in CRM and the sales settings) shows an error on the copy until it was opened once in the shop. In read-only mode the program also skips its start-up work, timers, audit rows and events | Rights in the database hold whatever the program tries. This closes the open point of ADR-S116 |
| "Data as of" | The main server writes the time into the copied table `ServerClock` once a minute; `GET /server/mode` reads it on the copy; a line above every page | It is right while the copy catches up too. The state of the connection would not be |
| Document counters | In the same table, when one changed | Sequences are not copied. When the shop is lost, a take-over continues above these numbers |
| An update of the shop | The copy is made new beside the old one, which goes on answering (`axen-online start`) | The recipe of ADR-S116 (`copy.sh update`) keeps both sides in step, but needs the connection during the update. A shop must be able to update, and to go back, without one. The price is sending the whole database once per update |
| One address for people outside | The online server asks the shop first and the copy when the shop does not answer within 3 seconds | Office work from outside works while the shop is connected. Otherwise figures can be read and changes are refused |
| Failed sign-ins | On a copy they are counted in `LoginAttempt`, not on the user | The user row belongs to the main server |

## New in the program

- `GET /api/v1/server/mode`, no sign-in: `{"readOnly": false, "dataAsOf": null}`.
- `V887_16__server_clock.sql`: table `ServerClock`. `ONLINE_COPY_CLOCK=true` switches the clock on; off by default.
- `/health/ready` on a copy: `advisory.copy`; metric `erp_copy_age_seconds`.
- On a copy setting up or removing the second sign-in step is refused. Before, it was let through (`/auth/mfa…`).
- On a copy two questions asked with POST are allowed: a link to a stored file and the quantity available to sell.

## Consequences

- When the answer changes from the shop to the copy or back, people sign in again: each side keeps its own sign-ins.
- The shop keeps what the copy has not received, at most 20 GB. Past that the copy is made new by itself.
- The online server holds the sign-in keys of the shop. Whoever controls it can sign in to the shop while the line is up.
- Every shop has its own containers, line, database and passwords online.

## Proven on 2027-01-02 (containers on one computer, demo data)

| Case | Result |
|---|---|
| First copy | 1,001 tables, 5 to 7 minutes; number of rows and contents equal on both sides |
| All 1,110 read routes without a path parameter, called on the copy | the same answers as in the shop, except the 12 above; nothing was written on the copy |
| A sale from outside while connected | booked in the shop, on the copy seconds later |
| Line cut | the first request after it takes 3 s, then the copy answers with the time of its data; sign-in works; a change is refused (403) |
| Sales in the shop during the cut, then the line back | the shop answers outside users again after 19 s; both sides equal |
| The shop has given up the copy's place in the log | `axen-online watch` makes a new copy by itself |
| The shop gets a new version | its version number reaches the online server also when it is as long as the old one (the line compares only sizes, so it is always sent); `axen-online start` waits until the line is back |
| Backups through the line | arrive encrypted, names too |

Not tested: a real line over the internet, a shop with years of data, real days without the line (ADR-S116 tested the
catching up with the amount of data of a week).
