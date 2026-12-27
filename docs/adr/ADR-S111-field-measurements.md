# ADR-S111 — Site measurements that become quotations

- Status: **accepted** (owner, 2026-12-25, with ten refinements and four clarifications). All three steps are built:
  sheets, the paste box and the quotation; a separate Android app for field operators; questions, corrections and
  notifications
- Extension: no NestJS counterpart. New routes, new tables and additive fields only
- Builds on: [ADR-S066](ADR-S066-sell-by-size.md) (selling by size)
- Migrations: **V887_2**, **V887_3**, **V887_4**, **V887_7** ([registry](migration-registry.md))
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

### Step 2: the field app (`android/field`)

12. **An app of its own.** `com.inventoryerp.field` installs beside the POS app and holds no till code, prices or stock.
13. **The phone first.** Every row is saved on the phone when it is complete. A job goes to the server only when the
    operator sends it: the sheet, then the photos, then submit. A request is written down before it goes out; after a lost
    answer the app asks the server what became of it. A difference with the office stops the job: the operator takes the
    office's version or sends their own as a new job. Nothing is overwritten and nothing unsent is dropped.
14. **A phone is registered to one person.** The app makes an id and a secret; signing in with them creates `FieldDevice` and
    ties the session to it (`fieldDevice` in the access token). Such a session opens `/sales/measurements/**` and `/auth/me`
    only, whatever the person's role allows.
15. **Blocking works at the next call**, also at a token refresh, and only for that phone. The blocked phone locks itself. If
    it holds unsent jobs the office decides: *recover* (handed in once, looked through, made into new sheets) or *empty*. With
    nothing unsent it is emptied without asking.
16. **Offline for `measurementOfflineDays` at most**, counted in the server's time from the last answer to a signed-in call.
    The app warns three days before. Then it locks and deletes nothing; a connection opens it. Time is counted by the
    phone's running clock; after a restart its clock may not lie before a time already reached.
17. **Encrypted at rest.** One SQLCipher database holds jobs and session; photos are AES-GCM files, deleted once the server has
    them. Both keys come from a random secret wrapped by the Android Keystore. If that key is lost the app says so and
    offers to start again; it never opens an unencrypted store. HTTPS only, no backup, no photo in the gallery, no location.

### Step 3: questions, corrections, notifications

18. **A question opens a new version.** Sales sends a submitted sheet back with a question and, if it likes, the rows it is
    about, stored as they were. It is a correction like any other: the submitted version stays. The technician changes sizes,
    adds a photo or writes an answer; submitting with none of these is refused. Only sales can take a question back.
19. **The operator can correct a job already sent**, from the phone too, with a reason and a connection. The salesperson hears
    of it at once, because a quotation may be under way.
20. **Everyone hears of what others did, never of their own.** New job: the technician. Submitted, corrected or answered: the
    salesperson; if none is named, everyone who may quote, without the customer's name. Question and quotation: the
    technician, without price or number.
21. **The phone works its notices out itself** from the list it fetches (hourly, and whenever the app sends or is refreshed).
    They show the sheet number only. There is no push service, so a notice can be an hour late, more when Android saves power.
22. **Time to quote** runs from the first submission to the first quotation, whatever is corrected in between.

### After the first trial: less guessing for the office

23. **Thickness is asked for**: 20 mm, 30 mm or "Not sure". The app does not send a job without an answer; the server takes one
    without, because older apps do not ask. "Not sure" is shown to sales in amber.
24. **The stone comes from the products sold by the square metre**, or is written in words. The product (`stoneProductId`) is a
    hint: it fills in the product, and the thickness its variant, when sales makes the quotation, and sales can change both. A
    product that is gone leaves the words. Other words from a client that does not know the list drop the product.
25. **A customer can be chosen on site only with `sales:measurement:customers`.** The phone then keeps the name and phone number
    of the active customers (at most 5,000, those changed last) in its encrypted database, and drops them at the next
    connection when the right is taken away. The *Field Operator* template does not have it. It covers the customer of a new job
    only; site and opportunity stay with sales.
26. **What is missing leads to where it is put right**, skirting is offered on the group's card, labels fit the group, and the
    app is always light, with a contrast of 7 to 1 for its texts, because it is read in the sun.

## Consequences

- The server must be updated before the phones: an older server ignores thickness and the stone's product.

- An app of before step 3 shows a sheet that was sent back as an ordinary draft, without the question. Phones need the new app
  first.
- Taking the measurements off the only quotation of a sheet makes its time to quote run again.

- A phone that never connects again cannot be emptied from the office; the offline limit locks it.
- A session lasts seven days without a connection. After that the operator signs in again to send; measuring goes on.

- Reviving a cancelled or rejected quotation with "Revise" can give a sheet two live quotations without a new name. The
  quotation shows the others; it is not refused.
- An answer about the running side given while quoting is stored with the quotation, not in the frozen version.
- `measurementOfflineDays` (14, 1–60) is enforced by the app, not by the server.
