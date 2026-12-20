# Performance & Goals: deploy, set up, go live

For whoever installs the release that holds the module (ADR-S104, [specification](../spec/performance.md)) and for whoever
sets it up in a company afterwards. The release also makes the time zone of a company count everywhere (ADR-S105).

## 1. Before the deployment

1. **Migrations come in order.** The release ends at V868 (V864 time zone, V865 and V866 teams, approvals and scorecards,
   V868 evaluations). Flyway refuses a number below the highest one it has applied. A branch with a lower number that is not
   merged yet (V867, delivery and returns) must be in the release, or it needs a new number before its own deployment.
2. **Back up the database** and try the restore. The migrations add tables, functions, columns and wider checks. V864 also
   rebuilds twelve views of the BI schema. They change no amount.
3. **Choose the time zone.** `APP_TIMEZONE` is the zone of the installation, `Organization.timezone` the zone of a company.
   If a company moves to another zone, days that are already closed keep their figures; clock times on reprinted documents
   follow the new zone. [ADR-S105](../adr/ADR-S105-company-time-zone.md) lists the effects.
4. **Approval rules.** A rule that names nobody who can decide blocks its requests from this release on
   ([ADR-S061](../adr/ADR-S061-configurable-approval-rules.md), amendment of 2026-12-19). List such steps beforehand and
   repair them in Approvals → Workflows:

   ```sql
   SELECT o.code, w.name AS rule, w."entityType", s.name AS step, s."approverScope"
     FROM "ApprovalStep" s JOIN "ApprovalWorkflow" w ON w.id = s."workflowId"
     JOIN "Organization" o ON o.id = w."organizationId"
    WHERE w."isActive" AND cardinality(s."approverPermissions") = 0
      AND (s."approverScope" = 'department_manager'
           OR cardinality(s."approverUserIds") = 0 AND cardinality(s."approverRoleIds") = 0)
    ORDER BY 1, 2;
   ```

   A step for the manager of the department works as long as every department has one.

## 2. The deployment

1. Stop the application, migrate with the owner role, start the new release.
2. The module follows `ENABLE_HR`. `ENABLE_PERFORMANCE=false` leaves it out. The web build needs `VITE_ENABLE_HR=true`.
3. If Superset is used: start its container again with `TZ=<zone>` and run
   `ALTER ROLE superset_reader SET timezone = '<zone>';`.
4. Check:

   | Check | Expected |
   |---|---|
   | `GET /api/v1/health` | 200 |
   | `SELECT max(version::int) FROM flyway_schema_history` | 868 |
   | `SELECT o.code, z.zone, z.today FROM bi.company_zones z JOIN "Organization" o ON o.id = z."organizationId"` | zone and date of every company |
   | Menu of an administrator | Performance & Goals, HR → Teams |
   | Menu of everybody else | unchanged, until a role gets a permission |
   | Performance → Setup → Permissions | Administrator: everything. Every other role: nothing |
   | The job, 20 minutes past the hour | no line "performance figures failed" or "could not be measured" in the log |

## 3. Setting up a company

In this order. Each step needs the one before it.

1. **People** (HR → Employees): every employee who shall have goals needs a department and a line manager, and a login if
   they are to see them. Every department needs a manager.
2. **Teams** (HR → Teams): for any department. Sales teams from the CRM are there already.
3. **Permissions** (Performance → Setup → Permissions): at first administrators may do everything and nobody else anything.
   Give "Own goals" to everybody with goals and "Manage their own people" to those who prepare them. "See every scorecard"
   opens those of the whole company. For the reports also `report_library:read` (Staff → Roles), which only Administrator
   and Manager hold from the start. A change counts at once; the menu of somebody who is signed in follows when they reload
   the page. Somebody limited to branches keeps only what they own or manage, whatever their role may do.
4. **Approvers** (Performance → Setup → Who approves): for employees and teams it is the manager of the department, for
   departments and the company whoever has the permission "Approve everything", at first the administrators. They also stand
   in where a department has no manager. Choose the general manager and whoever decides above them as soon as it is known.
5. **Two pairs of eyes**: administrators may approve their own proposals at first. As soon as a second person can approve,
   untick "Approve their own proposals" for the role Administrator. Until then the history marks such decisions.
6. **Attendance** (HR → Attendance check list): HR compares the figures with their own count, then confirms the two rules
   (is a day without a record an absence, are shifts used). Attendance and lateness stay closed until then.
7. **KPIs, ratings, reasons, limits** (Performance → Setup): the automatic KPIs are there. Add typed-in ones, adjust the
   ratings.
8. **One pilot month** with one department before everybody starts.

## 4. Switching it off, going back

- Settings → Modules switches the module off for one company: screens, job and notifications stop, the data stays.
- **Before the first scorecard is submitted** the previous release can be started on the new database. One thing to know:
  it does not keep HR teams in step with the sales teams. The next change of a sales team after the upgrade does.
- **Afterwards** data is never removed to undo a release. A wrong figure is corrected at its source and refreshed. A closed
  scorecard is opened again with a reason, which keeps the earlier result.

## 5. Demonstration data

[`tools/demo-data/performance`](../../tools/demo-data/performance/README.md) fills a demonstration company with six closed
months through the API. It creates logins, so never run it on a company with real data.
