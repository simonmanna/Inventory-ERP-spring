import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { ClipboardPaste, FileText, ImagePlus, Plus, X } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { Textarea } from '@/components/ui/textarea';
import { StatusPill } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import {
  measurementApi, newKey, sheetStage, thicknessText, toEdit, useMeasurement, useMeasurementPeople, useMeasurementVersions, useSheetMutation,
  type MeasureSheet, type ParsedText,
} from '@/features/sales/measurements-api';
import { complete, emptyRow, guessed, num, piecesOf, totals, type EditGroup, type SheetUnit } from '@/features/sales/measurement-math';
import { notifyApiError } from '@/lib/api-error';
import { date, dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { Field, QuoteStatusPill } from '@/pages/crm/crm-ui';
import type { QuoteStatus } from '@/features/crm/suite-api';
import { MeasurementGrid, blankRow, qty } from './MeasurementGrid';
import { CustomerDialog, QuoteDialog, SendBackDialog, SkirtingDialog } from './MeasurementDialogs';

const SELECT = 'h-9 w-full rounded-md border bg-background px-2 text-sm';
const HEADER = { prospectName: '', prospectPhone: '', siteText: '', stone: '', thickness: '', instructions: '', notes: '', plannedDate: '' };
const PHOTO_BYTES = 10 * 1024 * 1024;

/** One measurement job: paste or type the sizes, answer what is open, submit, and quote (ADR-S111). */
export function MeasurementSheetPage() {
  const { id: routeId } = useParams();
  const id = routeId === 'new' ? undefined : routeId;
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const has = useAuthStore((s) => s.hasPermission);
  const canWrite = has(PERMISSIONS.sales.measurementWrite);
  const canAssign = has(PERMISSIONS.sales.measurementAssign);
  const canLink = has(PERMISSIONS.sales.measurementQuote);
  const canQuote = canLink && has(PERMISSIONS.sales.quotationWrite);
  const sales = canAssign || canLink;
  const { data: sheet, isLoading, isError, refetch } = useMeasurement(id);
  const people = useMeasurementPeople(canWrite).data;
  const { ask, dialog: askDialog } = useAsk();

  // The client chooses the id of a new sheet once, so a repeated request finds the first one.
  const newId = useRef(crypto.randomUUID());
  const [head, setHead] = useState(HEADER);
  const [partner, setPartner] = useState({ id: params.get('partnerId') ?? '', name: params.get('partnerName') ?? '' });
  const [who, setWho] = useState({ technicianId: '', salespersonId: '' });
  const [unit, setUnit] = useState<SheetUnit>('m');
  const [groups, setGroups] = useState<EditGroup[]>([]);
  const [original, setOriginal] = useState('');
  const [dirty, setDirty] = useState(false);
  const [paste, setPaste] = useState('');
  const [parsed, setParsed] = useState<ParsedText | null>(null);
  const [busy, setBusy] = useState(false);
  const [open, setOpen] = useState<'skirting' | 'customer' | 'quote' | 'back' | null>(null);
  const [answer, setAnswer] = useState('');
  const [history, setHistory] = useState(false);
  const versions = useMeasurementVersions(id, history);

  // Take over what the server has: on opening and after each save. Unsaved edits are never replaced by a reload.
  const shown = useRef('');
  const take = (s: MeasureSheet) => {
    shown.current = `${s.id}:${s.revision}`;
    setHead({ prospectName: s.prospectName ?? '', prospectPhone: s.prospectPhone ?? '', siteText: s.siteText ?? '', stone: s.stone ?? '', thickness: s.thickness ?? '', instructions: s.instructions ?? '', notes: s.notes ?? '', plannedDate: s.plannedDate?.slice(0, 10) ?? '' });
    setPartner({ id: s.partnerId ?? '', name: s.partnerName ?? '' });
    setWho({ technicianId: s.technicianId ?? '', salespersonId: s.salespersonId ?? '' });
    setUnit(s.version!.unit); setGroups(toEdit(s.version!.groups)); setOriginal(s.version!.originalText ?? ''); setDirty(false);
    if (!s.sentBack) setAnswer('');
  };
  useEffect(() => {
    if (sheet?.version && !dirty && shown.current !== `${sheet.id}:${sheet.revision}`) take(sheet);
  }, [sheet, dirty]);
  useEffect(() => {
    if (!dirty) return undefined;
    const stop = (e: BeforeUnloadEvent) => { e.preventDefault(); };
    window.addEventListener('beforeunload', stop);
    return () => window.removeEventListener('beforeunload', stop);
  }, [dirty]);

  const readOnly = !canWrite || (!!sheet && sheet.status !== 'draft');
  const t = useMemo(() => totals(unit, groups), [unit, groups]);
  const change = (next: EditGroup[]) => { setGroups(next); setDirty(true); };
  const setField = (k: keyof typeof HEADER, v: string) => { setHead((h) => ({ ...h, [k]: v })); setDirty(true); };

  const body = () => ({
    ...head, plannedDate: head.plannedDate || null, ...(sales ? { partnerId: partner.id || null } : {}), unit, originalText: original || null,
    groups: groups.map((g) => ({
      id: g.id, name: g.name.trim(),
      rows: g.rows.filter((r) => !emptyRow(r)).map((r) => ({
        id: r.id ?? r.key, sideA: num(r.sideA), sideB: num(r.sideB), pieces: r.pieces.trim() ? piecesOf(r) : null, piecesSource: r.piecesSource, runSide: r.runSide,
        label: r.label || null, originalText: r.originalText, acknowledged: r.acknowledged, acknowledgedAt: r.acknowledgedAt, sourceRowId: r.sourceRowId,
      })),
    })),
  });
  const create = useSheetMutation(measurementApi.create);
  const update = useSheetMutation((b: Record<string, unknown>) => measurementApi.update(id!, b));

  /** Save what is on the screen; the saved sheet, or null when it did not work (nothing on the screen is lost). */
  const save = async (): Promise<MeasureSheet | null> => {
    if (groups.some((g) => g.rows.some((r) => !emptyRow(r) && !complete(r)))) { toast.error(tx('Some rows have no usable size or pieces')); return null; }
    if (groups.some((g) => !g.name.trim())) { toast.error(tx('Every group needs a name')); return null; }
    if (!partner.id && !head.prospectName.trim()) { toast.error(tx('Choose the customer or write their name')); return null; }
    setBusy(true);
    try {
      let s: MeasureSheet;
      if (sheet) s = await update.mutateAsync({ ...body(), revision: sheet.revision });
      else {
        const dealId = params.get('dealId');
        s = await create.mutateAsync({ ...body(), id: newId.current, ...(dealId ? { dealId } : {}), ...(who.salespersonId ? { salespersonId: who.salespersonId } : {}),
          ...(canAssign && who.technicianId ? { technicianId: who.technicianId } : {}) });
      }
      take(s);
      if (!sheet) navigate(`/sales/measurements/${s.id}`, { replace: true });
      toast.success(tx('Saved'));
      return s;
    } catch (e) { notifyApiError(e, tx('Could not save')); return null; } finally { setBusy(false); }
  };

  /** A step on the saved sheet; unsaved edits are saved first. */
  const act = async (action: Parameters<typeof measurementApi.act>[1], more: Record<string, unknown>, done: string) => {
    const s = dirty ? await save() : sheet;
    if (!s) return;
    setBusy(true);
    try {
      const after = await measurementApi.act(s.id, action, { revision: s.revision, ...more });
      qc.setQueryData(['measurements', 'sheet', s.id], after);
      void qc.invalidateQueries({ queryKey: ['measurements', 'list'] });
      void qc.invalidateQueries({ queryKey: ['measurements', 'versions', s.id] });
      take(after);
      toast.success(done);
    } catch (e) { notifyApiError(e, tx('Action failed')); } finally { setBusy(false); }
  };

  const read = async (as?: SheetUnit) => {
    setBusy(true);
    try {
      // Rows already on the sheet decide the unit: one sheet has one unit.
      const p = await measurementApi.parse(paste, as ?? (groups.some((g) => g.rows.some((r) => !emptyRow(r))) ? unit : undefined));
      setParsed(p);
    } catch (e) { notifyApiError(e, tx('Could not read the text')); } finally { setBusy(false); }
  };
  const addParsed = () => {
    if (!parsed) return;
    setUnit(parsed.unit);
    change([...groups.filter((g) => g.rows.some((r) => !emptyRow(r))), ...toEdit(parsed.groups)]);
    setOriginal((o) => (o ? `${o}\n${paste}` : paste));
    if (!partner.id) setHead((h) => ({ ...h, prospectName: h.prospectName || (parsed.customerName ?? ''), prospectPhone: h.prospectPhone || (parsed.customerPhone ?? '') }));
    setParsed(null); setPaste('');
  };
  const addPhotos = async (files: FileList | null) => {
    if (!sheet || !files) return;
    for (const f of Array.from(files)) {
      if (f.size > PHOTO_BYTES) { toast.error(`${f.name}: ${tx('a photo can be 10 MB')}`); continue; }
      try { qc.setQueryData(['measurements', 'sheet', sheet.id], await measurementApi.addPhoto(sheet.id, f)); }
      catch (e) { notifyApiError(e, tx('Could not add the photo')); }
    }
  };
  const reload = async () => {
    if (dirty && (await ask({ title: tx('Reload the sheet?'), description: tx('What you changed and did not save is lost.'), destructive: true, confirmLabel: tx('Reload') })) === null) return;
    setDirty(false); shown.current = '';
    const r = await refetch();
    if (r.data?.version) take(r.data);
  };

  if (id && isLoading) return <Skeleton className="h-96 w-full" />;
  if (id && (isError || !sheet)) return <p className="text-sm text-muted-foreground">{tx('Measurement not found.')}</p>;
  const stage = sheet && sheetStage(sheet);
  const text = (k: keyof typeof HEADER, label: string, type = 'text') => (
    <Field label={label}><Input type={type} disabled={readOnly} value={head[k]} onChange={(e) => setField(k, e.target.value)} /></Field>
  );

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-3">
        <div className="text-sm">
          <Link to="/sales/measurements" className="font-medium text-primary hover:underline">{tx('Site Measurements')}</Link>
          <span className="mx-1.5 text-muted-foreground">/</span><span className="font-semibold">{sheet?.number ?? tx('New')}</span>
          {sheet && sheet.versionNo > 1 && <span className="ml-1 text-xs text-muted-foreground">{tx('version')} {sheet.versionNo}</span>}
        </div>
        {stage && <StatusPill tone={stage.tone}>{stage.label}</StatusPill>}
        <div className="ml-auto flex flex-wrap gap-2">
          {!readOnly && <Button disabled={busy} onClick={() => void save()}>{tx('Save')}</Button>}
          {sheet && !readOnly && <Button variant="secondary" disabled={busy || !t.rows || t.inferred > 0 || t.toCheck > 0} title={t.inferred > 0 || t.toCheck > 0 ? tx('Answer the amber rows first') : undefined}
            onClick={() => void act('submit', sheet.sentBack ? { answer: answer.trim() || null } : {}, tx('Submitted to sales'))}>{tx('Submit')}</Button>}
          {sheet?.status === 'submitted' && canQuote && (sheet.partnerId
            ? <Button disabled={busy} onClick={() => setOpen('quote')}><FileText className="mr-1.5 h-4 w-4" />{tx('Create quotation')}</Button>
            : <Button disabled={busy} onClick={() => setOpen('customer')}>{tx('Link the customer')}</Button>)}
          {sheet?.status === 'submitted' && canLink && sheet.technicianId && <Button variant="outline" disabled={busy} onClick={() => setOpen('back')}>{tx('Send back')}</Button>}
          {sheet?.status === 'submitted' && canWrite && <Button variant="outline" disabled={busy} onClick={async () => {
            const reason = await ask({ title: tx('Correct the measurements'), description: tx('This starts a new version. The submitted one stays as it is.'), label: tx('Why is it corrected?') });
            if (reason) void act('correct', { reason }, tx('New version in draft'));
          }}>{tx('Correct')}</Button>}
          {sheet?.status === 'draft' && sheet.versionNo > 1 && canWrite && (sales || !sheet.sentBack) && <Button variant="outline" disabled={busy} onClick={async () => {
            if ((await ask({ title: tx('Give up this correction?'), description: tx('The rows of this version are lost; the submitted version before it counts again.'), destructive: true, confirmLabel: tx('Give up') })) === null) return;
            setDirty(false); setBusy(true);
            try { const s = await measurementApi.act(sheet.id, 'discard-correction', { revision: sheet.revision }); qc.setQueryData(['measurements', 'sheet', s.id], s); take(s); }
            catch (e) { notifyApiError(e, tx('Action failed')); } finally { setBusy(false); }
          }}>{tx('Give up correction')}</Button>}
          {sheet && <Button variant="outline" disabled={busy} onClick={() => void reload()}>{tx('Reload')}</Button>}
          {sheet && sheet.status !== 'cancelled' && canWrite && <Button variant="ghost" className="text-destructive" disabled={busy} onClick={async () => {
            const reason = await ask({ title: tx('Cancel this job?'), description: tx('Quotations made from it stay as they are.'), label: tx('Reason'), destructive: true, confirmLabel: tx('Cancel job') });
            if (reason) void act('cancel', { reason }, tx('Cancelled'));
          }}>{tx('Cancel job')}</Button>}
        </div>
      </div>

      {sheet?.status === 'cancelled' && <p className="rounded-xl border p-3 text-sm"><b>{tx('Cancelled')}</b>: {sheet.cancelReason}</p>}
      {sheet?.version?.askedById && (
        <div className={`space-y-2 rounded-xl border p-3 text-sm ${sheet.sentBack ? 'border-amber-300 bg-amber-50 text-amber-950 dark:bg-transparent dark:text-amber-200' : ''}`}>
          <p><b>{tx('Question from {{name}}', { name: sheet.version.askedByName ?? '' })}</b>: {sheet.version.correctionReason}</p>
          {sheet.version.askedRows.length > 0 && <ul className="ml-4 list-disc tabular-nums">{sheet.version.askedRows.map((r) => <li key={`${r.group}-${r.row}`}>{r.group} {r.row}: <span dir="ltr">{r.sideA} × {r.sideB} · {r.pieces}</span> {r.label}</li>)}</ul>}
          {sheet.version.answer && <p><b>{tx('Answer')}</b>: {sheet.version.answer}</p>}
          {sheet.sentBack && canWrite && <Field label={tx('Answer')} hint={tx('Needed only when no size is changed. It is sent with Submit.')}><Textarea rows={2} maxLength={1000} value={answer} onChange={(e) => setAnswer(e.target.value)} /></Field>}
        </div>
      )}
      {sheet?.version?.correctionReason && !sheet.version.askedById && <p className="rounded-xl border p-3 text-sm"><b>{tx('Corrected because')}</b>: {sheet.version.correctionReason}</p>}

      <section className="grid gap-3 rounded-xl border bg-card p-4 shadow-sm md:grid-cols-3">
        {sales && (
          <Field label={tx('Customer')}>
            {readOnly ? <div className="flex items-center gap-2 text-sm"><span>{partner.name || '—'}</span>{canLink && sheet?.status === 'submitted' && <Button variant="link" size="sm" onClick={() => setOpen('customer')}>{partner.id ? tx('Change customer') : tx('Link the customer')}</Button>}</div>
              : <PartnerPicker type="customer" value={partner.id} label={partner.name} onPick={(pid, name) => { setPartner({ id: pid, name }); setDirty(true); }} />}
          </Field>
        )}
        {text('prospectName', sales ? tx('Name given on site') : tx('Customer name'))}
        {text('prospectPhone', tx('Phone'), 'tel')}
        {text('siteText', tx('Site'))}
        {text('stone', tx('Stone wanted'))}
        <Field label={tx('Thickness')}>
          <select className={SELECT} disabled={readOnly} value={head.thickness} onChange={(e) => setField('thickness', e.target.value)}>
            <option value="">—</option>
            {(['20', '30', 'unsure'] as const).map((v) => <option key={v} value={v}>{thicknessText(v)}</option>)}
          </select>
        </Field>
        {text('plannedDate', tx('Planned date'), 'date')}
        <Field label={tx('Who measures')}>
          {canAssign && sheet?.status !== 'cancelled' ? (
            <select className={SELECT} value={who.technicianId} disabled={busy} onChange={(e) => { const technicianId = e.target.value; if (sheet) void act('assign', { technicianId: technicianId || null }, tx('Assigned')); else setWho((w) => ({ ...w, technicianId })); }}>
              <option value="">{tx('Unassigned')}</option>
              {(people?.technicians ?? []).map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
            </select>
          ) : <p className="py-1.5 text-sm">{sheet ? sheet.technicianName ?? tx('Unassigned') : tx('You')}</p>}
        </Field>
        <Field label={tx('Who quotes')}>
          {(canAssign || (!sheet && canWrite)) && sheet?.status !== 'cancelled' ? (
            <select className={SELECT} value={who.salespersonId} disabled={busy} onChange={(e) => { const salespersonId = e.target.value; if (sheet) void act('assign', { salespersonId: salespersonId || null }, tx('Assigned')); else setWho((w) => ({ ...w, salespersonId })); }}>
              <option value="">{tx('Nobody yet')}</option>
              {(people?.salespeople ?? []).map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
            </select>
          ) : <p className="py-1.5 text-sm">{sheet?.salespersonName ?? '—'}</p>}
        </Field>
        <Field label={tx('Created by')}><p className="py-1.5 text-sm">{sheet ? `${sheet.createdByName ?? ''} · ${date(sheet.createdAt)}` : tx('You')}</p></Field>
        <Field label={tx('Instructions')} className="md:col-span-2"><Textarea rows={2} disabled={readOnly} value={head.instructions} onChange={(e) => setField('instructions', e.target.value)} /></Field>
        <Field label={tx('Notes')}><Textarea rows={2} disabled={readOnly} value={head.notes} onChange={(e) => setField('notes', e.target.value)} /></Field>
      </section>

      {!readOnly && (
        <section className="space-y-2 rounded-xl border bg-card p-4 shadow-sm">
          <Field label={tx('Paste a message with sizes')} hint={tx('For example 1.87 * 0.44 5pcs. A line without a size starts a new group.')}>
            <Textarea rows={paste ? 8 : 3} value={paste} onChange={(e) => { setPaste(e.target.value); setParsed(null); }} />
          </Field>
          {!parsed && <Button variant="secondary" disabled={busy || !paste.trim()} onClick={() => void read()}><ClipboardPaste className="mr-1.5 h-4 w-4" />{tx('Read the sizes')}</Button>}
          {parsed && (
            <div className="space-y-2 rounded-lg border p-3 text-sm">
              <p><b>{parsed.groups.reduce((n, g) => n + g.totals.rows, 0)}</b> {tx('rows')} · <b>{parsed.groups.reduce((n, g) => n + g.totals.pieces, 0)}</b> {tx('pcs')} · {parsed.groups.map((g) => `${g.name} (${g.totals.rows})`).join(', ')}</p>
              <div className="flex flex-wrap items-center gap-2">
                <span className={parsed.unitGuessed ? 'text-amber-800 dark:text-amber-300' : ''}>{parsed.unitGuessed ? tx('The message does not say the unit. Read as') : tx('Unit')}:</span>
                <select className="h-8 rounded-md border bg-background px-2" aria-label={tx('Unit')} value={parsed.unit} disabled={busy || groups.some((g) => g.rows.some((r) => !emptyRow(r)))} onChange={(e) => void read(e.target.value as SheetUnit)}>
                  <option value="m">{tx('metres')}</option><option value="cm">{tx('centimetres')}</option><option value="mm">{tx('millimetres')}</option>
                </select>
              </div>
              {parsed.unread.length > 0 && (
                <div className="rounded-md border border-rose-300 bg-rose-50 p-2 text-rose-900 dark:bg-transparent dark:text-rose-300">
                  <p className="font-semibold">{tx('These lines were not understood. Correct them above and read again, or type them in after adding.')}</p>
                  <ul className="ml-4 list-disc">{parsed.unread.map((u) => <li key={`${u.line}-${u.text}`}><code>{u.text}</code> <span className="text-xs">({tx('line')} {u.line}: {u.reason})</span></li>)}</ul>
                </div>
              )}
              <div className="flex gap-2">
                <Button disabled={!parsed.groups.length} onClick={async () => {
                  if (parsed.unread.length && (await ask({ title: tx('Add without the lines that were not understood?'), description: parsed.unread.map((u) => u.text).join(' · '), confirmLabel: tx('Add the others') })) === null) return;
                  addParsed();
                }}>{tx('Add to the sheet')}</Button>
                <Button variant="outline" onClick={() => setParsed(null)}>{tx('Back')}</Button>
              </div>
            </div>
          )}
        </section>
      )}

      {t.rows > 0 && (
        <div className="flex flex-wrap items-center gap-x-4 gap-y-2 rounded-xl border bg-card px-4 py-3 text-sm shadow-sm">
          <span data-testid="sheet-totals"><b>{t.rows}</b> {tx('rows')} · <b>{t.pieces}</b> {tx('pcs')} · <b>{qty(t.area)} m²</b></span>
          {t.inferred > 0 && <span className="flex items-center gap-2 text-amber-800 dark:text-amber-300">{t.inferred} {tx('rows without a number of pieces')}
            {!readOnly && <Button size="sm" variant="outline" className="border-amber-400" onClick={async () => {
              if ((await ask({ title: tx('Confirm the pieces?'), description: `${t.inferred} ${tx('rows have no number of pieces. Are they 1 piece each?')}`, confirmLabel: tx('Yes, 1 piece each') })) === null) return;
              change(groups.map((g) => ({ ...g, rows: g.rows.map((r) => (!emptyRow(r) && guessed(r) ? { ...r, pieces: r.pieces.trim() || '1', piecesSource: 'confirmed' as const } : r)) })));
            }}>{tx('Confirm all')}</Button>}</span>}
          {t.toCheck > 0 && <span className="text-amber-800 dark:text-amber-300">{t.toCheck} {tx('unusual rows to check')}</span>}
          {t.unchosen > 0 && <span className="text-muted-foreground">{t.unchosen} {tx('rows where the running side is open')}</span>}
        </div>
      )}

      {groups.map((g) => (
        <MeasurementGrid key={g.key} group={g} unit={unit} readOnly={readOnly} onChange={(n) => change(groups.map((x) => (x.key === g.key ? n : x)))}
          onRemove={async () => { if (g.rows.every(emptyRow) || (await ask({ title: tx('Remove this group?'), description: `${g.name}: ${g.rows.length} ${tx('rows')}`, destructive: true, confirmLabel: tx('Remove group') })) !== null) change(groups.filter((x) => x.key !== g.key)); }} />
      ))}
      {!readOnly && (
        <div className="flex flex-wrap items-center gap-2">
          <Button variant="outline" onClick={() => change([...groups, { key: newKey(), name: groups.length ? '' : tx('Steps'), rows: [blankRow()] }])}><Plus className="mr-1 h-4 w-4" />{tx('Add group')}</Button>
          <Button variant="outline" disabled={busy || !t.rows} onClick={async () => { if (!sheet || dirty) { if (!(await save())) return; } setOpen('skirting'); }}>{tx('Add skirting')}</Button>
          <label className="ml-auto flex items-center gap-2 text-sm">{tx('Sizes in')}
            <select className="h-9 rounded-md border bg-background px-2" value={unit} onChange={(e) => { setUnit(e.target.value as SheetUnit); setDirty(true); }}>
              <option value="m">{tx('metres')}</option><option value="cm">{tx('centimetres')}</option><option value="mm">{tx('millimetres')}</option>
            </select>
          </label>
        </div>
      )}

      {sheet && (
        <section className="space-y-2 rounded-xl border bg-card p-4 shadow-sm">
          <div className="flex items-center justify-between"><h2 className="font-semibold">{tx('Photos')}</h2>
            {!readOnly && <Button variant="outline" size="sm" asChild><label className="cursor-pointer"><ImagePlus className="mr-1.5 h-4 w-4" />{tx('Add photos')}
              <input type="file" className="sr-only" multiple accept="image/jpeg,image/png,image/webp" onChange={(e) => { void addPhotos(e.target.files); e.target.value = ''; }} /></label></Button>}
          </div>
          {!sheet.photos?.length && <p className="text-sm text-muted-foreground">{tx('No photos.')}</p>}
          <div className="flex flex-wrap gap-2">
            {sheet.photos?.map((p) => (
              <div key={p.id} className="relative">
                <a href={p.url} target="_blank" rel="noreferrer"><img src={p.url} alt={p.caption ?? tx('Photo of the site')} className="h-28 w-28 rounded-md border object-cover" loading="lazy" /></a>
                {!readOnly && p.versionId === sheet.version!.id && <button type="button" aria-label={tx('Remove photo')} className="absolute right-1 top-1 rounded-full bg-background/90 p-1 shadow" onClick={async () => {
                  if ((await ask({ title: tx('Remove this photo?'), destructive: true, confirmLabel: tx('Remove photo') })) === null) return;
                  try { qc.setQueryData(['measurements', 'sheet', sheet.id], await measurementApi.removePhoto(sheet.id, p.id)); } catch (e) { notifyApiError(e, tx('Action failed')); }
                }}><X className="h-3.5 w-3.5" /></button>}
              </div>
            ))}
          </div>
        </section>
      )}

      {sheet?.quotations && sheet.quotations.length > 0 && (
        <section className="rounded-xl border bg-card p-4 text-sm shadow-sm">
          <h2 className="mb-2 font-semibold">{tx('Quotations')}</h2>
          {sheet.quotations.map((q) => (
            <div key={q.id} className="flex items-center gap-3 py-1"><Link className="font-medium text-primary hover:underline" to={`/sales/quotations/${q.id}`}>{q.number}</Link>
              <span>{q.alternativeName}</span><span className="text-muted-foreground">{tx('version')} {q.versionNo}</span><QuoteStatusPill status={q.status as QuoteStatus} /></div>
          ))}
        </section>
      )}

      {sheet && (
        <section className="rounded-xl border bg-card p-4 text-sm shadow-sm">
          <button type="button" className="font-semibold" aria-expanded={history} onClick={() => setHistory((h) => !h)}>{tx('Versions')} ({sheet.versionNo})</button>
          {history && (versions.data ?? []).map((v) => (
            <details key={v.id} className="mt-2 rounded-md border p-2">
              <summary className="cursor-pointer">{tx('version')} {v.versionNo} · {v.totals.rows} {tx('rows')} · {v.totals.pieces} {tx('pcs')} · {qty(v.totals.area)} m² · {v.submittedAt ? `${tx('submitted')} ${dateTime(v.submittedAt)}` : tx('Draft')}{v.correctionReason && ` · ${v.askedById ? `${tx('Question from {{name}}', { name: v.askedByName ?? '' })}: ` : ''}${v.correctionReason}`}{v.answer && ` · ${tx('Answer')}: ${v.answer}`}</summary>
              {v.groups.map((g) => (
                <div key={g.id} className="mt-2"><b>{g.name}</b>
                  <ul className="columns-2 text-xs tabular-nums sm:columns-3">{g.rows.map((r) => <li key={r.id}>{r.sideA} × {r.sideB} · {r.pieces} {r.label}</li>)}</ul>
                </div>
              ))}
              {v.originalText && <pre className="mt-2 max-h-60 overflow-auto rounded bg-muted p-2 text-xs">{v.originalText}</pre>}
            </details>
          ))}
        </section>
      )}

      {open === 'back' && sheet?.version && <SendBackDialog sheet={sheet} busy={busy} onClose={() => setOpen(null)}
        onSend={(question, rowIds) => { setOpen(null); void act('send-back', { question, rowIds }, tx('Sent back')); }} />}
      {open === 'skirting' && sheet?.version && <SkirtingDialog sheet={sheet} onClose={() => setOpen(null)} onAdd={(g) => { change([...groups, ...g]); setOpen(null); }} />}
      {open === 'customer' && sheet && <CustomerDialog sheet={sheet} onClose={() => setOpen(null)} />}
      {open === 'quote' && sheet?.version && <QuoteDialog sheet={sheet} onClose={() => setOpen(null)} />}
      {askDialog}
    </div>
  );
}
