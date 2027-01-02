-- ADR-S118: a shop's own server tells its online copy the time ('clock') and its document counters ('counters').
-- One server-wide row each, no company data, so no organizationId and no row-level security.
CREATE TABLE "ServerClock" (
    id TEXT PRIMARY KEY,
    at TIMESTAMP(3) NOT NULL,
    counters JSONB
);
