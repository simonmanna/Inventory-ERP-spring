# ADR-S111 — Site measurements that become quotations

- Status: **accepted** (owner, 2026-12-25, with ten refinements and four clarifications). Step 1 of 3 is built: sheets,
  the paste box and the quotation. Step 2 is a separate Android app for field operators, step 3 notifications and reports
- Extension: no NestJS counterpart. New routes, new tables and additive fields only
- Builds on: [ADR-S066](ADR-S066-sell-by-size.md) (selling by size)
- Migration: **V887_2** ([registry](migration-registry.md))
- Contract: [`docs/spec/sales.md`](../spec/sales.md), section "Site measurements"

## Context

Field operators measure stairs, landings and skirting and send the sizes by chat message. Sales typed every row again,
worked out square metres and built the quotation. A real message had 49 rows in four groups. It showed what goes wrong:
21 rows had no number of pieces, one skirting row still had the width of the landing it was copied from (4.25 m² instead of
0.375 m²), and one row had its sides the other way round.

## Decision

1. **A sheet is a job, a version is what was measured.** `SalesMeasurementSheet` holds customer or prospect, site and
   people; `SalesMeasurementVersion` the groups and rows. Submitting freezes the version; database triggers refuse any
   change to it. A correction copies it to a new draft version, with a reason. A correction can be given up.
2. **Sizes stay as written.** Both sides are stored in their order together with the original text. Which side is the
   length is a separate answer (`runSide`), left open when the second side is the longer one.
3. **Guesses are answered before submitting.** A row without a stated number of pieces counts as 1 and is `inferred`. The
   server refuses to submit while a row is inferred or an unusual size is not accepted.
4. **Text that is not understood is shown**, never dropped.
5. **Skirting along steps is a proposal**: rows are picked, previewed and changed before they are added.
6. **Creator, technician and salesperson are three fields.** A technician sees the jobs assigned to them, and their own
   that nobody is assigned to; never prices or quotations.
7. **The status of a sheet and of its quotations are independent.** "Quoted" is read from the quotations.
8. **One line per group on the quotation**, a plain quantity in m² or m priced by the ordinary price rules.
   `ProductSizingService` alone decides whether a product can be billed that way. The size list prints on pages of its own
   after either quotation style, and can be switched off.
9. **Alternatives on purpose only.** A second live quotation for a sheet needs `alternative` and a name of its own.
   The sheet row is locked and the request is idempotent, so a double click gives one quotation.
10. **Measurements follow the customer and project.** A copy keeps them only for the same customer, site and opportunity;
    changing the customer or site of a draft takes them off after a confirmation.
11. **Nothing is overwritten.** Every change names the `revision` it started from; an old one is a 409. The client makes the
    id of a new sheet, so a repeated request finds the first result.

A sheet and a quotation make no stock movement and no ledger entry.

## Consequences

- Reviving a cancelled or rejected quotation with "Revise" can give a sheet two live quotations without a new name. The
  quotation shows the others; it is not refused.
- An answer about the running side given while quoting is stored with the quotation, not in the frozen version.
- `measurementOfflineDays` (14, 1–60) is stored now and used by the app of step 2.
