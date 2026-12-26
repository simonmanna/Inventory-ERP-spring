# QuickBooks migration (`qbmigration`)

New module, no NestJS counterpart. Decisions: [ADR-S110](../adr/ADR-S110-quickbooks-migration.md).

## Routes

All need `account:create`. Customers and vendors also need `partner:create`, items `product:create`.

| Route | Does |
|---|---|
| `POST /quickbooks/lists/check` | `{kind, rows}`, at most 500 rows: what is known about each row and what is proposed. Writes nothing |
| `POST /quickbooks/lists/runs` | `{fileNames}`: starts an import, answers `{id}`. Needs an `Idempotency-Key` |
| `POST /quickbooks/lists/runs/{id}/rows` | `{kind, rows}` with an `action` on each row: `create`, `match` (with `targetId`) or `skip`. All rows or none. Needs an `Idempotency-Key` |
| `GET /quickbooks/lists/runs` | The last 50 imports |

`kind` is `account`, `customer`, `vendor` or `item`.

## Rules

| QuickBooks | Here |
|---|---|
| Account | Keeps its number; without one, or when it is taken, `QB-0001`. The full name `Parent:Child` stays, no group accounts are made |
| Receivable and payable accounts | Matched to the ones here, never created |
| Non-posting accounts | Not imported |
| Customer, vendor | Partner `QBC-00001` / `QBV-00001`. One name in both lists stays two partners |
| Job `Customer:Job` | Its link points to the customer |
| Inventory part | Stockable product |
| Non-inventory part | Consumable product |
| Service, other charge | Service product |
| Assembly, group, discount, subtotal, tax, payment | Not imported; the page says why |
| Inactive record | Created inactive |

A product's code is its full QuickBooks name. A price that is a percentage or negative is left out, with a note.
A link whose record was deleted here does not count: the row can be imported again.

Not covered: balances, open invoices and bills, stock, transactions, classes, employees, payment terms, tax numbers.

Tests: `QuickbooksImportIT`, `web/src/features/quickbooks/*.test.ts`.
