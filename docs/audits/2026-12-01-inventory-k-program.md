# Inventory last-mile program (K) — 2026-12-01

This program comes after IPR (2026-11-27) and IIP (2026-11-30). Every P1 is fixed and live (main fe8b499c, V756). K
closes the P2s that the strict feature-risk policy (R6) still promotes, and covers the remaining go-live steps.

| | |
|---|---|
| Numbers | V770–V779, ADR-S103 (checked across all refs on 2026-12-01; AI-0 uses V760–V764 and S102) |
| Closure rule | root cause, fix commit, red → green regression IT, workflow IT, integrity green, GL tie-out green, independent review |
| Evidence | `docs/audits/k-evidence/K<n>.md` |

## Stages

| Stage | Scope | DEMO blocker? |
|---|---|---|
| K0 | Mark stale map rows fixed (X-10, F8, S-9) | — |
| K1 | F5: every remaining issuer honours sales-order reservations. Back office refuses; POS, offline, kitchen waste and back-office waste accept and flag. **Done** ([K1.md](k-evidence/K1.md)) | yes |
| K2 | S13: per-reason adjustment GL accounts, falling back to today's account. **Done** ([K2.md](k-evidence/K2.md)) | yes |
| K3 | X-9: partial output for multi-stage, QC and STANDARD simple orders. **Done** ([K3.md](k-evidence/K3.md)) | yes |
| K4 | X-11 repair reserve holds stock; S11 bin drift check and orphan pick orders. **Done** ([K4.md](k-evidence/K4.md)) | no |
| K5 | S-10 opt-in report paging, merge the reorder engines, goods-in-transit reclassification | no |
| K6 | Manual browser pass, owner decisions (2 DEMO negative quants), reviewer sign-off, deploy on the owner's word | — |

Owner defaults assumed (plan approved 2026-12-01):
1. F5 refuses in the back office and accepts and flags at the till.
2. S13 falls back to the current account when a reason is unmapped.
3. S-10 is opt-in, as a recorded deviation.
4. Merge and deploy only on the owner's word.
