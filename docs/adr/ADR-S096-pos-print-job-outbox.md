# ADR-S096 — POS print-job outbox: durable, routed, relay-delivered kitchen printing

- Status: **accepted** (owner, 2026-11-29: approved the restaurant readiness plan rev 3, W2, with considerations
  C1, C3 and C5). Deployment is a separate owner decision.
- Extension: post-parity. The Nest route contracts are kept. The web and Android behave as before until they adopt
  the new routes.
- Migration: V742 (`V742__pos_print_jobs.sql`). V741 was the highest number on any ref.
- Related:
  - audit `docs/audits/2026-11-29-pos-restaurant-readiness.md` (P1 #1, #2)
  - lifecycle `docs/spec/pos-restaurant-lifecycle.md`

## Context

Today a kitchen order ticket (KOT) is claimed and printed in one step:
- `PosReceiptsService.printKotDelta` marks the lines printed in a transaction, then sends ESC/POS straight to the
  single `pos.printerHost` printer.
- If the send fails, the call returns `ok:false` with no retry, and the claimed lines never reach the kitchen.
- If no printer is configured, the call reports `ok:true` and the ticket only reaches the server log.
- `KitchenStation.printerId` exists but nothing routes by it.
- A cloud-hosted API cannot reach a printer on the cafe's LAN.

## Decision

### 1. Print jobs are durable rows written with the claim
- **The claim writes the job.** Claiming KOT deltas inserts a `PosPrintJob` row in the **same transaction** as the
  claim.
- **`OrderItem.kotPrintedQty` now means "queued for the kitchen on paper"**, not "printed". The KDS claim
  (`kitchenPrintedQty`) is unchanged.
- **One job per routed printer.** The kitchen station decides the printer.
- **Idempotency.** The job id is the idempotency key for every later delivery attempt.

### 2. Lifecycle
`queued → printing (leased) → printed | queued (retry) | failed | uncertain`. A reprint creates a **copy** job and
supersedes the original.

| Status | Meaning | Next |
|---|---|---|
| `queued` | Waiting for its deliverer | `printing` |
| `printing` | Leased to one deliverer (`leaseOwner`, `leaseExpiresAt`) | `printed` (ack), `failed` (deliverer error), `uncertain` (lease expired) |
| `printed` | The deliverer confirmed it was sent to the device | Terminal |
| `failed` | The send failed `maxAttempts` (5) times; a failure with attempts left goes back to `queued` with a backoff `nextRetryAt` (10 s × attempt, max 300 s) | Manual retry (same job, back to `queued`), or reprint |
| `superseded` | An `uncertain` or `failed` job that a COPY job replaced | Terminal |
| `unrouted` | No printer resolves (no station printer and no legacy `pos.printerHost`) | Terminal; a warning in health |
| `uncertain` | The lease expired without an ack, so the ticket **may have printed** | Never re-sent automatically. A person confirms it printed, or reprints it as a COPY |

### 3. Lost acknowledgements (C1)
- **Server side.** A job is never re-sent automatically after its lease has expired. Lease expiry only produces
  `uncertain`.
- **Server worker.** The server's own worker retries only sends whose socket write is known to have failed (the job
  went back to `queued`). A server job whose lease expires mid-send (process crash) becomes `uncertain` too.
- **Relays.** Relays keep a local journal of the job ids they printed. A job they see again is acked without being
  printed.
- **Reprints.** A reprint is a new job with `copyOf` and `copyNumber`. The ticket prints `COPY n` and the short job
  id, needs `pos:override`, and is audited.
- **Delivery is not kitchen acceptance.** `printed` records delivery only. Acceptance and preparation stay on the
  KDS ticket.

### 4. Delivery is configured per printer, not per deployment
New table `PosPrinter`, scoped to the organisation and branch:

| Column | Content |
|---|---|
| name | Printer name |
| kind | `kitchen`, `bar` or `receipt` |
| connection | host:port, or a device name |
| `deliveryMode` | `server`: API worker, ESC/POS TCP<br>`relay`: an enrolled POS device or the desktop relay pulls jobs<br>`browser`: attended fallback, shown for printing |
| `relayDeviceId` | The device that may pull this printer's jobs; NULL = any active device of the printer's branch |
| enabled | Whether the printer is in use |
| lastSeenAt | Last time the printer was seen |

Routing order:
1. The line's station.
2. That station's `printerId`.
3. The legacy `pos.printerHost`, with `server` delivery.

With no `PosPrinter` rows the behaviour is today's (C5). A station with no printer and no legacy printer records
the job as `unrouted`. For compatibility the response stays `ok:true, backend:"console"` (old web and Android builds
treat anything else as an error), but it also carries `printStatus:"unrouted"` and the health route counts unrouted
jobs of the last 24 h as a warning. A printer row with `deliveryMode = browser` is reserved for the attended fallback;
its jobs stay `queued` until a person prints them (W2 web).

### 5. Relay API and authorisation (C3)
Routes:
- `GET /pos/print-jobs/relay?limit=` pulls and leases jobs (payload text plus `escposBase64`, and the printer's
  `connection`).
- `POST /pos/print-jobs/relay/{id}/ack` and `POST /pos/print-jobs/relay/{id}/fail` `{error}` report the outcome.
  An ack is idempotent and is accepted from the leaseholder even after the job turned `uncertain` (a late ack of a
  print that did happen).

Rules:
- **Credentials.** Relays authenticate with their **device token** (the existing `PosDevice` identity).
- **Per-request checks.** On every pull the job's organisation must be the device's, and the job's printer must
  either name this device as its relay, or name no relay and belong to the device's branch (a device bound to no
  branch only serves printers bound to no branch). Ack and fail are accepted only from the device holding the lease.
- **Branch scoping.** A device bound to a branch is refused jobs of any other branch. A printer's `relayDeviceId`
  must belong to the printer's branch (400 otherwise).
- **Revoked devices.** A revoked or expired device is refused (401), with the sync routes' messages. Its leased jobs
  are **not** returned to `queued`: the device may have printed them, so their leases run out and they become
  `uncertain` (C1 overrides the plan's "release to queued" wording).
- **Several relays.** Jobs are leased with `FOR UPDATE SKIP LOCKED`, so two relays never hold the same job.

### 6. Visibility
- **Order status.** `GET /pos/print-jobs?orderId=` gives the per-order print status.
- **Health.** `GET /pos/print-jobs/health` lists failed or uncertain jobs, plus queued jobs older than 60 s, by printer.
- **Actions.** `POST /pos/print-jobs/{id}/retry` (`pos:checkout`; failed only, back to `queued`, same job),
  `/confirm-printed` (`pos:checkout`; uncertain only) and `/reprint` `{reason}` (`pos:override`, audited; a COPY job).
- **Printers.** `GET /pos/printers` (`pos:read`); `POST`, `PATCH /{id}`, `DELETE /{id}` (`pos:override`).
- **Worker.** `PosPrintWorker` runs every 5 s under ShedLock: expired leases → `uncertain`, due server jobs sent.
- **Response field.** The fire-kitchen and KOT responses carry `printJobIds` and `printStatus`.

## Consequences

- **No lost tickets.** A ticket is never silently lost: every claimed delta has a job row in one of the states above.
- **Duplicates are labelled.** Duplicate physical tickets only come from an explicit, audited reprint, and they are
  marked COPY.
- **Backward compatibility.** Existing web and Android builds keep working. `print-kot` still returns `ok`,
  `backend` and `kotNumber`. `ok:false` now means "queued but not yet printed", and the job is visible and retryable.
- **Rollback.** No existing row is rewritten, so rolling back code is safe. Dropping the two tables loses only print
  history.
