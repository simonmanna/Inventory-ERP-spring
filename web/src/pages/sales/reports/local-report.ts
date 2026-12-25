import { useMemo, useRef } from 'react';
import type { AppliedFilter, ColumnType, Lookup, ReportColumn, ReportParams, ReportResult } from '@/features/sales/report-center-api';
import { localDay } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { listOf } from './report-filters';

/**
 * Tables that are not reports of the report center (commission statements, targets, offline payments, accruals), in the shape the
 * shared table, tiles, print-out and files take. Titles, labels and notes are English here and translated where they are shown.
 */
export const col = (key: string, label: string, type: ColumnType = 'text'): ReportColumn => ({ key, label, type });

export function localReport(key: string, title: string, own: Pick<ReportResult, 'columns' | 'rows'> & Partial<ReportResult>): ReportResult {
  return {
    key, title, category: '', description: '', from: '', to: '', asOf: localDay(), filters: [], totals: {}, kpis: [], chart: { kind: 'none', x: null, series: [], stacked: false }, chartData: null, notes: [],
    generatedAt: '', cut: null, chartCut: null, compared: null, applied: [], ...own,
  };
}

export interface Option { value: string; label: string }

/** What is chosen in one filter, by name, so that a print-out or a file says what it covers. */
export function chosen(state: ReportParams, param: string, label: string, options: Option[]): AppliedFilter[] {
  const ids = listOf(state[param]);
  if (ids.length === 0) return [];
  return [{ filter: param, param, label, values: ids.map((id) => ({ id, name: options.find((o) => o.value === id)?.label ?? id })), fixed: false }];
}

/** What can be chosen from what is there: each id once, by name. */
export function choices<T>(rows: T[], id: (r: T) => string | null, name: (r: T) => string | null): Option[] {
  const seen = new Map<string, string>();
  for (const r of rows) {
    const k = id(r);
    if (k) seen.set(k, name(r) ?? k);
  }
  return [...seen].map(([value, label]) => ({ value, label })).sort((a, b) => a.label.localeCompare(b.label));
}

/** `options` and whatever else is picked: a customer chosen for one month stays in the list by name when the next one has nothing of theirs. */
export function withPicked(options: Option[], picked: string | undefined, nameOf: (id: string) => string | undefined): Option[] {
  const gone = listOf(picked).filter((v) => !options.some((o) => o.value === v));
  return gone.length === 0 ? options : [...options, ...gone.map((v) => ({ value: v, label: nameOf(v) ?? (options.length ? tx('Nothing in this period') : '…') }))];
}

/** {@link withPicked} with the names seen on the page so far, or those of a list that is loaded anyway. */
export function useChoices(options: Option[], picked: string | undefined, known?: Lookup[]): Option[] {
  const seen = useRef(new Map<string, string>());
  return useMemo(() => {
    options.forEach((o) => seen.current.set(o.value, o.label));
    return withPicked(options, picked, (id) => seen.current.get(id) ?? known?.find((k) => k.id === id)?.name);
  }, [options, picked, known]);
}

/** Whether `value` is one of the picked ones; everything is while nothing is picked. */
export function wants(picked: string | undefined, value: string | null): boolean {
  const l = listOf(picked);
  return l.length === 0 || (value !== null && l.includes(value));
}

export const sumOf = <T,>(rows: T[], amount: (r: T) => number): number => Math.round(rows.reduce((s, r) => s + Number(amount(r) || 0), 0) * 1e6) / 1e6;
