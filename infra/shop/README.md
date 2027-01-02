# A shop's own server and its online copy

## The server

- `make-package.sh`: on our side, packs one version. `install.sh`: on the shop's computer.
- `program/`: what runs there. `axen-shop` is the command for everything; `disk.sh` writes and reads the second disk.

How to use it: `docs/runbooks/shop-server.md`. Why it is like this: `docs/adr/ADR-S117-shop-server-package.md`.

## The online copy

- `online/axen-online`: on the online server, one folder per shop. `axen-online inbox` adds the inbox for phones (ADR-S119). `online/copy-rights.sql`: what the program may do there.
- `tunnel.sh`, `infra/docker/Dockerfile.tunnel`: the encrypted line, the same image on both sides.
- `program/replica-publish.sql`: what the shop sends. `axen-shop connect` runs it, and every update again.
- `copy.sh`: compares a copy with the main server, takes over the document counters, and keeps both in step through an
  update. By hand only; the two commands above do not need it.

Why it is like this: `docs/adr/ADR-S118-online-copy.md`. The first proof: `docs/adr/ADR-S116-shop-server.md`.
