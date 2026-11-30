# ADR-S097 — POS live updates: NOTIFY signals across replicas, one-time stream tickets

- Status: **accepted** (owner, 2026-11-29: approved the restaurant readiness plan rev 3 and asked for every remaining
  wave). Deployment is a separate owner decision.
- Extension: post-parity. Existing stream routes keep their contract; two routes are added.
- Migration: V743 (`V743__pos_stream_tickets.sql`). V742 was the highest number on any ref.
- Related: audit `docs/audits/2026-11-29-pos-restaurant-readiness.md` (P1 #3), ADR-S096 (print jobs).

## Context

- `PosSseHub` (tables stream) is in memory. It is triggered by outbox handlers, and the outbox worker runs on one
  replica, so terminals connected to any other replica never get pushed updates.
- The KDS stream polls the database every second per client: correct across replicas, but costly, and the waiter
  terminal has no "ready" signal at all.
- `EventSource` cannot send headers, so the web puts its 15-minute access token (and POS token) in the stream URL,
  where proxies and history keep it. The URL never changes on reconnect, so after expiry the stream silently fails and
  the screens fall back to 10–15 s polling.

## Decision

1. **Signal, not state.** `PosRealtime.signal(org, branch, kind, id, extra)` runs `pg_notify('pos_realtime', json)`.
   The JSON is a signal (`kind`, `id`, `branchId`, `at`, a few display fields such as `status`, `label`), capped at
   7 kB. Clients refetch the record; the database stays the source of truth and a lost signal costs latency only.
2. **Transactional.** A signal sent inside a transaction is delivered on commit and dropped on rollback (Postgres
   semantics). KDS changes signal inside their write transaction; order and table changes signal from the outbox
   handler (already after commit).
3. **Fan-out per replica.** Each replica holds one dedicated JDBC connection outside the pool that `LISTEN`s, and
   hands every notification to local handlers (the tables snapshot hub) and to the clients of
   `GET /pos/events/stream`, filtered by organisation and, when asked, by branch. After the listener reconnects,
   clients and local handlers get `resync` (signals sent during the gap are lost). The connection keeps the pool's
   driver properties, uses TCP keepalive and a socket timeout, and is probed every 30 s; while it is down, clients are
   told `listening: false` and poll at the fast rate.
4. **One-time stream tickets.** `POST /pos/stream-ticket` returns a random 256-bit ticket valid for 60 s and one use;
   only the SHA-256 is stored (`PosStreamTicket`). On the SSE paths `?ticket=` authenticates as the issuing identity
   (cashier included, re-checked for revocation). A ticket opens nothing but an event stream. `?access_token=` stays
   accepted on the three old stream paths for older clients (C5), never on `/pos/events/stream`. Tickets and the
   events stream need `pos:read` or `pos:kds`; a user without either keeps the legacy tables stream.
5. **Clients reconnect themselves.** The web never lets `EventSource` retry a used ticket URL: on error it closes,
   backs off 1–30 s, fetches a new ticket and resyncs. Polling stays as the fallback, slower while connected.

## Consequences

- Multi-replica deployments get pushed updates on every replica; single-instance behaviour is unchanged.
- One extra Postgres connection per replica. `LISTEN` does not work through a transaction-mode pooler; the listener
  connects directly with the pool's URL and credentials.
- A failing `pg_notify` (payload or queue limits) inside a transaction would abort it; the payload cap makes this a
  queue-full condition only (8 GB of unread notifications).
- Branch filtering is client-chosen; data is still permission-checked on every refetch.
- Rollback: drop the client hooks; the table is unused without the routes. Nothing else depends on V743.

## Tests

`PosRealtimeIT`: ticket required / one-time / expired / not a bearer elsewhere / legacy token still works; a NOTIFY
from "another replica" reaches stream clients; a rolled-back signal is never delivered; branch filter; tenant
isolation; kitchen create → ready signals with a label. Web: `features/pos/__tests__/realtime.test.ts`.
