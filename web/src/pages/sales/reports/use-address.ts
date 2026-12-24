import { useCallback, useMemo } from 'react';
import { useSearchParams } from 'react-router';
import type { ReportParams } from '@/features/sales/report-center-api';
import { cleared, patched } from './report-filters';

/**
 * A page whose filters live in its address: `state` is what the address says, `change` sets some of it (an empty value
 * removes its parameter) and `reset` drops every filter. Changes are written onto the address as it is at that moment, not
 * as it was when the page last drew, so two quick changes both count.
 */
export function useAddress() {
  const [search, setSearch] = useSearchParams();
  const state: ReportParams = useMemo(() => Object.fromEntries(search.entries()), [search]);
  const write = useCallback((next: (now: URLSearchParams) => URLSearchParams, keepHistory = false) => {
    setSearch(next(new URLSearchParams(window.location.search)), { replace: !keepHistory });
  }, [setSearch]);
  const change = useCallback((patch: ReportParams) => write((now) => patched(now, patch)), [write]);
  const reset = useCallback(() => write(cleared), [write]);
  return { state, write, change, reset };
}
