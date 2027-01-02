# ADR-S117 — The shop server package

- Status: step 2 of the direction in ADR-S116. Built and tested on a test installation (2 January 2027); no shop uses it.
- Files: `infra/shop/`. How to use it: `docs/runbooks/shop-server.md`.

## Decision

One computer with Linux and Docker, two disks, one settings file (`shop.env`) and one command (`axen-shop`).

| Need | Choice | Why |
|---|---|---|
| Installing | A folder with the images, the scripts and check sums; works from a USB stick | The shop may have no connection that day |
| Https without internet | The shop's own certificate authority, limited by name constraints to the shop's one address and name. Each device installs its public part once. A certificate of your own can replace it | Browsers allow offline selling only over https. A public certificate needs a domain and a connection every few weeks. A stolen authority key is useless for any other address |
| Continuous backup | `pg_receivewal --synchronous` with a replication slot writes each change to the second disk; a full copy every 22 hours or more, the last 7 kept | `archive_command` writes only full pieces, or one every few minutes. The slot catches up by itself when the disk was away |
| Second disk missing | The shop goes on working. The log waits on the main disk, at most 20 GB; past that a new full copy starts by itself | A broken backup disk must never stop the shop |
| A second kind of backup | The program's own nightly encrypted dump with its restore test, to both disks and, when there is a connection, to the online server (`rclone`, only to an encrypted remote) | Protects against a fault in the first kind, and against fire or theft |
| Updates | Stop, copy the database folder, start the new version; if it is not ready in 15 minutes the old folder and version come back | Migrations only go forward. Nobody can have entered anything in between, so going back loses nothing |
| A power cut in an update | The step is written down before it starts; the next check finishes it or goes back | |
| Watching | A systemd timer every 5 minutes and a page `http://<address>/status` | There is no technician in the shop |

After a restore or an undone update the database has another history. Its log goes into a new folder ("chain") with a new
full copy, never into the old one.

## Tested (test installation, demo company, program of `167b6d21`, pages of `6e0f9955`)

| Case | Result |
|---|---|
| New installation | 5 minutes, without manual steps |
| All containers killed while two tills sold, started again in the wrong order | No confirmed sale missing, journals balance; answering after 126 s |
| Second disk missing, 24 sales, disk back | Reported at once; caught up by itself |
| Computer lost while selling; a new one from the second disk alone | 3 minutes; all 77 confirmed sales there, up to the last second |
| Update | 188 s without the server |
| Update to a version that does not start | Old version and all data back by itself |
| Power cut while the new version started, and between removing the old files and placing the new ones | First finished, second went back; nothing missing |
| Restore to a moment | All sales before it, none after it |
| Gap in the log, clean-up of old copies, online backup, own certificate | As described above |
| Chrome with the shop's authority | Certificate accepted; the till page opens with the server switched off |

Killing containers is not the same as cutting the power: the operating system kept running. The real power cut, a real
unplugged disk, the systemd timer after a start, real phones and tills with the certificate, seven days without a
connection, a real licence file and data of real size are tested on the shop's own computer before any shop moves.

## Consequences

- The address of the computer must stay the same. The browser keeps offline sales per address: a change of address or
  a later change to a domain name means sending everything first and registering every till again.
- The Android app trusts only public authorities, so inside the shop it uses plain http (`PLAIN_API=on`). With a public
  certificate it can use https, and `PLAIN_API=off` closes http.
- The second disk holds the database unencrypted, like the main disk. Whoever takes it has the data. Encrypt both disks
  (LUKS) when that matters; the settings on it and the online backups are always encrypted.
- The package is not signed: the check sums find damage, not a forged package. Take it only from us.
- The web image must be built with the `VITE_ENABLE_*` switches that match the shop's `ENABLE_*` switches.
- An update does not yet know about the online copy (ADR-S116); both are joined in step 3.
