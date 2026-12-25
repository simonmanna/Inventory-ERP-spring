# ADR-S105 — One company time zone cuts every business day

- Status: **accepted for merge** (owner, 2026-12-20, with the request that the time zone can be configured: decision 9).
  The ten deviations below still wait for the owner's approval one by one
- Extends: [ADR-S070](ADR-S070-org-local-accounting-day.md), which did this for the ledger only
- Migration: **V864**
- Code: `kernel/common/BusinessZone.java`, `kernel/tenancy/TenantBindingDataSource.java`,
  `kernel/settings/TimeZoneLock.java`, `web/src/lib/dates.ts`

## Context

The system stores moments in UTC. A day, a week or a month only exists in a time zone, and five were in use:

| Where | Zone that cut the day |
|---|---|
| Ledger, periods, cash screens | the company's (`Organization.timezone`, ADR-S070) |
| Receipts, report days, most filters | the server's (`APP_TIMEZONE`) |
| SQL with `::date` or `CURRENT_DATE` | UTC |
| Web screens | the browser's, or UTC (`toISOString().slice(0, 10)`) |
| "Today" and "last month" in the dashboards | the dashboard server's, or the database server's |

So a sale at 00:30 on 1 July could be a July sale in the ledger and a June sale in the sales report. The hours at risk
are the first two or three after midnight, which is also when nobody looks at the figures.

A fixed number of hours is no answer either. Juba is UTC+2 today and was UTC+3 until 31 January 2021; Kampala and
Nairobi are UTC+3. Zones are therefore always named (`Africa/Juba`), and the zone database supplies the offset that was
in force on the day in question.

## Decision

1. **One zone per company.** `Organization.timezone` decides "today", the day of a moment, weeks, months, quarters and
   years in every report, filter, due date, receipt, document-number year and daily job. `APP_TIMEZONE`, the zone
   of the installation, is left with three uses: work that belongs to no company, the zone a new company starts with,
   and "today" in the dashboards (see 4).
2. **Storage does not change.** Moments stay in UTC. A date typed without a time stays at UTC midnight and is *that date*
   in every zone. The last second of a UTC day (`23:59:59.999`, the way a typed end date or a fiscal period is written)
   also keeps its date.
3. **One rule in Java and SQL.**

   | Need | Java (`BusinessZone`) | SQL (V864) |
   |---|---|---|
   | today | `today()` | `company_today()` |
   | day of a stored time | `day(at)` | `company_day(column)` |
   | first moment of a day | `start(day)`, `end(day)` | `company_day_start(day)` |
   | filter a column by dates | `from(at)`, `until(at)` | `company_between(column, from, until)` |

   Every database connection carries the zone of the company it works for (`app.time_zone`, set together with
   `app.org_id`), so a query cannot use another company's. `company_between` still uses an index on the column, and
   since V876 Postgres can estimate how many rows it keeps, so a report over a long period gets a plan that fits.
4. **Views** read many companies at once, so each row uses the zone of its own company (`bi.company_zones`). The time
   filter of the dashboards ("today", "last month") uses the zone of the installation, because one dashboard server
   serves every company.
5. **Overdue means after the due date.** A document, task or order is overdue from the day after its due date, counted in
   calendar days of the company. Several screens counted hours and showed it overdue on the due date itself.
6. **A period includes its last day.** `to` and `as of` without a time mean the whole company day.
7. **The web shows and reads the company's time**, whatever the device is set to: `companyClock()` for "now",
   `localDay()` for today, `date()`, `dateTime()` and `dateAs()` for a stored time, `companyInstant()` for a typed time.
   This includes chat, licence dates and the till's clock, so one moment reads the same on every screen.
8. **Changing the zone** takes effect at once, in every report; screens that are already open follow with their next token
   refresh. It is refused (409) while it would move a posted journal
   entry into or out of a closed or locked period, or across the books lock date, because figures that were already
   reported would change. Reopen the period first.
9. **The zone is a setting, not code** (owner's request, 2026-12-20). An administrator picks it under Settings → Company →
   Organization from every zone of the time-zone database, by city or by offset; the list shows each zone's current
   offset and time. The same picker is used for a branch. The zone of the installation is the setting `APP_TIMEZONE`.
   No report, screen or job has a zone written into it. The one fixed zone is Kampala in the Ugandan tax interface
   (EFRIS), because the tax authority stamps in its own time.

**Kept on purpose**

- The POS trading day starts at 06:00 company time (till reports, Z reports).
- Daily jobs that walk over all companies run by the server's clock; the day they work out is each company's own.
- "The last 30 days" in a few activity counts is elapsed time, not calendar days.
- Fiscal periods, tax settlements and payroll periods are stored as the company's wall time, as before.

## Moving a company to another zone

Switching a company from Kampala to Juba moves the sales, expenses and entries recorded between 00:00 and 01:00 Kampala
time to the day before. Nothing is rewritten; the stored moments are the same. Earlier records show their clock time one
hour earlier, also on a reprinted receipt. Steps:

1. Count what would move: rows between 21:00 and 22:00 UTC. Report the number per period.
2. Set the company's time zone (Settings). If the whole installation moves, set `APP_TIMEZONE` too and start the API and
   the dashboards again.
3. Compare the month's sales and the profit and loss before and after.

## Consequences

- Reports agree with the ledger and with each other for every hour of the day.
- Due dates from a payment term were stored at local midnight and read one day early in another zone. V864 rewrites them
  as plain dates; the date shown does not change.
- New code must use the functions above. `CompanyDayGuardTest` fails on `LocalDate.now()`, `CURRENT_DATE`, `column::date`
  and similar, and names the function to use. `company-day-guard.test.ts` does the same for the web: it refuses a day
  that is cut, and a stored time that is printed, on the clock of the device or of UTC.

**Limits**

- The Android app uses the phone's zone for its own lists. What it sends is a moment, and the server cuts the day.
- A branch can store a time zone, but no report uses it: a company has one calendar.
- West of UTC, a moment at exactly 00:00:00.000 UTC is read as a typed date and keeps that date. This concerns one
  millisecond a day, and no zone in Africa.

## Verification

| Test | What it proves |
|---|---|
| `CompanyDayFunctionsIT` | Java and SQL give the same day for 1,200 moments in 13 zones, among them old offsets, unknown names, clock changes and Juba before and after 2021 |
| `CompanyDayBoundariesIT` | The same eight moments around midnight fall on the same day, week, month, quarter and year in sales, ledger, purchasing, expenses and production, for companies in Juba, Kampala, UTC and New York. The expected dates are written by hand |
| `TimeZoneLockIT` | A zone change is refused while it would alter a closed period, and takes effect at once otherwise |
| `AccountingDayIT`, `AcctC4IT` | The ledger rules of ADR-S070 still hold |
| `dates.test.ts` | The web gives the company's day, and prints stored times in company time, on devices in five zones |
| `CompanyDayGuardTest`, `company-day-guard.test.ts` | No code cuts a day, and no screen prints a stored time, with UTC, the server's clock or the device's clock, except a short list with reasons |
| `session-zone.test.ts` | A browser that stays signed in follows the company to its new zone |
| `time-zones.test.ts` | The setting offers every zone of the world and shows the offset in force today |

**Comparison with the previous version.** Both versions answered the same 4,625 requests on two equal copies of a
database in use: every read route without a file answer (1,558), by month, week and day. No amount, quantity or status
code changed, except where deviations 3 and 4 say so. The same was done with the company moved from Kampala to Juba:
clock times and hours of the day moved by one hour, and records written between 00:00 and 01:00 moved to the day before;
no amount changed.

**Three devices.** All pages of the web app (739 addresses) were opened on a device in Auckland, one in Los Angeles and
one in Kampala, fed with the same answers. Text, inputs and chart labels were the same on all three, and no request
asked for another period.

**The suite at night.** Between 21:00 and 24:00 UTC the demo company, in Kampala, is already on the next day. The test
suite used to fail in those hours, so it was run there on purpose. Most failures were tests that took the server's day.
Two were faults: the CSV export of the sales register, sale lines, crushing output and delivery lines gave its range one
day early (the last day was missing), and the supplier list counted 24 hours for "overdue" where the ageing report
counts days. A search for the same mistake found the asset lists of deviation 5.

**Dashboards.** At 21:00 UTC on 19 December the dashboard server gave 19 December as the current day. With the zone set
to Kampala it gave 20 December, and with Juba 19 December. The database login of the dashboards gave the same days.

## Deviations from Nest (for the owner's approval)

| # | Nest | Now |
|---|---|---|
| 1 | Reports, receipts and filters used the server's zone or UTC | The company's zone |
| 2 | Overdue from the first hour of the due date in several lists | Overdue from the day after, in all lists, ageing reports, statements and tasks |
| 3 | A bare end date or as-of date in some filters left out most of its day | The whole day is included, also in the age of unbilled receipts |
| 4 | Document-number year, hours of the day in kitchen and table reports, and the weekday forecast by the server's zone | By the company's zone |
| 5 | The expiry report counted hours and showed a lot as expired on its expiry date; asset maintenance due today, and a warranty ending today, were no longer in the lists of what is coming | Calendar days: a lot is good through its expiry date, as at the till and in the alerts; a job or warranty is listed through its own day |
| 6 | A new company started in UTC | It starts in the installation's zone |
| 7 | The zone could change at any time | Refused while it would alter closed figures |
| 8 | Export stamp "Generated" in UTC | In company time, with the zone's name |
| 9 | The CRM forecast left out deals closing today | It includes them |
| 10 | Times typed on a screen meant the device's time | They mean the company's time |
