import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { ReportParams, ReportRow } from '@/features/sales/report-center-api';
import type { ReactNode } from 'react';
import { MultiSelect, type MultiSelectOption } from '@/components/ui/multi-select';
import { apiMessage, notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { FilterField, selectCls } from '../reports/ReportFilters';
import { listOf } from '../reports/report-filters';
import { KpiTiles } from '../reports/ReportViewer';
import { ReportTable, type Reading } from '../reports/ReportTable';
import { monthName } from '../reports/report-format';
import { months } from './commission-view';

export interface TabProps { state: ReportParams; change: (patch: ReportParams) => void; reset: () => void }

/** A change of commissions or targets: what it moved is read again before it is `said` to be done; a refusal says why. */
export function useCommissionSave<T>(save: (v: T) => Promise<unknown>, done?: () => void, said = tx('Saved')) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (v: T) => {
      const out = await save(v);
      await qc.invalidateQueries({ queryKey: ['sales'] });
      done?.();
      notify.success(said);
      return out;
    },
    onError: (e) => notify.error(tx('Could not save'), apiMessage(e, '')),
  });
}

export function PickMany({ label, param, options, state, change }: { label: string; param: string; options: MultiSelectOption[]; state: ReportParams; change: TabProps['change'] }) {
  return <FilterField label={label}><MultiSelect label={label} values={listOf(state[param])} options={options} onChange={(v) => change({ [param]: v.join(',') })} /></FilterField>;
}

/** Months as a list: not every browser has a month field. `extra` are months further back that hold something. */
export function MonthSelect({ value, onChange, all, extra = [], ahead = 0, label = tx('Month') }: { value: string; onChange: (m: string) => void; all?: boolean; extra?: string[]; ahead?: number; label?: string }) {
  const list = [...new Set([...months(24, ahead), ...extra, ...(value ? [value] : [])])].sort().reverse();
  return (
    <select aria-label={label} className={selectCls} value={value} onChange={(e) => onChange(e.target.value)}>
      {all && <option value="">{tx('All months')}</option>}
      {list.map((m) => <option key={m} value={m}>{monthName(m)}</option>)}
    </select>
  );
}

/** Tiles and table; a click on a row opens it. */
export function RowsOf({ reading, onOpen, actions }: { reading: Reading; onOpen?: (row: ReportRow) => void; actions?: (row: ReportRow) => ReactNode }) {
  const { report } = reading;
  if (!report) return null;
  return (
    <>
      <KpiTiles kpis={report.kpis} wide />
      <ReportTable reading={reading} onDrill={(r) => onOpen?.(r)} opens={() => !!onOpen} actions={actions} />
      {report.notes.map((n) => <p key={n} className="text-xs text-muted-foreground">{tx(n)}</p>)}
    </>
  );
}
