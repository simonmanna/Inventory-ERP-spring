# ADR-S120 — Moving one company to a server of its own

- Status: step 6 of the direction in ADR-S116. Built; no company has moved.
- Files: `infra/shop/move/` (`axen-move`, run on the shared server), `V887_18__company_move.sql`, `kernel/tenancy/CompanyMoved`.

## Decision

| Need | Choice | Why |
|---|---|---|
| Never two main servers for one company | A row in `CompanyMove`. The database refuses every program connection bound to that company (`company_here`, called where the connection gets its company) | One place covers every route, timer and listener, also those written later. People who sign in read that the company works on its own server |
| Only this company leaves the shared server | The rows are selected on the shared server, in one moment (one read-only transaction), and loaded into an empty database of the same version | A full copy that is cleaned afterwards would carry other companies' rows to the shop |
| A table nobody thought of | The tool stops. Tables with `organizationId` are taken by rule; the 23 without it are on a list | A new table cannot be left out without notice |
| Keys | The new server has its own sign-in and encryption keys. Everybody signs in again. The tool stops when the company has stored secrets made with the old key (second sign-in step, provider keys) | With the shared keys the shop could sign in to other companies |
| Proof | Every reference is checked before the load is committed; `compare` compares every table by count and content and prints the trial balance, stock and debts | Zero differences is the condition for opening |
| The licence | Not taken. It belongs to the computer | |

## Way back

Before the first sale on the new server: `axen-move unlock`. After it: `axen-move back` replaces this company's rows on
the shared server with those of its own server, in one transaction, and unlocks it. Five numbers are unique over all
companies (for example the event log). What the company added meanwhile gets new ones there, in the same order.

## Rehearsed on 2027-01-02, on a private copy with real data

| Case | Result |
|---|---|
| A company with books | 995 tables, 8,011 rows the same; trial balance, stock and debts equal; 1,907 references checked; about 20 seconds |
| Rows of other companies in the new database | none |
| Rows that differ between the two sides | the comparison stops and names the table (not tried with a changed amount in a journal line) |
| Stored secrets | the tool stops and names the table |
| Work on the new server, then back | 8,014 rows the same; the 985 tables of the other companies unchanged, also where both sides had used the same event numbers |
| A sale on the new server, then back | booked there with the next invoice number; after the way back the trial balance and every row are equal |
| Work still waiting (stock posting after a sale) | the lock and the way back stop and say so |
| The program on both sides, timers on | the shared server signs in the other companies and answers the moved one with 403 and the reason; its timers logged one refusal in 75 seconds |

Not rehearsed yet: the real day, with the computer of the shop.

## Consequences

- One more lookup of an almost empty table for every connection taken from the pool.
- The rows on the shared server stay as they were on the day of the move. Nothing deletes them.
- Timers that go through all companies skip or log the moved one; the lock also sets its status to `suspended`.
