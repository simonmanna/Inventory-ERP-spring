# ADR-S110: Moving a company from QuickBooks Desktop

Status: accepted for the lists (2026-12-24, the owner asked for the screen). The history in the ledger is still open.

## Context

New clients come from QuickBooks Desktop. The move has to be repeatable and to keep the full history in the ledger.
QuickBooks itself exports its lists as IIF files; it does not export transactions that way. Reading the transactions needs
a program on a Windows PC, and whether its answer is complete is being checked with `tools/qbd-reader/proof/`.

## Decision

1. **The lists come first and need no program.** Accounts, customers, vendors and items are read from IIF files, in the
   browser, on the page "Import from QuickBooks" (`/quickbooks-import`).
2. **A new module `qbmigration`** owns two tables: `QuickbooksImportRun`, and `QuickbooksLink`, which says which record here
   stands for which QuickBooks record. The records themselves are written by `AccountService`, `PartnerService` and
   `ProductService`, with their rules, events and audit.
3. **Every row has a decision of the user:** create, use an existing record, or leave out. An existing record is only
   proposed. The accounts of receivables and payables are always matched, because invoices and bills post to them.
4. **Parts of at most 500 rows, each complete or not at all.** The links make a second import do nothing twice, so an import
   that stopped goes on where it was.
5. **No amounts.** The files hold no reliable balances. These come with the history, or through ADR-S108.

## Consequences

- The later import of old transactions finds its accounts, customers and items through `QuickbooksLink`.
- A company here stands for one QuickBooks file. Two files into one company are not supported.
- A QuickBooks name is the key. A record renamed in QuickBooks between two exports counts as a new one.
- Tax numbers and bank account numbers are not read: for vendors they can be the number of a person.
