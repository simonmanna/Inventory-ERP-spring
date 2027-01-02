# ADR-S116 — A shop's own server as the main server, with an online copy

- Status: direction approved by the owner (2 January 2027). This change holds the proof of the database copy and its
  tools. Nothing uses them yet.
- Related: ADR-S083 (sync protocol, branch relay), ADR-S093 (tenant-bound connections).

## Context

Tills already sell without a connection (ADR-S083). Purchases, accounting, reports and settings do not work without one,
because the online server is the only place that posts. The owner wants the whole business to run in the shop without a
connection, and people outside to see figures, sell, take orders and change prices.

## Decision

1. **One main server per company, and it may stand in the shop.** Only the main server posts stock and accounts. There
   are never two, so there is nothing to merge.
2. **The online server holds a copy** made by PostgreSQL logical replication. The program runs on it with
   `READ_ONLY_MODE=true`.
3. **An online inbox takes work from phones** while the shop cannot be reached: the relay of ADR-S083 O7, pointed at the
   shop. Later step.
4. Office work from outside goes through the tunnel to the shop, and is refused while the shop is not connected.

## Proof (2 January 2027, demo company only)

Two PostgreSQL 16 containers, a line between them that could be cut and slowed down, program version of `167b6d21`.

| Question | Result |
|---|---|
| Can all tables be copied? | Yes: 1,000 of 1,005, each with a primary key. Left out on purpose: `RefreshToken`, `LoginAttempt`, `CredentialThrottle`, `shedlock`, `flyway_schema_history`. Two unlogged tables hold live state only and cannot be copied |
| First copy | 4.5 minutes for 2,165 rows: the time goes into the number of tables |
| Line cut, 95 sales, main database killed, line back at 512 kbit/s | Caught up after 80 seconds; all 1,000 tables the same |
| Size | About 52 kB per sale on the line, 87 kB on the shop's disk while it waits. Calculated, not tested: 1,400 sales in a week are about 73 MB, 20 minutes at 512 kbit/s |
| Program update | Works with `copy.sh update`, see below |
| Document numbers after a take-over | Sequences are not replicated; `copy.sh numbers` carries them over |
| Program on the copy | Starts, signs in, answers with the same trial balance, accounts, customers, invoices and journals as the main server, and refuses a change with 403. But it wrote to 7 tables itself (see Open) |

The outage was minutes, not seven days; the amount of waiting data is what was tested. A test over real days on the
shop's own computer comes before any shop is moved.

## Updates

A database update also inserts and changes rows. If it ran on both sides and was replicated as well, the copy would stop
at the first row that exists already. `infra/shop/copy.sh update`:

1. waits until the copy is complete and compares it,
2. pauses the copy and updates both databases,
3. skips what the update itself changed on the main server,
4. compares again and fetches only the tables that differ (random ids, time of day).

So an update needs the connection and both programs stopped. An interrupted update is finished with `copy.sh repair`.

## Consequences

- The main server keeps everything the copy has not received. Its disk must be watched: a copy that is never connected
  again would fill it (`max_slot_wal_keep_size` sets a limit; past it the copy must be made new).
- The replication login needs `REPLICATION`, read access and `BYPASSRLS`: with row-level security the first copy would
  otherwise be empty without an error. The proof used the database owner.
- The copy is not a backup: a mistake is copied too. Backups stay as they are.
- While a shop is offline its new data exists only there. It needs a second disk.
- If the main server is lost, the last counter values are lost with it. A later step writes them to a copied table at
  short intervals, which also gives the "data as of" time; a take-over then continues above them with a margin.

## Open

- **The program must not write on the copy.** In read-only mode it still refreshes the document registries when it
  starts (`DocumentTypeDef`, `DocumentRelationType`, `DocumentLifecycle`, `TemplateDefinition`) and records a sign-in
  (`AuditLog`, `EventOutbox`, `User`). Nothing collided in the proof, but a new version started on the copy first could
  insert a row the main server inserts later, and the copying would stop. To be closed before the copy is used;
  `copy.sh repair` puts it right until then.
- "Data as of" on every page, alert when the copy falls behind, sign-in tables of the copy.
- One company out of a shared database: the publication has no row filter; a shop's server holds its own company only.
- Uploaded files are not in the database and need their own copy.
