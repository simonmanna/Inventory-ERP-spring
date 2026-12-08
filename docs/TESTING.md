# Testing

## 1. Pyramid

| Layer | Tooling | What | Where |
|---|---|---|---|
| Unit | JUnit 5, AssertJ, Mockito | policies, calculators, mappers (money, AVCO, landed cost, tax, payroll, split bill, mutation policy, line signature, pricing) | `src/test/java/.../<module>/application` |
| Integration | `@SpringBootTest` + Testcontainers Postgres 16 (`TestcontainersConfiguration`), RestAssured | full HTTP → DB per route, transactions, locking, idempotency | `src/test/java/.../<module>/web` |
| Module | Spring Modulith `@ApplicationModuleTest`, `Scenario` | event flows between modules | `.../<module>` |
| Architecture | `ModularityTests`, `ArchitectureTests` (ArchUnit) | boundaries, layering | root |
| Contract parity | `contract-tests/` | Nest vs Spring JSON diff on identical data | repo root |
| E2E | Vitest `reference/e2e/pos-sell-loop.spec.ts` (+ POS recovery suite) | real web flows against Spring | `tests/e2e` (copy when P5 starts) |
| Simulation | port of `reference/nest-api/test/business-simulation` | days of trading, GL ties out, mutants killed | `src/test/java/.../simulation` |
| Load | k6 | checkout at 50 terminals, tables SSE, reports | `tests/load` |

## 2. Rules

- Port every Jest spec listed in `docs/spec/generated/<m>.md` → "Tests to port". Keep the test
  names (as `@DisplayName`) so coverage of the original intent is traceable.
- Integration tests share one Postgres container (reused) and isolate by creating a fresh
  organization per test class (fast) — never truncate shared tables between tests.
- Loss-prevention ITs post ledger events to DEMO's first branch on a random past day, and day metrics
  count everything on that branch and day, so each class keeps its own window (days before today):
  LpVisionIT 40–189, LpReconIT 241–300, LpOperationsIT 310–369, LpCorrelationIT 400–449,
  LpBarRestaurantIT 455–494, LpAbandonmentIT 500–539, LpInsightsIT 545–584 and 590–609,
  LpRetailResearchIT 615–654, LpPosDepthIT 660–689, LpCorrelationReplayIT 695–725. All stay inside the
  ledger's 24-month retention (~730 days): older events are refused at ingest. A new LP IT takes a free
  window; overlapping windows made LpInsightsIT flaky (2026-12-08).
- Every money route: test missing `Idempotency-Key` (400), replay (same body → same response,
  one DB effect), conflicting body (409), concurrent duplicate (one 2xx, one 409 `OPERATION_PENDING`).
- Every list route: pagination meta, `X-Total-Count`, search, sort whitelist.
- Every route: authorization (401/403) and tenant isolation.
- Coverage gate: JaCoCo ≥ 80 % lines on `application` packages (P8 enforces in CI).
- Mutation testing (PIT) on `pos`, `accounting`, `inventory` calculators before release.

## 3. Parity harness (`contract-tests/`)

Goal: prove Spring returns what Nest returns for the same request on the same data.

1. Start Postgres A + Nest API (from
   `reference/nest-api`) and Postgres B + Spring API (this repo) as in `contract-tests/README.md`. Both DBs are migrated with Prisma and
   seeded with the Nest seed, so ids match.
2. `node contract-tests/run.mjs --module pos` replays `scenarios/pos-*.json` against both: each step
   has `method`, `path`, `body`, `headers`, optional `capture` (JSONPath → variable for later steps).
3. Responses are normalized (generated ids, timestamps, request ids, document numbers mapped by
   capture order) and diffed: status, headers that matter (`X-Total-Count`, `X-Pos-Session`), body.
4. A module is done when its scenarios produce zero unexplained diffs. Explained diffs are listed in
   `contract-tests/allowed-diffs.json` with a reason (e.g. permissions intentionally not in JWT).

Scenario authoring tip: record real traffic from the web client against Nest (browser HAR → script
in `contract-tests/tools/har2scenario.mjs`), then replay against both.

## 4. Running

```bash
cd backend && ./gradlew test                        # unit + integration (Docker required)
cd backend && ./gradlew test --tests '*CashSession*'
node contract-tests/run.mjs --module accounting     # parity (needs both stacks up)
pnpm vitest run tests/e2e                           # E2E against API_URL (default http://localhost:3001)
```

Without Testcontainers (an empty Postgres 16 you started yourself), keep `stringtype=unspecified` in the URL or enum
inserts fail:

```bash
docker run -d --name erp-itdb -e POSTGRES_USER=erp -e POSTGRES_PASSWORD=erp -e POSTGRES_DB=erp \
  -p 127.0.0.1:5499:5432 postgres:16 -c max_locks_per_transaction=1024
IT_EXTERNAL_DB=true JDBC_DATABASE_URL='jdbc:postgresql://127.0.0.1:5499/erp?stringtype=unspecified' \
  DB_USER=erp DB_PASSWORD=erp ./gradlew test
```

Integration suites share one database and the seeded `DEMO` organization. A suite that changes organization-wide
setup (shifts, policies, approval rules) must undo it, and a suite waiting for event subscribers calls
`drainOutboxFully()` (it waits for every pending outbox row, including rows an earlier suite left behind).
A suite that leaves an order open blocks every later shift close in `DEMO` (`OPEN_ORDERS`): cancel what the suite
opened in `@AfterAll` (see `PosFlowsIT` / `PosFlows2IT`).

## 5. Release checks outside `build`

| Check | Command | What it proves |
|---|---|---|
| All parity scenarios | `contract-tests/run-all.sh` (see `contract-tests/README.md`) | Batches under Nest's login throttle; last result `docs/audits/2026-11-01-pr1-parity-run.md` |
| GET sweep | part of `build` (`GetRouteSweepIT`) | Every GET route of every module answers without a 5xx |
| POS checkout latency | `cd backend && ./gradlew perfTest` (`-Dpos.checkout.dumpSql=true`, `-Dpos.checkout.traceSql=<regex>`) | p50/p95, SQL statements per checkout, DB vs app time; `-Dpos.checkout.assert=true` enforces `pos.checkout.p95.ms` (150) |
| POS checkout over HTTP | `THROTTLE_ENABLED=false` on the API, then `API_URL=… node tools/perf/pos-checkout.mjs --budget 150` | The same sale against a deployed stack; exit 1 over budget |
| Browser click-through | `cd tools/click-through && npm install && npx playwright-core install chromium-headless-shell`, then `WEB_URL=http://localhost:8080 node run.mjs` | Every web route opens without page / console errors or `/api` 5xx/404 (build the web image with the `VITE_ENABLE_*` flags and the API with `ENABLE_*` on to reach every module) |
