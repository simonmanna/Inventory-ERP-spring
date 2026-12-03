# ADR-S102 — AI Operations: hybrid POS + vision intelligence (extends ADR-S077)

- Status: **accepted** (owner decisions 2026-12-01, after an external review of the target blueprint and of a read-only
  inventory of the code and the live database: "approve with amendments"). AI-0 is approved for implementation; each
  later phase starts only on the owner's go.
- Extends: [ADR-S077](ADR-S077-loss-prevention.md) (the loss-prevention foundation, kept as is). Related: ADR-S021
  (alerts), ADR-S065 (notification routing), ADR-S078/S079 (the deferred AI provider seam), ADR-S099 (service charge),
  ADR-S100 (tips).
- Extension: no NestJS counterpart. Migrations from **V810** (first built as V760–V765, renumbered on 2026-12-03 above the live head V797; V804–V809 are left to accounting Wave C).

## Context

`/ai-operations` joins alerts (S021) and loss prevention (S077). The owner was not satisfied: the page looked like a
real-time AI monitor, but on the live test server every event was a replayed demo (6–19 Nov), the one edge agent had
been silent since 20 Nov, all 51 cases were open, no detector model had shipped, and nothing in the backend called an
LLM. A read-only inventory (2026-11-30) found that most of the blueprint's proposed building blocks already exist under
other names, and listed the real gaps: POS coverage (Android line removals, discounts, reprints, splits, tips),
honesty of the overview, case workflow and notifications, real-time delivery, vision production readiness, and a
POS↔camera correlation layer.

## Decision

1. **Extend, never duplicate.** One ledger (`LpEvent`), one reconciliation framework (`LpWindow` → `LpReconRun` →
   `LpDiscrepancy`), one case system (`LpCase` + `LpCaseEvent`), one evidence store, one edge agent. The blueprint's
   `lp_edge_agent`, `lp_camera`, `lp_camera_zone`, `lp_case_activity` and `lp_case_assignment` are `LpAgent`,
   `LpCamera`, `LpZone` and `LpCaseEvent`. New tables follow the repository convention (quoted PascalCase,
   `"organizationId" TEXT`, V214 RLS, `lp_append_only()` where append-only).
2. **Wire format.** The tenant comes from the caller, never from the envelope; `source` + `sourceEventId` is the
   idempotency key; `ingestedAt` is the received time. Only `correlationId` and `causationId` (nullable) are added, in
   AI-4. Existing type names stay; only missing types are added.
3. **Three separate numbers, never multiplied.** Detection confidence (how sure a detector is that something
   happened), correlation score (how well observations match records), risk score (investigation priority). None of
   them is a probability of theft, and a visual observation alone never opens a case worded as theft.
4. **Deterministic rules decide reconciliation; ML detects; an LLM may only explain** (AI-6, deferred, read-only,
   per-organization opt-in, behind a provider interface).
5. **Honest overview (AI-0).** The dashboard reports where its figures come from. `GET /loss-prevention/dashboard`
   carries `freshness`: per ledger source (last 90 days) the last event, events received in 24 h, back-filled events,
   `kind` (`pos` for `erp-pos`, `edge` for `edge-agent`, else `external`), `status` (`live` ≤ 1 h, `recent` ≤ 24 h,
   `stale`, or `replay`) and `replay`; the active edge agents online and their last heartbeat; the last reconciliation
   run; and an overall `state` (`live`, `stale`, `replay_only`, `no_data`) with a plain message. A source is a
   **replay** when it is listed in `app.lossprevention.replay-sources` (`LP_REPLAY_SOURCES`, default
   `demo-pilot,krd-edge`, the sources of `tools/demo-data/loss-prevention`) or when at least 80 % of at least 20 events
   were stored more than 6 h after they happened. The overview's pill shows that state instead of "Live" whenever a
   request succeeds; the decorative "POS AI insight" ticks and detection brackets are removed.
6. **Permissions.** Kept: `lp:view`, `lp:investigate`, `lp:configure`, `lp:ingest`, `lp:evidence`. Added in AI-2:
   `lp:assign` (assign and reassign) and `lp:close` (close; reopen stays `lp:configure`), granted at migration to
   holders of `lp:investigate`. A user can be assigned a case only with `lp:investigate` and the case's branch in their
   data scope.
7. **Employee risk (AI-1)** is a rate per opportunity against fair peers (branch, role, hour band) with a minimum
   sample, every contribution linked to its records, approved exceptions excluded, and labelled an investigation
   priority. **Rule precision** counts adjudicated cases only (confirmed ÷ confirmed + false alarm); inconclusive and
   unreviewed are shown apart; threshold suggestions are never applied automatically.
8. **Correlation (AI-4)** runs in shadow mode first; engines read it only after replay regression shows unchanged
   findings and the owner approves. The regression is `POST /loss-prevention/correlation/replay` (V816,
   `LpReplayRun`): per camera day, engine findings vs recomputed vs stored correlations; verdict `pass` / `fail` /
   `no_data`. It records evidence and switches nothing. The service KPI is **POS-to-Service Compliance**, always shown with its
   observation coverage.
9. **Payment-method change and comps are excluded**: the POS has no such features, so no events are invented for them.
10. **Control.** No merge, deploy, production migration or out-of-scope change without the owner's authorisation;
    each phase ends with a review stop.

## Phases

| Phase | Content | Status |
|---|---|---|
| AI-0 | Freshness and honest overview; 5 pilot engine fixes; Android line removals and drawer kick; pilot runbook | built |
| AI-1 | Projection of reprints, splits, transfers, tips, staff sessions, discounts; new cashier rules; risk profile; rule performance | built |
| AI-2 | Acknowledge, SLA, loss/recovery, `lp:assign`/`lp:close`, notifications through alerts, LP SSE, workflow UI, Android inbox | built |
| AI-3 | Model registry, HTTP Range evidence (LPE2), ONVIF/NVR adapters, validated activities | built against simulated devices; pilot site + validated activities deferred |
| AI-4 | Correlation model and service (shadow first), POS-to-Service Compliance, replay regression | built (shadow mode; replay regression built 2026-12-03; engine switch-over awaits a passing replay on real camera data and owner approval) |
| AI-5 | Service times, queues, staffing, briefing | built (read-only routes, Operations tab) |
| AI-6 | Read-only assistant | built, off by default (provider choice still the owner's; deviations in spec) |

## Consequences

- The overview can no longer present a replay or a silent till as live monitoring.
- Later phases add tables (`LpRiskAssessment`, `LpRulePerformance`, `LpCorrelation`, `LpVisionModel`, …) without
  touching the existing ones' meaning.

## Alternatives rejected

- A second backend (NestJS) for intelligence: duplicates auth, tenancy and business rules.
- MQTT transport for the edge: HTTPS with the SQLite outbox already gives durable, deduplicated delivery.
- Renaming the event catalog to the blueprint's names: breaks the S077 contract for no gain.
