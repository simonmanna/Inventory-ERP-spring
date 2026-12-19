import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { useQuery } from '@tanstack/react-query';
import { CalendarDays, CheckSquare, Download, Grid2x2, Layers, LayoutGrid, Loader2, Palette, Pencil, Presentation, RectangleHorizontal, RotateCcw, Sparkles, Square } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import type { DeckReply } from './presentation/chatgpt';
import { AddSlideDialog, DeckChatGptDialog, LookBar } from './presentation/DeckTools';
import { DEFAULT_LOOK, resolveLook, type DeckLook } from './presentation/look';
import {
  applyEdits, buildReport, mergeExtras, monthToDate, newCustomSlide, olderPeriod, slideNumbers, type CustomLayout, type ExtraSlide, type SlideEdit,
} from './presentation/report';
import { exportReport } from './presentation/report-pptx';
import { SlideEditor } from './presentation/SlideEditor';
import { LookProvider, ScaledSlide } from './presentation/SlideView';
import type { PresentationData } from './presentation/types';
import { companyClock } from '@/lib/dates';

// ---- date presets (local calendar dates) ----

const iso = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
const addDays = (d: Date, n: number) => { const x = new Date(d); x.setDate(x.getDate() + n); return x; };
const mondayOf = (d: Date) => addDays(d, -((d.getDay() + 6) % 7));

type Preset = { key: string; label: string; range: () => [string, string] };
const PRESETS: Preset[] = [
  { key: 'last7', label: tx('Last 7 days'), range: () => { const t = companyClock(); return [iso(addDays(t, -6)), iso(t)]; } },
  { key: 'thisWeek', label: tx('This week'), range: () => { const t = companyClock(); return [iso(mondayOf(t)), iso(t)]; } },
  { key: 'lastWeek', label: tx('Last week'), range: () => { const m = addDays(mondayOf(companyClock()), -7); return [iso(m), iso(addDays(m, 6))]; } },
  { key: 'thisMonth', label: tx('This month'), range: () => { const t = companyClock(); return [iso(new Date(t.getFullYear(), t.getMonth(), 1)), iso(t)]; } },
  { key: 'lastMonth', label: tx('Last month'), range: () => { const t = companyClock(); return [iso(new Date(t.getFullYear(), t.getMonth() - 1, 1)), iso(new Date(t.getFullYear(), t.getMonth(), 0))]; } },
];

const STORE_KEY = 'sales.presentation.report.v1';
const EXTRAS_KEY = 'sales.presentation.extras.v1';
const LOOK_KEY = 'sales.presentation.look.v1';
const SIZE_KEY = 'sales.presentation.thumbs.v1';
function load<T>(key: string, fallback: T): T {
  try { const v = localStorage.getItem(key); return v ? JSON.parse(v) as T : fallback; } catch { return fallback; }
}
function save(key: string, value: unknown) {
  try { localStorage.setItem(key, JSON.stringify(value)); } catch { /* storage full or unavailable — state stays in memory */ }
}

const fetchData = async (from: string, to: string) =>
  (await api.get<PresentationData>('/sales/analytics/presentation', { params: { from, to } })).data;

/**
 * Sales → Generate presentation: the weekly sales & marketing report (same layout as the owner's
 * hand-made deck) filled with live data. Click a slide to edit it; tick/untick to include it.
 */
export function PresentationPage() {
  const user = useAuthStore((s) => s.user);
  const presenter = user ? `${user.firstName} ${user.lastName ?? ''}`.trim() : '';
  const [preset, setPreset] = useState('last7');
  const [[from, to], setRange] = useState<[string, string]>(PRESETS[0].range());
  const [edits, setEdits] = useState<Record<string, SlideEdit>>(() => load(STORE_KEY, {}));
  const [extras, setExtras] = useState<ExtraSlide[]>(() => load(EXTRAS_KEY, []));
  const [deckLook, setDeckLook] = useState<DeckLook>(() => ({ ...DEFAULT_LOOK, ...load<Partial<DeckLook>>(LOOK_KEY, {}) }));
  const look = useMemo(() => resolveLook(deckLook), [deckLook]);
  const [open, setOpen] = useState<string | null>(null);
  const [adding, setAdding] = useState<string | null>(null);
  const [askDeck, setAskDeck] = useState(false);
  const [busy, setBusy] = useState(false);
  const [size, setSize] = useState<'sm' | 'md' | 'lg'>(() => load(SIZE_KEY, 'md'));
  useEffect(() => save(SIZE_KEY, size), [size]);

  useEffect(() => save(STORE_KEY, edits), [edits]);
  useEffect(() => save(EXTRAS_KEY, extras), [extras]);
  useEffect(() => save(LOOK_KEY, deckLook), [deckLook]);

  const invalid = !from || !to || from > to;
  const current = useQuery({ queryKey: ['sales', 'analytics', 'presentation', from, to], queryFn: () => fetchData(from, to), enabled: !invalid });
  const data = current.data;
  const olderRange = data ? olderPeriod(data) : null;
  const monthRange = data ? monthToDate(data) : null;
  const older = useQuery({
    queryKey: ['sales', 'analytics', 'presentation', olderRange?.from, olderRange?.to],
    queryFn: () => fetchData(olderRange!.from, olderRange!.to), enabled: !!olderRange,
  });
  const month = useQuery({
    queryKey: ['sales', 'analytics', 'presentation', monthRange?.from, monthRange?.to],
    queryFn: () => fetchData(monthRange!.from, monthRange!.to), enabled: !!monthRange,
  });

  const slides = useMemo(() => (data
    ? mergeExtras(applyEdits(buildReport({ data, older: older.data ?? null, month: month.data ?? null, presenter }), edits), extras)
    : []), [data, older.data, month.data, presenter, edits, extras]);
  const numbers = useMemo(() => slideNumbers(slides), [slides]);
  const included = numbers.filter((x) => x != null).length;
  const openIndex = slides.findIndex((s) => s.id === open);

  const isExtra = (id: string) => extras.some((x) => x.id === id);
  /** Generated slides keep overrides in `edits`; added slides are edited in place. */
  const patch = (id: string, p: SlideEdit) => (isExtra(id)
    ? setExtras((xs) => xs.map((x) => (x.id === id ? { ...x, ...p, kind: 'custom', id } : x)))
    : setEdits((e) => ({ ...e, [id]: { ...e[id], ...p } })));
  const reset = (id: string) => setEdits((e) => { const n = { ...e }; delete n[id]; return n; });
  const setAll = (on: boolean) => {
    setEdits((e) => ({ ...e, ...Object.fromEntries(slides.filter((s) => !isExtra(s.id)).map((s) => [s.id, { ...e[s.id], on }])) }));
    setExtras((xs) => xs.map((x) => ({ ...x, on })));
  };
  const addSlide = (layout: CustomLayout, after: string) => {
    const s = newCustomSlide(layout, after);
    // a slide added after X goes before slides already chained after X, so re-anchor the old first follower
    setExtras((xs) => [...xs.map((x) => (x.after === after && after !== '' ? { ...x, after: s.id } : x)), s]);
    setAdding(null);
    setOpen(s.id);
  };
  const removeSlide = (id: string) => {
    const gone = extras.find((x) => x.id === id);
    setExtras((xs) => xs.filter((x) => x.id !== id).map((x) => (x.after === id ? { ...x, after: gone?.after ?? '' } : x)));
    setOpen(null);
  };
  const applyDeck = (r: DeckReply) => {
    const extraEdits = Object.entries(r.edits).filter(([id]) => isExtra(id));
    setEdits((e) => {
      const n = { ...e };
      for (const [id, p] of Object.entries(r.edits)) if (!isExtra(id)) n[id] = { ...n[id], ...p };
      return n;
    });
    setExtras((xs) => [...xs.map((x) => { const p = extraEdits.find(([id]) => id === x.id)?.[1]; return p ? { ...x, ...p, kind: 'custom' as const } : x; }), ...r.added]);
  };

  async function download() {
    if (!data) return;
    setBusy(true);
    try {
      const short = data.organization.name.split(/\s+/)[0] ?? 'Sales';
      const name = await exportReport(slides, `${short}_Sales-Marketing-Overview_${data.period.from}_${data.period.to}.pptx`, data.organization.name, look);
      notify.success(tx('Presentation ready'), name);
    } catch (e) {
      notify.error(tx('Could not generate the presentation'), e instanceof Error ? e.message : undefined);
    } finally {
      setBusy(false);
    }
  }

  const loading = current.isFetching || older.isFetching || month.isFetching;
  const editedCount = Object.values(edits).filter((e) => Object.keys(e).some((k) => k !== 'on')).length;
  const c = look.c;
  const fmtDay = (d: string) => (d ? new Date(`${d}T00:00:00`).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' }) : '');
  const grid = {
    sm: 'grid-cols-2 md:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5',
    md: 'grid-cols-1 sm:grid-cols-2 2xl:grid-cols-3',
    lg: 'grid-cols-1 xl:grid-cols-2',
  }[size];

  return (
    <LookProvider value={look}>
    <div className="space-y-5">
      {/* hero: the deck's own theme colours, so the page looks like the presentation it makes */}
      <section className="relative overflow-hidden rounded-2xl p-6 text-white shadow-lg md:p-8"
        style={{ background: `linear-gradient(120deg, #${c.navy} 0%, #${c.blue} 62%, #${c.cyan} 135%)` }}>
        <div className="pointer-events-none absolute -right-16 -top-20 h-64 w-64 rounded-full bg-white/10 blur-2xl" />
        <div className="pointer-events-none absolute -bottom-24 right-40 h-56 w-56 rounded-full bg-white/10 blur-3xl" />
        <div className="relative flex flex-wrap items-start justify-between gap-6">
          <div className="max-w-2xl space-y-3">
            <div className="flex items-center gap-3">
              <span className="flex h-12 w-12 items-center justify-center rounded-2xl bg-white/15 ring-1 ring-white/30 backdrop-blur"><Presentation className="h-6 w-6" /></span>
              <div>
                <h1 className="text-2xl font-bold tracking-tight md:text-3xl">{tx('Generate presentation')}</h1>
                <p className="text-sm text-white/80">{tx('Weekly sales & marketing report, filled with live data')}</p>
              </div>
            </div>
            <p className="text-sm leading-relaxed text-white/85">{tx('From the executive summary and trends down to categories, customers, team, pipeline, receivables and outlook — each with charts and a written analysis. Pick a theme, click a slide to edit it, add your own slides, or polish it with ChatGPT.')}</p>
            <div className="flex flex-wrap gap-2 pt-1 text-xs">
              <span className="flex items-center gap-1.5 rounded-full bg-white/15 px-3 py-1 ring-1 ring-white/25"><CalendarDays className="h-3.5 w-3.5" />{invalid ? tx('Choose a period') : `${fmtDay(from)} – ${fmtDay(to)}`}</span>
              <span className="flex items-center gap-1.5 rounded-full bg-white/15 px-3 py-1 ring-1 ring-white/25"><Layers className="h-3.5 w-3.5" />{data ? `${included} / ${slides.length} ${tx('slides included')}` : tx('Loading data…')}</span>
              {editedCount > 0 && <span className="rounded-full bg-amber-300/25 px-3 py-1 ring-1 ring-amber-200/40">{editedCount} {tx('edited')}</span>}
              {extras.length > 0 && <span className="rounded-full bg-sky-300/25 px-3 py-1 ring-1 ring-sky-200/40">{extras.length} {tx('added')}</span>}
            </div>
          </div>
          <div className="flex flex-wrap gap-2">
            <Button variant="secondary" size="lg" className="border-0 bg-white/15 text-white ring-1 ring-white/30 backdrop-blur hover:bg-white/25" onClick={() => setAskDeck(true)} disabled={!data}><Sparkles className="mr-2 h-4 w-4" />{tx('ChatGPT')}</Button>
            <Button variant="secondary" size="lg" className="border-0 bg-white/15 text-white ring-1 ring-white/30 backdrop-blur hover:bg-white/25" onClick={() => setAdding(slides[slides.length - 1]?.id ?? '')} disabled={!data}><AddIcon className="mr-2 h-4 w-4" />{tx('Add slide')}</Button>
            <Button size="lg" className="bg-white font-semibold shadow-md hover:bg-white/90" style={{ color: `#${c.navy}` }} onClick={download} disabled={!data || busy || invalid || included === 0}>
              {busy ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Download className="mr-2 h-4 w-4" />}
              {tx('Download PowerPoint')}
            </Button>
          </div>
        </div>
      </section>

      {current.error && <div className="rounded-xl border border-rose-300 bg-rose-50 p-3 text-sm text-rose-700 dark:bg-rose-950/30">{apiMessage(current.error, tx('Could not load the sales data'))}</div>}

      <div className="grid gap-5 lg:grid-cols-[300px_minmax(0,1fr)]">
        {/* side panel: period, design, deck */}
        <aside className="space-y-4 lg:sticky lg:top-4 lg:self-start">
          <Panel icon={<CalendarDays className="h-4 w-4" />} title={tx('Period')}>
            <div className="flex flex-wrap gap-1.5">
              {PRESETS.map((p) => (
                <button key={p.key} type="button" onClick={() => { setPreset(p.key); setRange(p.range()); }}
                  className={cn('rounded-full border px-3 py-1 text-xs transition', preset === p.key ? 'border-primary bg-primary text-primary-foreground shadow-sm' : 'hover:bg-muted')}>{p.label}</button>
              ))}
            </div>
            <div className="grid gap-2">
              <div className="space-y-1"><Label htmlFor="pp-from" className="text-xs">{tx('From')}</Label><Input id="pp-from" type="date" className="h-8" value={from} max={to} onChange={(e) => { setPreset('custom'); setRange([e.target.value, to]); }} /></div>
              <div className="space-y-1"><Label htmlFor="pp-to" className="text-xs">{tx('To')}</Label><Input id="pp-to" type="date" className="h-8" value={to} min={from} onChange={(e) => { setPreset('custom'); setRange([from, e.target.value]); }} /></div>
            </div>
            {invalid && <p className="text-xs text-rose-600">{tx('The start date must be on or before the end date.')}</p>}
          </Panel>
          <Panel icon={<Palette className="h-4 w-4" />} title={tx('Design')}>
            <LookBar look={deckLook} onChange={setDeckLook} stacked />
          </Panel>
          <Panel icon={<Layers className="h-4 w-4" />} title={tx('Slides')}>
            <div className="grid grid-cols-2 gap-2">
              <Button variant="outline" size="sm" onClick={() => setAll(true)} disabled={!data}><CheckSquare className="mr-1 h-3.5 w-3.5" />{tx('All')}</Button>
              <Button variant="outline" size="sm" onClick={() => setAll(false)} disabled={!data}><Square className="mr-1 h-3.5 w-3.5" />{tx('None')}</Button>
            </div>
            <Button variant="outline" size="sm" className="w-full" onClick={() => setEdits({})} disabled={Object.keys(edits).length === 0}><RotateCcw className="mr-1 h-3.5 w-3.5" />{tx('Reset all edits')}</Button>
            {extras.length > 0 && <Button variant="outline" size="sm" className="w-full" onClick={() => { if (window.confirm(tx('Remove all slides you added?'))) setExtras([]); }}>{tx('Remove added slides')} ({extras.length})</Button>}
          </Panel>
        </aside>

        {/* stage: the slides on a dark presentation canvas */}
        <section className="min-w-0 rounded-2xl bg-gradient-to-br from-slate-900 via-slate-800 to-slate-900 p-4 shadow-inner ring-1 ring-black/10 md:p-5">
          <div className="mb-4 flex flex-wrap items-center justify-between gap-3 text-slate-200">
            <div className="flex items-center gap-2 text-sm">
              <span className="font-semibold text-white">{tx('Slides')}</span>
              {data && <span className="rounded-full bg-white/10 px-2 py-0.5 text-xs">{included} / {slides.length}</span>}
              {loading && <span className="flex items-center gap-1 text-xs text-slate-400"><Loader2 className="h-3 w-3 animate-spin" />{tx('Loading data…')}</span>}
            </div>
            <div className="flex items-center gap-1 rounded-lg bg-white/10 p-0.5" role="radiogroup" aria-label={tx('Thumbnail size')}>
              {([['sm', LayoutGrid, tx('Small')], ['md', Grid2x2, tx('Medium')], ['lg', RectangleHorizontal, tx('Large')]] as const).map(([k, Icon, label]) => (
                <button key={k} type="button" role="radio" aria-checked={size === k} title={label} aria-label={label} onClick={() => setSize(k)}
                  className={cn('flex items-center gap-1 rounded-md px-2.5 py-1 text-xs transition', size === k ? 'bg-white text-slate-900 shadow' : 'text-slate-300 hover:bg-white/10')}>
                  <Icon className="h-3.5 w-3.5" /><span className="hidden sm:inline">{label}</span>
                </button>
              ))}
            </div>
          </div>
          <div className={cn('grid gap-5', grid)}>
            {slides.map((s, i) => {
              const edited = !!edits[s.id] && Object.keys(edits[s.id]).some((k) => k !== 'on');
              return (
                <div key={s.id} className={cn('group relative rounded-xl bg-white/5 p-2 ring-1 ring-white/10 transition duration-200',
                  s.on ? 'hover:-translate-y-1 hover:bg-white/10 hover:shadow-2xl hover:ring-white/30' : 'opacity-45')}>
                  <button type="button" onClick={() => setOpen(s.id)} className="relative block w-full overflow-hidden rounded-lg text-left shadow-lg ring-1 ring-black/20" aria-label={`${tx('Edit slide')} ${s.label}`}>
                    <div className={cn(!s.on && 'grayscale')}><ScaledSlide slide={s} n={numbers[i]} /></div>
                    <span className="absolute right-2 top-2 flex gap-1">
                      {edited && <span className="rounded-full bg-amber-400 px-2 py-0.5 text-[10px] font-semibold text-amber-950 shadow">{tx('edited')}</span>}
                      {s.kind === 'custom' && <span className="rounded-full bg-sky-400 px-2 py-0.5 text-[10px] font-semibold text-sky-950 shadow">{tx('added')}</span>}
                    </span>
                    <span className="absolute inset-0 hidden items-center justify-center bg-slate-950/0 transition group-hover:flex group-hover:bg-slate-950/35">
                      <span className="flex items-center gap-1.5 rounded-full bg-white px-4 py-1.5 text-xs font-semibold text-slate-900 shadow-lg"><Pencil className="h-3.5 w-3.5" />{tx('Edit')}</span>
                    </span>
                  </button>
                  <div className="mt-2 flex items-center gap-2 px-1 text-slate-100">
                    <span className="flex h-6 min-w-6 items-center justify-center rounded-md px-1.5 text-xs font-bold text-white shadow" style={{ background: s.on ? `#${c.blue}` : '#475569' }}>{numbers[i] ?? '—'}</span>
                    <span className="min-w-0 flex-1 truncate text-sm font-medium" title={s.label}>{s.label}</span>
                    <button type="button" title={tx('Add a slide after this one')} aria-label={tx('Add a slide after this one')} onClick={() => setAdding(s.id)}
                      className={cn('rounded-md p-1 text-slate-400 transition hover:bg-white/10 hover:text-white', size === 'sm' && 'hidden group-hover:block')}><AddIcon className="h-4 w-4" /></button>
                    <label className="relative inline-flex cursor-pointer items-center" title={s.on ? tx('Included') : tx('Left out')}>
                      <input type="checkbox" className="peer sr-only" checked={s.on} aria-label={`${tx('Include')} ${s.label}`} onChange={(e) => patch(s.id, { on: e.target.checked })} />
                      <span className="h-5 w-9 rounded-full bg-slate-600 transition peer-checked:bg-emerald-500 peer-focus-visible:ring-2 peer-focus-visible:ring-white/60" />
                      <span className="absolute left-0.5 top-0.5 h-4 w-4 rounded-full bg-white shadow transition peer-checked:translate-x-4" />
                    </label>
                  </div>
                </div>
              );
            })}
            {!data && !current.error && Array.from({ length: 8 }, (_, i) => <div key={i} className="aspect-video animate-pulse rounded-xl bg-white/10" />)}
          </div>
        </section>
      </div>

      <SlideEditor
        slide={openIndex >= 0 ? slides[openIndex] : null}
        n={openIndex >= 0 ? numbers[openIndex] : null}
        edited={!!open && !!edits[open]}
        org={data?.organization.name ?? ''}
        onChange={(p) => open && patch(open, p)}
        onReset={() => open && reset(open)}
        onDelete={open && isExtra(open) ? () => removeSlide(open) : undefined}
        onClose={() => setOpen(null)}
        onPrev={openIndex > 0 ? () => setOpen(slides[openIndex - 1].id) : undefined}
        onNext={openIndex >= 0 && openIndex < slides.length - 1 ? () => setOpen(slides[openIndex + 1].id) : undefined}
      />

      <AddSlideDialog key={adding ?? 'closed'} open={adding !== null} slides={slides} defaultAfter={adding ?? ''} onClose={() => setAdding(null)} onAdd={addSlide} />
      <DeckChatGptDialog open={askDeck} slides={slides} org={data?.organization.name ?? ''} onClose={() => setAskDeck(false)} onApply={applyDeck} />
    </div>
    </LookProvider>
  );
}

/** A titled card of the side panel. */
function Panel({ icon, title, children }: { icon: ReactNode; title: string; children: ReactNode }) {
  return (
    <div className="space-y-3 rounded-2xl border bg-card p-4 shadow-sm">
      <h2 className="flex items-center gap-2 text-sm font-semibold"><span className="flex h-7 w-7 items-center justify-center rounded-lg bg-primary/10 text-primary">{icon}</span>{title}</h2>
      {children}
    </div>
  );
}
