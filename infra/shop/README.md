# A shop's own server and its online copy

## The server

- `make-package.sh`: on our side, packs one version. `install.sh`: on the shop's computer.
- `program/`: what runs there. `axen-shop` is the command for everything; `disk.sh` writes and reads the second disk.

How to use it: `docs/runbooks/shop-server.md`. Why it is like this: `docs/adr/ADR-S117-shop-server-package.md`.

## The online copy

Design and proof: `docs/adr/ADR-S116-shop-server.md`. Tools only; no installation uses them yet.

- `replica-publish.sql`: on the main server, what the copy receives. Needs `wal_level = logical`.
- `copy.sh`: compare, update, repair, take over the document counters. `copy.sh` without a word prints the help.

Setting up a copy: the roles and `pg_dump --schema-only` of the main database into the empty copy, the rows of
`flyway_schema_history`, `replica-publish.sql` on the main server, then on the copy
`CREATE SUBSCRIPTION erp_copy CONNECTION '... application_name=erp_copy' PUBLICATION erp_copy`.
