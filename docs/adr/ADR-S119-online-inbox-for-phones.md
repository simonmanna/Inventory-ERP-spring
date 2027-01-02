# ADR-S119 — The online inbox for phones

- Status: step 4 of the direction in ADR-S116. The server part, built on the branch relay of ADR-S083 (O7). No inbox is running yet.
- Builds on: [ADR-S083](ADR-S083-offline-hybrid.md) (protocol, ledger, branch relay), [ADR-S115](ADR-S115-one-price-system.md) (where prices live)
- Migration: none
- Contract: [docs/spec/sync.md](../spec/sync.md), "Changing a price from a phone" and "The inbox"

## Context

The main server stands in the shop. A phone outside cannot reach it, so a server on the internet takes the phone's operations, keeps them and hands them
to the main server when there is a connection. ADR-S083 has such a server: the branch relay. It was made for the opposite case, a branch whose tills lose the
head office for hours. An inbox loses it for days or weeks, and the main server itself may come back from a backup.

## Decision

The inbox is a branch node (`erp.sync.mode=branch`), not a new program. Seven things in it change.

| Need | Rule |
|---|---|
| Order | An operation that is to be sent again keeps back the later ones of the same device and the same shift, and every one that names it or what it creates. Other devices go on. The main server holds the same rule within one push (`EARLIER_OPERATION_WAITING`, sent again by itself). When a person closes the operation at the main server, what waits behind it goes on |
| Main server restored from a backup | After every break, at the start and every 10 minutes, the inbox asks for the last 200 operations it had an answer for (`POST /sync/relay/known`). If one is missing, it asks for all, and sends the missing ones again with their own ids and numbers, before anything new. It also reads the master data again |
| First download | Scope by scope through the paged snapshot, each page checked. A break costs at most the scope being read. Later pulls go in five groups, each with its own time limit |
| Shift report | Cash from tabs, refunds and expenses is in it, and other currencies stand apart |
| Long lists | A pull that does not carry a whole list says so (`incomplete`). A snapshot is never cut. The inbox reads such a list whole every 10 minutes and keeps what the short answer left out |
| Long time without the main server | The inbox renews a phone that is in use by the same rule as the main server. Its own token has no end date |
| Prices | The price in `product.upsert` no longer replaces a newer one. New operation `price.change`, checked against the price the person saw |

### Why the operations themselves are asked for

A restored database does not know that it was restored: the copy has the same identity, and its highest sequence number is right again as soon as one new operation
arrived. Operations the ledger does not know are the thing that matters, so that is what is asked. Sending too much does no harm, because the ledger answers
an operation it knows with the old result.

### Why a phone's price change can be refused

Price changes are the one thing a phone outside and the office may both do to the same row. Last one wins would undo what the shop decided in the meantime, and
nobody would notice. So the operation carries the price that was on the screen. If it is another one by now, nothing is written, and the change waits under Sync
dead letters for a person.

The older `product.upsert` carries a price as well. A phone that corrects a name must not bring an old price back, so its price counts only when the phone is known to have had the present one. Otherwise
the other fields are saved and the price stays (rule in sync.md). It is not refused as a whole, because most such operations are not about the price.

## Consequences

- One operation the main server cannot process for a technical reason keeps its phone waiting until it succeeds or a person closes it. `GET /sync/branch/status` names it
  (`waiting`). Before, the later ones overtook it, and a payment could arrive before the order it was for.
- The token of a branch server no longer runs out after `sync.deviceTokenTtlDays`. It ends when it is revoked. An inbox that lost the shop for longer than that
  would otherwise be refused on its return, with everything it holds. The token stands in the server's settings, as the database password does.
- A phone nobody used for that time still runs out at the inbox, as at the main server.
- After a restore, a sale that is sent again gets a new document at the main server. An operation that names the lost document by the main server's id (not by the phone's own
  id of the sale) cannot find it, and goes to a person.
- What a phone reads at the inbox is as old as the last contact. Lists of limits and stock are estimates, as on any till without a connection.

## Where it runs

Beside the online copy (ADR-S118), as one more program with a database of its own: `axen-online inbox`. Phones keep one address. The gate sends
`/sync/pull`, `/sync/push` and `/sync/snapshot` to the inbox, and everything else (sign-in, registration, figures) to the shop, or to its copy while the shop
cannot be reached. The inbox reaches the shop through the same encrypted line.

What the inbox accepted and the shop does not have yet exists only on the online server: a phone does not send it again.

## Alternatives rejected

- **A queue of its own for prices.** They would need their own order, retry, review and audit. All that exists for operations.
- **A version number on each price.** Five tables and their triggers would change, and the phone would have to keep five kinds of number. The price itself is the version: what
  matters is whether the person decided on what was true.
- **A counter in the main server that shows a restore.** It needs a migration, and misses what was lost between its last change and the backup.
- **Global order, one waiting operation stops all.** One broken phone would stop the others.
- **No limits on lists in a pull.** One answer would grow with the company until it no longer arrives in time.

## Tests

`SyncPhoneInboxIT` (main server and inbox in one test: every row of the table), `SyncPriceChangeIT` (each kind of price, rights, refusals, history),
`SyncBranchRelayIT` (unchanged rules of O7), `SyncOrderTest`.

On 2027-01-02 also on containers, with demo data, a shop's server and the online side (ADR-S118) and a stand-in for the phone:

| Case | Result |
|---|---|
| Shop connected | sale and price change are in the shop at once (`hq_posted`) |
| Line cut | the phone still gets its data, sales and a price change are accepted and wait |
| The inbox is killed while they wait | nothing lost; it sends again when the lock of the killed run has ended (up to 10 minutes) |
| Line back | all handed over within 5 seconds of the line; every sale booked once, also when the phone sends it twice |
| Price changed from an old price | refused and kept for a person |
| Afterwards | the journal balances, 1,002 tables of shop and copy are equal |

Not tested: a real phone, a real line over the internet.
