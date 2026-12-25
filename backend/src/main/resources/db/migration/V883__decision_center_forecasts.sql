-- Decision Center DC-3 (ADR-S107, docs/spec/decision-center.md): background jobs and the forecast engine with its
-- monitoring. New tables only; no existing row changes.

-- DC-JOB-1..4: heavy work (forecasts now; Monte Carlo and optimization in DC-6) runs as a job. A worker takes a queued
-- job with a lease (token + expiry); a recovery job puts expired leases back in the queue; a worker whose lease was
-- taken over cannot write its result (every write checks the token).
CREATE TABLE "DcJob" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    kind             TEXT         NOT NULL CHECK (kind IN ('forecast')),
    status           TEXT         NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'running', 'done', 'failed')),
    params           JSONB        NOT NULL DEFAULT '{}'::jsonb,
    "leaseToken"     TEXT,
    "leaseExpiresAt" TIMESTAMP(3),
    attempts         INTEGER      NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    result           JSONB,
    error            TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    "startedAt"      TIMESTAMP(3),
    "finishedAt"     TIMESTAMP(3),
    CHECK ((status = 'running') = ("leaseToken" IS NOT NULL AND "leaseExpiresAt" IS NOT NULL))
);
CREATE INDEX "DcJob_queue_idx" ON "DcJob" (status, "createdAt") WHERE status IN ('queued', 'running');
CREATE INDEX "DcJob_org_idx" ON "DcJob" ("organizationId", "createdAt" DESC);

-- DC-FC-1..10: one forecast of one series. "inputs" freezes the history the engine read (and the data-quality grade),
-- "result" the output; both with their SHA-256 so POST /decision/forecasts/runs/{id}/verify can run it again.
-- reliability: ok, low (shown with a label) or withheld (no figures shown, DC-FC-8).
CREATE TABLE "DcForecastRun" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "jobId"          TEXT         REFERENCES "DcJob" (id) ON DELETE SET NULL,
    "seriesKey"      TEXT         NOT NULL CHECK (length("seriesKey") BETWEEN 1 AND 120),
    label            TEXT         NOT NULL,
    "asOf"           DATE         NOT NULL,
    "firstMonth"     TEXT         NOT NULL CHECK ("firstMonth" ~ '^[0-9]{4}-[0-9]{2}$'),
    "horizonMonths"  INTEGER      NOT NULL CHECK ("horizonMonths" BETWEEN 1 AND 24),
    method           TEXT,
    "engineVersion"  TEXT         NOT NULL,
    reliability      TEXT         NOT NULL CHECK (reliability IN ('ok', 'low', 'withheld')),
    reasons          JSONB        NOT NULL DEFAULT '[]'::jsonb,
    inputs           JSONB        NOT NULL,
    "inputsHash"     TEXT         NOT NULL CHECK (length("inputsHash") = 64),
    result           JSONB        NOT NULL,
    "resultHash"     TEXT         NOT NULL CHECK (length("resultHash") = 64),
    "durationMs"     INTEGER      NOT NULL CHECK ("durationMs" >= 0),
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdBy"      TEXT,
    CHECK ((reliability = 'withheld') OR method IS NOT NULL)
);
CREATE INDEX "DcForecastRun_series_idx" ON "DcForecastRun" ("organizationId", "seriesKey", "createdAt" DESC);
CREATE INDEX "DcForecastRun_job_idx" ON "DcForecastRun" ("jobId");

-- One forecast month with its 80 % and 95 % intervals. "actual" is filled in once the month has ended (DC-FC-9) and
-- kept up to date for late postings while the month is one of the last three ended ones.
CREATE TABLE "DcForecastPoint" (
    id                 TEXT          NOT NULL PRIMARY KEY,
    "organizationId"   TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "runId"            TEXT          NOT NULL REFERENCES "DcForecastRun" (id) ON DELETE CASCADE,
    "seriesKey"        TEXT          NOT NULL,
    month              TEXT          NOT NULL CHECK (month ~ '^[0-9]{4}-[0-9]{2}$'),
    ahead              INTEGER       NOT NULL CHECK (ahead BETWEEN 1 AND 24),
    point              NUMERIC(18,2) NOT NULL,
    lo80               NUMERIC(18,2) NOT NULL,
    hi80               NUMERIC(18,2) NOT NULL,
    lo95               NUMERIC(18,2) NOT NULL,
    hi95               NUMERIC(18,2) NOT NULL,
    actual             NUMERIC(18,2),
    "actualRecordedAt" TIMESTAMP(3),
    CHECK (lo95 <= lo80 AND lo80 <= point AND point <= hi80 AND hi80 <= hi95),
    UNIQUE ("runId", month)
);
CREATE INDEX "DcForecastPoint_series_idx" ON "DcForecastPoint" ("organizationId", "seriesKey", month);

-- DC-FC-6: the rolling-origin backtest of every method tried, per horizon. "chosen" marks the method used.
CREATE TABLE "DcForecastAccuracy" (
    id               TEXT          NOT NULL PRIMARY KEY,
    "organizationId" TEXT          NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "runId"          TEXT          NOT NULL REFERENCES "DcForecastRun" (id) ON DELETE CASCADE,
    method           TEXT          NOT NULL,
    horizon          INTEGER       NOT NULL CHECK (horizon BETWEEN 1 AND 24),
    n                INTEGER       NOT NULL CHECK (n >= 0),
    mae              NUMERIC(18,2),
    wape             NUMERIC(9,4),
    mase             NUMERIC(9,4),
    coverage80       NUMERIC(5,4),
    coverage95       NUMERIC(5,4),
    chosen           BOOLEAN       NOT NULL DEFAULT false,
    UNIQUE ("runId", method, horizon)
);

DO $$
DECLARE
    t text;
    expr text := 'coalesce(current_setting(''app.org_id'', true), '''') = '''' OR "organizationId" = '
                 || 'current_setting(''app.org_id'', true)';
BEGIN
    FOREACH t IN ARRAY ARRAY['DcJob', 'DcForecastRun', 'DcForecastPoint', 'DcForecastAccuracy'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('DROP POLICY IF EXISTS tenant_isolation ON public.%I', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)', t, expr, expr);
    END LOOP;
END $$;
