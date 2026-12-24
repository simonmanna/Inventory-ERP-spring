-- company_between (V864) with the same answers, written so that Postgres can estimate how many rows it keeps.
--
-- Postgres cannot estimate a CASE, so it took the range of the calendar day for a filter that keeps one row in two
-- hundred, on top of the range of the timestamp: a report over a year with 60,000 sales was planned for a handful of rows
-- and joined them one by one, for minutes.
--
-- More than a day inside the range no time zone changes the answer (zones differ from UTC by 18 hours at most), so those
-- rows are decided by a plain comparison, which Postgres can estimate and which is cheaper. Only the rows within a day of
-- either end need the company's calendar day.
CREATE OR REPLACE FUNCTION public.company_between(at timestamp, from_day date, until_day date) RETURNS boolean
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$
  SELECT at >= from_day - interval '1 day' AND at < until_day + interval '1 day'
     AND (at >= from_day + interval '1 day'
          OR (CASE WHEN at = date_trunc('day', at) THEN at::date
                   ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE
                         COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date END) >= from_day)
     AND (at < until_day - interval '1 day'
          OR (CASE WHEN at = date_trunc('day', at) THEN at::date
                   ELSE ((at AT TIME ZONE 'UTC') AT TIME ZONE
                         COALESCE(NULLIF(current_setting('app.time_zone', true), ''), 'UTC'))::date END) < until_day)
$$;
