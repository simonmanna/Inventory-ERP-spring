# AI Operations pilot runbook: one site, real trading

AI-0 (ADR-S102). This runbook takes the loss-prevention module from replayed demo data to one branch trading for real,
so the figures on `/ai-operations` come from that branch's own tills and cameras. It is written for DEMO first. Use it
on a customer site only once the owner has approved that site and its camera/NVR equipment; the pilot site is
**deferred** (owner decision 2026-12-01).

The pilot proves the AI-0 acceptance criterion. A real POS action must be:

1. recorded (a ledger row exists);
2. projected and evaluated (the reconciliation run's input includes it);
3. raised as a discrepancy or case **only when a rule's configured conditions are met**.

## 0. Preconditions

- The AI-0 PRs (freshness, engine fixes, line removals) are merged and deployed. V810 is additive (one new table).
- A database backup has been taken.
- The branch has at least one till on the Android app (version with `sale.line_removed`) or the web POS, a receipt
  printer with a cash drawer on its kick port, and a cashier with their own user and PIN.
- Optional for the vision part: one edge box (`edge/README.md`, Install), 1–4 cameras on the till and pass, NTP
  reachable. Without cameras the pilot covers POS rules only (level L1 in ADR-S102).
- The loss-prevention settings are known: `GET /loss-prevention/settings` (timezone, settle minutes).

## 1. Start clean: tell replay data from live data

1. Open `/ai-operations`. The freshness strip lists each ledger source.
   - `demo-pilot` and `krd-edge` show **Replay / demo**. They are listed in `LP_REPLAY_SOURCES`.
   - The overview pill reads **Demo / replay data** until a live source reports.
2. Do not delete the replay events: the ledger is append-only. They stay labelled, and cases they opened can be closed
   as `false_alarm` or `explained` with a note "demo replay" by someone holding `lp:investigate`.
3. If the pilot uses its own replay source name, add it to `LP_REPLAY_SOURCES` before starting.

## 2. POS events (no cameras needed, about 30 minutes)

Run each step on the pilot till. After each one, run the projection (`POST /loss-prevention/projection/run`, or wait
for the sweep) and check the ledger with `GET /loss-prevention/events?source=erp-pos&type=…`.

| Step | Do this | Expect on the ledger | Expect a case? |
|---|---|---|---|
| 2.1 | Open a shift | `cash_session.opened`, source `erp-pos`; strip shows **POS records · Live** | No |
| 2.2 | Sell two coffees for cash | `sale.completed`; the drawer opens with the receipt | No |
| 2.3 | Add a muffin, then remove it before sending | `sale.line_removed`, `action` removed, `stage` before_send | No (a removal alone opens no case) |
| 2.4 | Add 5 beers, lower to 3, then to 1, then remove | three `sale.line_removed` events (reduced, reduced, removed); quantities add up to 5 | No |
| 2.5 | Fill a cart with three lines, then clear it | three `sale.line_removed`, `action` cleared, same `cartRef` | No |
| 2.6 | More → No sale (open drawer) | `cash_drawer.opened`, reason `no_sale`; the drawer opens | No, unless C11 conditions are met |
| 2.7 | Put the tablet in airplane mode; repeat 2.3; reconnect | the event arrives with the till's time (`occurredAt`), `ingestedAt` later | No |
| 2.8 | Send a dish to the kitchen, then void it with the manager PIN | `sale.line_voided` with `firedQuantity` > 0 | Only if a void rule's threshold is crossed |
| 2.9 | Close the shift with a counted variance | `cash_session.closed` / `reconciled` | Only if the variance is over the configured tolerance |

Then trigger one rule on purpose, to prove the path end to end: make at least `minCount` (default 5) no-sale openings and more than
the branch median × the C11 `multiplier` (default 3; `GET /loss-prevention/rules`), wait for the day to settle, run reconciliation, and check that one C11
discrepancy and one case appear, each linking the openings as evidence.

Pass if every row above appears once (a resend never adds a second event), no case opens for steps 2.1–2.5 and 2.7, and
the C11 case opens.

## 3. Cameras (optional, about one hour)

1. Enrol the edge box: `lp-edge enrol --code …` with a code from **AI Operations → Cameras → Agents**.
2. Set stream aliases on the box (`lp-edge streams set till-1`). The ERP never sees a camera address.
3. Draw the zones (`cash_drawer` on the till camera, `kitchen_pass` or `cafe_counter` on the pass) and link each to its
   till or station. Zones judge only from their `createdAt` onwards (by design, `docs/spec/loss-prevention.md` "Known
   limits").
4. Check that the strip shows **Edge cameras · Live** and that the agents chip reads `1/1 online` with a recent
   heartbeat.
5. Repeat 2.2 and 2.6 in front of the till camera. V-C1 must not fire, because each opening is explained by a sale or a
   no-sale. Open the drawer by hand with the key and no POS action: after the settle time a V-C1 discrepancy appears
   with the clip attached.

No detector model has shipped (`LP_VISION_MODELS=[]`), so drawer and handling detection needs the model step of AI-3.
Until then, run this section with the box's test detector, or skip it.

## 4. One week of real trading

- Leave the till and box running for 7 trading days. Every morning check the strip: **POS records** must be **Live** or
  **Last 24 h** on trading days, the agents must be online, and **Last reconciliation** must be under 24 h old.
- Review every case opened in the week and close it with an outcome (`confirmed_variance`, `explained`, `false_alarm`
  or `inconclusive`) and a cause code. These outcomes are the data AI-1's rule precision is built from.
- Record per rule: cases opened, confirmed, false alarms. A rule with more false alarms than confirmations goes to the
  owner with a threshold proposal. Thresholds are never changed automatically.

## 5. Exit criteria

- All rows in §2 pass on the deployed build.
- The overview never showed "Live" while only replay data was present.
- In one week no case was opened by a line removal alone, and every case links its evidence.
- The owner signs off before AI-1 starts.

## Rollback

Roll back to the earlier build. `PosCartLineRemoval` can stay: nothing else reads it. Older Android builds never send
`sale.line_removed`.
