# Performance & Goals demo (tenant DEMO)

Six closed months and the running month of a small organisation, made through the API like people would do it: targets are
prepared, handed down, approved, measured, evaluated and approved again (`docs/spec/performance.md`).

| Who | Role in the demo |
|---|---|
| Grace Okello | General manager. Prepares the company scorecard, approves those of the departments |
| Samuel Deng | Manager of the department Commercial, approves the scorecards of the team and its people |
| Ruth Akello | Leads the team Field Sales, prepares its scorecard and those of Alice and Brian |
| Alice Nakato | Improves from month to month |
| Brian Ochieng | Falls back from month to month, below target since the second one |
| Fatima Hassan, Daniel Tesfaye | Department Accounts: its manager, and a clerk whose rates and averages are typed in |

What to show with it:

- **Company** (`/performance`): overall results of one month, goals that need attention, overdue actions.
- **Trends** (`/performance/trends`): Alice is improving, Brian is declining and consistently under target, and why
  goals were missed.
- **Reports** (Performance Reports in the menu): target against actual, missed targets with their reasons, and so on.
- **What waits for whom**: last month Brian is still to be evaluated (Ruth) and Daniel's evaluation waits for Grace. This
  month Daniel's targets wait for Grace.

Company and department scorecards exist only for months in which the organisation has sales, with targets near the real
net sales and the real overdue debt. Everything else is typed in.

```bash
# back up the database first; run on the server
cd tools/demo-data/performance
PERF_ADMIN_PASSWORD='<admin password>' PERF_PASSWORD='<password for the new logins>' python3 seed.py --confirm DEMO --wait
```

| Variable | Default |
|---|---|
| `ERP_BASE` | `http://127.0.0.1:3001/api/v1` (only localhost is accepted) |
| `PERF_ORG` | `DEMO` |
| `PERF_ADMIN` | `admin@demo.test` |
| `PERF_ADMIN_PASSWORD` | none, required |
| `PERF_PASSWORD` | none, required: the password of the seven new logins `<first name>.perf@<domain of the admin>` |
| `PERF_MONTHS` | `6` closed months, 1 to 6 |

A finished month can be evaluated only after the hourly calculation (20 minutes past the hour) has ended it. `--wait`
waits for that. Without it the tool stops there, and a second run goes on. Running it again is safe: nothing is made twice.

What it changes in the organisation: three departments (`PMGT`, `PCOM`, `PACC`), seven employees with logins, four roles
("Performance demo …"), the team Field Sales, five KPIs (`PD-…`), the general manager in the settings if there is none,
and the approvers for departments (the role of the general manager) and the company (the admin who runs the tool), where
nobody has chosen them yet.
