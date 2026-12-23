import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Lock, RotateCcw, Search, SlidersHorizontal, X } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { MultiSelect } from '@/components/ui/multi-select';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { localDay } from '@/lib/dates';
import { cn } from '@/lib/utils';
import {
  useLookupSearch, useReportLookups, type AppliedFilter, type ReportDef, type ReportParams,
} from '@/features/sales/report-center-api';
import { choicesOf, controlLabel, countActive, listOf, NONE, PICKERS, unused, usedBy, type Picker } from './report-filters';
import { DEFAULT_PERIOD, isDay, periodOf, rangeOf, REPORT_PERIODS } from './report-period';

export const selectCls = 'h-9 w-full rounded-md border border-input bg-background px-2 text-sm shadow-sm focus:outline-none focus-visible:ring-1 focus-visible:ring-ring';

/** `value` once it has stood still for a moment. */
function useSettled<T>(value: T, ms = 350): T {
  const [v, setV] = useState(value);
  useEffect(() => {
    const t = setTimeout(() => setV(value), ms);
    return () => clearTimeout(t);
  }, [value, ms]);
  return v;
}

export function FilterField({ label, className, children }: { label: string; className?: string; children: ReactNode }) {
  return (
    <div className={cn('flex min-w-0 flex-col gap-1', className)}>
      <span className="truncate text-[11px] font-medium uppercase tracking-wide text-muted-foreground" title={label}>{label}</span>
      {children}
    </div>
  );
}

/**
 * A box that applies what was typed once the typing pauses, on Enter and on leaving it. `check` keeps a value that means
 * nothing yet ("-", a half-typed year) from being asked for. Spaces around the words belong to the typing, not to the question.
 */
export function TypedInput({ value, onCommit, check, delay = 450, ...rest }: {
  value: string; onCommit: (v: string) => void; check?: (v: string) => boolean; delay?: number;
} & Omit<React.ComponentProps<typeof Input>, 'value' | 'onChange'>) {
  const [text, setText] = useState(value);
  const sent = useRef(value);
  const commit = useRef(onCommit);
  commit.current = onCommit;
  // the address changed elsewhere: reset, back button, another report
  useEffect(() => {
    if (value !== sent.current) {
      sent.current = value;
      setText(value);
    }
  }, [value]);
  const good = (v: string) => !check || v === '' || check(v);
  const send = (typed: string) => {
    const v = typed.trim();
    if (v === sent.current || !good(v)) return;
    sent.current = v;
    commit.current(v);
  };
  const sendRef = useRef(send);
  sendRef.current = send;
  useEffect(() => {
    if (text.trim() === sent.current) return undefined;
    const t = setTimeout(() => sendRef.current(text), delay);
    return () => clearTimeout(t);
  }, [text, delay]);
  const leave = () => {
    send(text);
    // there is always a day: an emptied box shows the one that is used
    if (rest.type === 'date' && text === '') {
      sent.current = value;
      setText(value);
    }
  };
  const wrong = !good(text.trim());
  return (
    <Input {...rest} value={text} aria-invalid={wrong || undefined} onChange={(e) => setText(e.target.value)} onBlur={leave}
      onKeyDown={(e) => { if (e.key === 'Enter') send(text); }} className={cn('h-9', rest.className, wrong && 'border-rose-400')} />
  );
}

function PickerField({ picker, def, state, onChange, applied }: {
  picker: Picker; def: ReportDef; state: ReportParams; onChange: (patch: ReportParams) => void; applied?: AppliedFilter;
}) {
  const { data: lookups, isLoading } = useReportLookups();
  const [typed, setTyped] = useState('');
  const settled = useSettled(typed);
  const remote = !!picker.search && !!lookups?.more?.includes(picker.search);
  const found = useLookupSearch(remote ? picker.search : undefined, settled);
  const searching = remote && typed.trim().length > 0;
  const base = choicesOf(picker, def, lookups);
  const options = (searching ? found.data?.items ?? [] : base).map((o) => ({ value: o.id, label: o.name }));
  const names: Record<string, string> = Object.fromEntries([...base, ...(applied?.values ?? []).filter((v) => v.id !== NONE)].map((o) => [o.id, o.name]));
  return (
    <FilterField label={controlLabel(def, picker.filter, picker.label)}>
      <MultiSelect label={picker.label} values={listOf(state[picker.param])} onChange={(v) => onChange({ [picker.param]: v.join(',') })} options={options} names={names}
        onQueryChange={remote ? setTyped : undefined} loading={isLoading || found.isFetching || (searching && typed !== settled)}
        footer={remote && (!searching || found.data?.more) ? tx('Type to find more') : undefined} />
    </FilterField>
  );
}

export function PeriodFields({ state, onChange, usual = DEFAULT_PERIOD }: { state: ReportParams; onChange: (patch: ReportParams) => void; usual?: string }) {
  const period = periodOf(state, usual);
  const range = rangeOf(state, usual);
  const [draft, setDraft] = useState<{ from: string; to: string }>({ from: range[0], to: range[1] });
  const key = `${period}|${range[0]}|${range[1]}`;
  const last = useRef(key);
  useEffect(() => {
    if (last.current !== key) {
      last.current = key;
      setDraft({ from: range[0], to: range[1] });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);
  const settled = useSettled(draft, 500);
  const good = isDay(settled.from) && isDay(settled.to) && settled.from <= settled.to;
  useEffect(() => {
    if (period === 'custom' && good && (settled.from !== range[0] || settled.to !== range[1]) && settled === draft) {
      onChange({ period: 'custom', from: settled.from, to: settled.to });
    }
    // only a changed draft applies itself
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [settled]);
  const reversed = isDay(draft.from) && isDay(draft.to) && draft.from > draft.to;
  return (
    <>
      <FilterField label={tx('Period')}>
        <select aria-label={tx('Period')} className={selectCls} value={period}
          onChange={(e) => onChange(e.target.value === 'custom' ? { period: 'custom', from: range[0], to: range[1] } : { period: e.target.value })}>
          {REPORT_PERIODS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
        </select>
      </FilterField>
      {period === 'custom' && (
        <>
          <FilterField label={tx('From')}>
            <Input type="date" aria-label={tx('From')} value={draft.from} min="2000-01-01" max="2100-12-31" className={cn('h-9', reversed && 'border-rose-400')}
              onChange={(e) => setDraft((d) => ({ ...d, from: e.target.value }))} />
          </FilterField>
          <FilterField label={tx('To')}>
            <Input type="date" aria-label={tx('To')} value={draft.to} min="2000-01-01" max="2100-12-31" className={cn('h-9', reversed && 'border-rose-400')}
              onChange={(e) => setDraft((d) => ({ ...d, to: e.target.value }))} />
          </FilterField>
          {reversed && <p role="alert" className="col-span-full text-xs text-rose-600 dark:text-rose-400">{tx('The first day is after the last day.')}</p>}
        </>
      )}
    </>
  );
}

/** The number of resets, as the key of the fields: what was typed and could not be applied goes with the rest. */
function useReset(onReset: () => void): [number, () => void] {
  const [round, setRound] = useState(0);
  return [round, () => { onReset(); setRound((n) => n + 1); }];
}

/** The filter bar of a page with filters of its own: the fields, then a way back to none. */
export function FilterBar({ active, onReset, children, note }: { active: boolean; onReset: () => void; children: ReactNode; note?: ReactNode }) {
  const [round, clear] = useReset(onReset);
  return (
    <div className="space-y-2 rounded-xl border bg-card p-3 shadow-sm print:hidden">
      <div key={round} className="grid grid-cols-2 items-end gap-3 sm:grid-cols-3 xl:grid-cols-6">{children}</div>
      {(active || note) && (
        <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
          {note}
          {active && <Button variant="ghost" size="sm" className="ms-auto" onClick={clear}><RotateCcw className="me-1.5 h-3.5 w-3.5" />{tx('Reset')}</Button>}
        </div>
      )}
    </div>
  );
}

const FIRST = ['branch', 'salesperson', 'customer', 'product'];

const CHOICES: Array<{ filter: string; label: string }> = [
  { filter: 'groupBy', label: tx('Group by') }, { filter: 'dimension', label: tx('Analyse by') },
  { filter: 'compare', label: tx('Compare with') }, { filter: 'measure', label: tx('Measure') },
];
const NUMBERS: Array<{ filter: string; label: string }> = [
  { filter: 'threshold', label: tx('Threshold %') }, { filter: 'days', label: tx('Days') }, { filter: 'limit', label: tx('Show top') },
];

const goodNumber = (v: string) => /^\d{1,9}([.]\d{1,4})?$/.test(v);
const goodWhole = (v: string) => /^\d{1,9}$/.test(v);

/** A chip's text: its values by name, or how many. */
function valueText(p: Picker, used: ReportParams, applied: AppliedFilter[] | undefined, names: Record<string, string>): string {
  const ids = listOf(used[p.param]);
  const named = applied?.find((a) => a.param === p.param)?.values;
  const nameOf = (id: string) => names[id] ?? named?.find((v) => v.id === id)?.name ?? id;
  return ids.length <= 2 ? ids.map(nameOf).join(', ') : `${ids.slice(0, 2).map(nameOf).join(', ')} +${ids.length - 2}`;
}

/**
 * The filter bar of the sales pages, built from the filters the server lists for a report: nothing is offered that does
 * nothing. A change applies at once. The first pickers are always in sight, the others open under "More filters"; what is
 * set shows as chips that can be taken away one by one.
 */
export function ReportFilters({ def, state, onChange, onReset, applied, tour, children }: {
  def: ReportDef; state: ReportParams; onChange: (patch: ReportParams) => void; onReset: () => void; applied?: AppliedFilter[];
  /** The anchor of the guided tour, written out by each page: the test of the tours looks for it in the source. */
  tour: string; children?: ReactNode;
}) {
  const { data: lookups, isError, refetch } = useReportLookups();
  const [round, clear] = useReset(onReset);
  const used = usedBy(def, state);
  const has = (f: string) => def.filters.includes(f);
  const pickers = PICKERS.filter((p) => has(p.filter));
  const ownFirst = pickers.filter((p) => p.filter === 'status');
  // one row of six: what the report asks for itself comes first, the pickers take the places left
  const taken = [...CHOICES, ...NUMBERS].filter((c) => has(c.filter)).length + (has('period') ? 1 : 0) + (has('asOf') ? 1 : 0);
  const front = [...ownFirst, ...pickers.filter((p) => FIRST.includes(p.filter))].slice(0, Math.min(4, Math.max(2, 6 - taken)));
  const rest = pickers.filter((p) => !front.includes(p));
  const hidden = rest.filter((p) => used[p.param]).length;
  const [more, setMore] = useState(false);
  const active = countActive(def, state);
  const range = rangeOf(state);
  // a report of a period is as of its last day, any other as of today
  const usualDay = has('period') && range[1] < localDay() ? range[1] : localDay();
  const fixed = applied?.find((a) => a.fixed);
  const ignored = unused(def, state);

  const names = (p: Picker) => Object.fromEntries(choicesOf(p, def, lookups).map((o) => [o.id, o.name]));
  const chips = pickers.filter((p) => used[p.param]).map((p) => ({ key: p.param, label: controlLabel(def, p.filter, p.label), value: valueText(p, used, applied, names(p)) }));

  return (
    <div data-tour={tour} className="space-y-3 rounded-xl border bg-card p-3 shadow-sm print:hidden">
      <div key={round} className="grid grid-cols-2 items-end gap-3 sm:grid-cols-3 xl:grid-cols-6">
        {has('period') && <PeriodFields state={state} onChange={onChange} />}
        {has('asOf') && (
          <FilterField label={controlLabel(def, 'asOf', tx('As of'))}>
            <TypedInput type="date" aria-label={controlLabel(def, 'asOf', tx('As of'))} min="2000-01-01" max="2100-12-31" value={state.asOf ?? usualDay} check={isDay}
              onCommit={(v) => onChange({ asOf: v === usualDay ? '' : v })} />
          </FilterField>
        )}
        {CHOICES.filter((c) => has(c.filter)).map((c) => {
          const p = def.params?.[c.filter];
          return (
            <FilterField key={c.filter} label={controlLabel(def, c.filter, c.label)}>
              <select aria-label={controlLabel(def, c.filter, c.label)} className={selectCls} value={used[c.filter] || String(p?.default ?? '')}
                onChange={(e) => onChange({ [c.filter]: e.target.value === String(p?.default ?? '') ? '' : e.target.value })}>
                {p?.default == null && <option value="">{tx('Automatic')}</option>}
                {(p?.options ?? []).map((o) => <option key={o.id} value={o.id}>{tx(o.name)}</option>)}
              </select>
            </FilterField>
          );
        })}
        {front.map((p) => <PickerField key={p.param} picker={p} def={def} state={used} onChange={onChange} applied={applied?.find((a) => a.param === p.param)} />)}
        {NUMBERS.filter((c) => has(c.filter)).map((c) => {
          const p = def.params?.[c.filter];
          return (
            <FilterField key={c.filter} label={controlLabel(def, c.filter, c.label)}>
              <TypedInput type="number" inputMode="decimal" min={0} max={p?.max ?? undefined} aria-label={controlLabel(def, c.filter, c.label)}
                value={state[c.filter] ?? ''} placeholder={p?.default == null ? tx('All') : String(p.default)} check={c.filter === 'threshold' ? goodNumber : goodWhole}
                onCommit={(v) => onChange({ [c.filter]: v })} />
            </FilterField>
          );
        })}
        {children}
      </div>

      {more && rest.length > 0 && (
        <div className="grid grid-cols-2 gap-3 border-t pt-3 sm:grid-cols-3 xl:grid-cols-6">
          {rest.map((p) => <PickerField key={p.param} picker={p} def={def} state={used} onChange={onChange} applied={applied?.find((a) => a.param === p.param)} />)}
        </div>
      )}

      <div className="flex flex-wrap items-center gap-2">
        {has('search') && (
          <div key={round} className="relative w-full sm:w-72">
            <Search className="pointer-events-none absolute start-2.5 top-2.5 h-4 w-4 text-muted-foreground" />
            <TypedInput type="search" className="h-9 ps-8" maxLength={100} aria-label={tx('Search in this report…')} placeholder={tx('Search in this report…')} value={state.search ?? ''}
              onCommit={(v) => onChange({ search: v })} />
          </div>
        )}
        {rest.length > 0 && (
          <Button variant="outline" size="sm" aria-expanded={more} onClick={() => setMore((m) => !m)}>
            <SlidersHorizontal className="me-1.5 h-3.5 w-3.5" />{more ? tx('Fewer filters') : tx('More filters')}
            {!more && hidden > 0 && <span className="ms-1.5 rounded-full bg-primary px-1.5 text-[11px] text-primary-foreground">{hidden}</span>}
          </Button>
        )}
        {has('period') && <span className="text-xs text-muted-foreground">{date(range[0])} – {date(range[1])}</span>}
        {fixed && (
          <span className="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-0.5 text-xs text-muted-foreground" title={tx('Your account shows these branches only.')}>
            <Lock className="h-3 w-3" />{fixed.values.map((v) => tx(v.name)).join(', ')}
          </span>
        )}
        {chips.map((c) => (
          <span key={c.key} className="inline-flex max-w-full items-center gap-1 rounded-full border border-primary/30 bg-primary/10 py-0.5 pe-1 ps-2.5 text-xs font-medium text-primary">
            <span className="truncate">{c.label}: {c.value}</span>
            <button type="button" aria-label={`${tx('Remove filter')}: ${c.label}`} onClick={() => onChange({ [c.key]: '' })} className="rounded-full p-0.5 hover:bg-primary/20"><X className="h-3 w-3" /></button>
          </span>
        ))}
        {(active > 0 || state.search || (has('period') && periodOf(state) !== DEFAULT_PERIOD)) && (
          <Button variant="ghost" size="sm" className="ms-auto" onClick={clear}><RotateCcw className="me-1.5 h-3.5 w-3.5" />{tx('Reset')}</Button>
        )}
      </div>
      {ignored.length > 0 && (
        <p className="text-xs text-muted-foreground">{tx('Not used by this report:')} {ignored.map((p) => p.label).join(', ')}</p>
      )}
      {isError && !lookups && (
        <p role="alert" className="text-xs text-rose-600 dark:text-rose-400">{tx('The lists of the filters could not be loaded.')}{' '}
          <button type="button" className="font-medium underline" onClick={() => { void refetch(); }}>{tx('Try again')}</button></p>
      )}
    </div>
  );
}
