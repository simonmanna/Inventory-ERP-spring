# ADR-S098 — POS modes as capability profiles; courses on the shared core

- Status: **accepted** (owner, 2026-11-29: restaurant readiness plan rev 3, C4; "do all remaining waves").
- Extension: post-parity. No migration. Existing routes keep their contract; settings gain fields.
- Related: audit P2 (course firing, hold/recall, split, settle conflicts), ADR-S096 (print jobs).

## Context

`posMode` (cafe | retail | rental) picked a terminal shell, and the cafe shell behaved the same for a counter cafe and a
table-service restaurant: every save auto-sent station-pinned lines to the kitchen, courses existed in the data model
but were dropped by the tab save and ignored by the paper KOT.

## Decision

1. Modes `restaurant`, `takeaway`, `bar` are added. Each mode resolves to a **capability profile**; the organisation can
   override single capabilities (`pos` module config `capabilities`). Defaults keep today's behaviour for every
   existing mode; only `restaurant` turns `autoFireOnSave` off and `courses` / `splitBySeat` on.
2. **Code reads capabilities, never the mode name.** The resolver (`PosCapabilities`, web `capabilities.ts`) and the
   terminal router are the only places that map a mode; `PosModeGuardTest` scans backend and web sources.
3. The order, invoice, payment, cash-session, stock and GL paths are untouched; capability checks sit at the auto-send
   decision and in UI composition.
4. Courses: auto-send respects `autoFireOnSave` / `courses`; fire-kitchen with a course limits both the KDS tickets and
   the paper KOT to that course; the tab save keeps `course`.
5. Settle conflicts the server words as "the saved order changed" / "the price changed" reload the order and close the
   payment. A bare 409 (payment in progress) is **not** treated as stale: reloading mints a new idempotency key and could
   charge twice.

## Consequences

- Restaurants send each course; cafes are unchanged. A restaurant whose waiters forget to send sees the unsent courses
  as buttons on the order panel.
- Service charge and tips are not part of this ADR (GL mapping is an owner decision). Split by seat needs a seat on
  order lines and is not built; the capability exists so the UI can adopt it later.
- Rollback: set the mode back to cafe; nothing is stored beyond the settings JSON.

## Tests

`PosRestaurantWorkflowIT` (profiles + overrides + validation, cafe auto-send unchanged, restaurant holds and fires by
course incl. paper KOT, auto-fire with courses, tab keeps course), `PosModeGuardTest`, web `capabilities.test.ts`.
