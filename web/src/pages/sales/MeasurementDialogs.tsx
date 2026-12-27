import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { Trash2 } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { PRODUCT_PICKER_PANEL, SearchableSelect } from '@/components/ui/searchable-select';
import { useProductOptions } from '@/features/crm/suite-api';
import { useProductSizing } from '@/features/products/sizing';
import { VariantSelect } from '@/features/products/variant-select';
import { useProductVariantOptions } from '@/features/products/variants-api';
import {
  measurementApi, thicknessText, toEdit, useCustomerMatches, useSheetMutation, variantOfThickness, type MeasureGroup, type MeasureSheet, type Thickness,
} from '@/features/sales/measurements-api';
import { complete, editRow, num, rowRun, type EditGroup, type RunSide } from '@/features/sales/measurement-math';
import { apiErrorMessage, notifyApiError } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useAuthStore } from '@/stores/auth.store';
import { PartnerCreateDialog } from '@/pages/partners/PartnerCreateDialog';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { Field } from '@/pages/crm/crm-ui';
import { qty } from './MeasurementGrid';

const WIDE = 'max-h-[90vh] w-[calc(100vw-2rem)] max-w-3xl overflow-y-auto';

/** A question to the person who measured, about the whole sheet or some of its rows. It opens a new version. */
export function SendBackDialog({ sheet, busy, onClose, onSend }: { sheet: MeasureSheet; busy: boolean; onClose: () => void; onSend: (question: string, rowIds: string[]) => void }) {
  const [question, setQuestion] = useState('');
  const [picked, setPicked] = useState<string[]>([]);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className={WIDE}>
        <DialogHeader>
          <DialogTitle>{tx('Send back with a question')}</DialogTitle>
          <DialogDescription>{tx('{{name}} gets the question and can correct the sizes. The submitted version stays as it is.', { name: sheet.technicianName ?? '' })}</DialogDescription>
        </DialogHeader>
        <Field label={tx('What has to be checked?')}><Textarea rows={3} maxLength={500} value={question} onChange={(e) => setQuestion(e.target.value)} /></Field>
        <p className="text-sm font-medium">{tx('Which rows? Leave empty for the whole sheet.')}</p>
        <div className="max-h-72 space-y-2 overflow-y-auto rounded-md border p-2 text-sm">
          {sheet.version!.groups.map((g) => (
            <div key={g.id}><b>{g.name}</b>
              <div className="grid gap-x-4 sm:grid-cols-2">{g.rows.map((r, i) => (
                <label key={r.id} className="flex items-center gap-2 py-0.5 tabular-nums">
                  <input type="checkbox" checked={picked.includes(r.id!)} onChange={(e) => setPicked((p) => (e.target.checked ? [...p, r.id!] : p.filter((x) => x !== r.id)))} />
                  {i + 1}. <span dir="ltr">{r.sideA} × {r.sideB} · {r.pieces}</span> {r.label}
                </label>
              ))}</div>
            </div>
          ))}
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={busy || !question.trim()} onClick={() => onSend(question.trim(), picked)}>{tx('Send back')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Skirting along chosen rows: pick, preview, change, add. Nothing is added by itself. */
export function SkirtingDialog({ sheet, onClose, onAdd }: { sheet: MeasureSheet; onClose: () => void; onAdd: (groups: EditGroup[]) => void }) {
  const version = sheet.version!;
  const unit = version.unit;
  const sources = version.groups.map((g) => ({ ...g, rows: g.rows.filter((r) => !r.sourceRowId) })).filter((g) => g.rows.length && !/skirting/i.test(g.name));
  const [picked, setPicked] = useState(() => new Set(sources.flatMap((g) => g.rows.filter((r) => r.runSide && !/riser/i.test(r.label ?? '')).map((r) => r.id!))));
  const [width, setWidth] = useState(unit === 'm' ? '0.15' : unit === 'cm' ? '15' : '150');
  const [preview, setPreview] = useState<EditGroup[] | null>(null);
  const [busy, setBusy] = useState(false);
  const toggle = (ids: string[], on: boolean) => setPicked((p) => { const n = new Set(p); ids.forEach((i) => (on ? n.add(i) : n.delete(i))); return n; });
  const load = async () => {
    setBusy(true);
    try { setPreview(toEdit((await measurementApi.skirting(sheet.id, [...picked], num(width) ?? 0)).groups)); }
    catch (e) { notifyApiError(e, tx('Could not make the skirting')); }
    finally { setBusy(false); }
  };
  const rows = (preview ?? []).flatMap((g) => g.rows);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className={WIDE}>
        <DialogHeader>
          <DialogTitle>{tx('Add skirting')}</DialogTitle>
          <DialogDescription>{preview ? tx('Change or remove what is not right, then add it to the sheet.') : tx('Choose the rows that get skirting along their running side. Risers are left out.')}</DialogDescription>
        </DialogHeader>
        {!preview && <>
          <Field label={`${tx('Skirting width')} (${unit})`} className="max-w-[200px]"><Input inputMode="decimal" value={width} onChange={(e) => setWidth(e.target.value)} /></Field>
          {sources.length === 0 && <p className="text-sm text-muted-foreground">{tx('There are no rows to follow.')}</p>}
          {sources.map((g) => (
            <div key={g.id} className="rounded-lg border">
              <label className="flex items-center gap-2 border-b bg-muted/40 px-3 py-1.5 text-sm font-semibold">
                <input type="checkbox" checked={g.rows.filter((r) => r.runSide).every((r) => picked.has(r.id!))} onChange={(e) => toggle(g.rows.filter((r) => r.runSide).map((r) => r.id!), e.target.checked)} />{g.name}
              </label>
              <div className="grid gap-x-4 px-3 py-2 sm:grid-cols-2">
                {g.rows.map((r) => (
                  <label key={r.id} className="flex items-center gap-2 py-0.5 text-sm">
                    <input type="checkbox" disabled={!r.runSide} checked={picked.has(r.id!)} onChange={(e) => toggle([r.id!], e.target.checked)} />
                    <span className="tabular-nums">{r.sideA} × {r.sideB}</span> · {r.pieces} {tx('pcs')} {r.label}
                    {!r.runSide && <span className="text-xs text-amber-700">{tx('choose its running side first')}</span>}
                  </label>
                ))}
              </div>
            </div>
          ))}
        </>}
        {preview?.map((g, gi) => (
          <div key={g.key} className="space-y-1.5 rounded-lg border p-3">
            <Input className="h-8 max-w-xs font-semibold" aria-label={tx('Group name')} value={g.name} onChange={(e) => setPreview((p) => p!.map((x, i) => (i === gi ? { ...x, name: e.target.value } : x)))} />
            {g.rows.map((r) => {
              const set = (p: Parameters<typeof editRow>[1]) => setPreview((all) => all!.map((x, i) => (i === gi ? { ...x, rows: x.rows.map((y) => (y.key === r.key ? editRow(y, p) : y)) } : x)));
              return (
                <div key={r.key} className="flex items-center gap-2 text-sm">
                  <Input className="h-8 w-24" inputMode="decimal" aria-label={tx('1st side')} value={r.sideA} onChange={(e) => set({ sideA: e.target.value })} />×
                  <Input className="h-8 w-24" inputMode="decimal" aria-label={tx('2nd side')} value={r.sideB} onChange={(e) => set({ sideB: e.target.value })} />
                  <Input className="h-8 w-16" inputMode="numeric" aria-label={tx('Pieces')} value={r.pieces} onChange={(e) => set({ pieces: e.target.value })} />{tx('pcs')}
                  <span className="text-muted-foreground">{r.label}</span>
                  <Button variant="ghost" size="icon" className="ml-auto h-7 w-7" aria-label={tx('Remove row')} onClick={() => setPreview((all) => all!.map((x, i) => (i === gi ? { ...x, rows: x.rows.filter((y) => y.key !== r.key) } : x)))}><Trash2 className="h-3.5 w-3.5" /></Button>
                </div>
              );
            })}
          </div>
        ))}
        {preview && <p className="text-sm font-medium">{rows.length} {tx('rows')} · {qty(rows.reduce((n, r) => n + rowRun(unit, r), 0))} m</p>}
        <DialogFooter className="gap-2">
          <Button variant="outline" onClick={() => (preview ? setPreview(null) : onClose())}>{tx('Back')}</Button>
          {preview ? <Button disabled={!rows.length || !rows.every(complete)} onClick={() => onAdd(preview.filter((g) => g.rows.length))}>{tx('Add to the sheet')}</Button>
            : <Button disabled={busy || !picked.size || !(num(width) ?? 0)} onClick={() => void load()}>{tx('Preview')}</Button>}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

/** Link the customer of a sheet that only has a name: a suggestion, any customer, or a new one. */
export function CustomerDialog({ sheet, onClose }: { sheet: MeasureSheet; onClose: () => void }) {
  const matches = useCustomerMatches(sheet.id, true);
  const canCreate = useAuthStore((s) => s.hasPermission(PERMISSIONS.partners.create));
  const [picked, setPicked] = useState({ id: sheet.partnerId ?? '', name: sheet.partnerName ?? '' });
  const [creating, setCreating] = useState(false);
  const link = useSheetMutation((id: string) => measurementApi.act(sheet.id, 'customer', { revision: sheet.revision, partnerId: id }));
  const save = async () => {
    try { await link.mutateAsync(picked.id); toast.success(tx('Customer linked')); onClose(); }
    catch (e) { notifyApiError(e, tx('Could not link the customer')); }
  };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{tx('Link the customer')}</DialogTitle>
          <DialogDescription>{tx('Written on site')}: {[sheet.prospectName, sheet.prospectPhone].filter(Boolean).join(' · ') || '—'}</DialogDescription>
        </DialogHeader>
        {(matches.data ?? []).length > 0 && (
          <div className="space-y-1">
            <p className="text-sm font-medium">{tx('Customers with this phone or name')}</p>
            {matches.data!.map((m) => (
              <button key={m.id} type="button" aria-pressed={picked.id === m.id} onClick={() => setPicked(m)}
                className={cn('block w-full rounded-md border px-3 py-1.5 text-left text-sm', picked.id === m.id && 'border-primary bg-primary/10')}>{m.name} <span className="text-muted-foreground">{[m.code, m.phone].filter(Boolean).join(' · ')}</span></button>
            ))}
          </div>
        )}
        <Field label={tx('Customer')}><PartnerPicker type="customer" value={picked.id} label={picked.name} onPick={(id, name) => setPicked({ id, name })} /></Field>
        <DialogFooter className="gap-2">
          {canCreate && <Button variant="outline" onClick={() => setCreating(true)}>{tx('New customer')}</Button>}
          <Button disabled={!picked.id || link.isPending} onClick={() => void save()}>{tx('Link')}</Button>
        </DialogFooter>
        <PartnerCreateDialog open={creating} onOpenChange={setCreating} onCreated={(c) => setPicked({ id: c.id, name: c.name })} />
      </DialogContent>
    </Dialog>
  );
}

interface Choice { skip: boolean; productId: string; variantId: string | null; billBy: 'area' | 'length'; runSides: Record<string, RunSide> }

/** What each group is made of and how it is billed; the server prices it and makes the draft quotation. */
export function QuoteDialog({ sheet, onClose }: { sheet: MeasureSheet; onClose: () => void }) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const groups = sheet.version!.groups;
  const live = (sheet.quotations ?? []).filter((q) => q.live);
  const [choices, setChoices] = useState<Record<string, Choice>>(() => Object.fromEntries(groups.map((g) => [g.id!, {
    // The stone chosen on site, for sales to look at and change; skirting is another product
    skip: false, productId: /skirting/i.test(g.name) ? '' : sheet.stoneProductId ?? '', variantId: null, billBy: /skirting/i.test(g.name) ? 'length' : 'area', runSides: {},
  } as Choice])));
  const [name, setName] = useState('');
  const [printSizes, setPrintSizes] = useState(true);
  const [busy, setBusy] = useState(false);
  // One key per choice of products: pressing twice, or again after a lost answer, gives the same quotation.
  const keys = useRef(new Map<string, string>());
  const set = (id: string, p: Partial<Choice>) => setChoices((c) => ({ ...c, [id]: { ...c[id], ...p } }));
  const openSides = (g: MeasureGroup) => (choices[g.id!].skip || choices[g.id!].billBy !== 'length' ? []
    : g.rows.filter((r) => !r.runSide && !choices[g.id!].runSides[r.id!]));
  const ready = groups.some((g) => !choices[g.id!].skip) && groups.every((g) => choices[g.id!].skip || (choices[g.id!].productId && !openSides(g).length))
    && (!live.length || !!name.trim());
  const create = async () => {
    const body = {
      revision: sheet.revision, printSizes, ...(name.trim() ? { alternativeName: name.trim() } : {}), ...(live.length ? { alternative: true } : {}),
      groups: groups.map((g) => { const c = choices[g.id!]; return c.skip ? { groupId: g.id, skip: true }
        : { groupId: g.id, productId: c.productId, ...(c.variantId ? { variantId: c.variantId } : {}), billBy: c.billBy, ...(c.billBy === 'length' ? { runSides: c.runSides } : {}) }; }),
    };
    const content = JSON.stringify(body);
    if (!keys.current.has(content)) keys.current.set(content, crypto.randomUUID());
    setBusy(true);
    try {
      const q = await measurementApi.quote(sheet.id, body, keys.current.get(content)!);
      void qc.invalidateQueries({ queryKey: ['measurements'] });
      void qc.invalidateQueries({ queryKey: ['crm-suite'] });
      toast.success(`${tx('Draft quotation')} ${q.number}`);
      navigate(`/sales/quotations/${q.id}`);
    } catch (e) {
      const status = (e as { response?: { status?: number } }).response?.status;
      if (status === 409) void qc.invalidateQueries({ queryKey: ['measurements'] });
      toast.error(apiErrorMessage(e, tx('Could not make the quotation')));
    } finally { setBusy(false); }
  };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className={WIDE}>
        <DialogHeader>
          <DialogTitle>{tx('Create quotation')}</DialogTitle>
          <DialogDescription>{tx('Each group becomes one line with its total. Prices follow the customer’s price rules.')}</DialogDescription>
          {(sheet.stone || sheet.thickness) && <p className={cn('text-sm font-medium', sheet.thickness === 'unsure' && 'text-amber-800 dark:text-amber-300')}>{[sheet.stone && `${tx('Stone wanted')}: ${sheet.stone}`, sheet.thickness && `${tx('Thickness')}: ${thicknessText(sheet.thickness)}`].filter(Boolean).join(' · ')}</p>}
        </DialogHeader>
        {live.length > 0 && (
          <div className="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900 dark:bg-transparent dark:text-amber-300">
            <p className="font-semibold">{tx('These measurements already have a quotation')}: {live.map((q) => q.number + (q.alternativeName ? ` (${q.alternativeName})` : '')).join(', ')}</p>
            <p>{tx('Go on only for another offer, for example in another stone, and give it a name.')}</p>
          </div>
        )}
        {groups.map((g) => <GroupChoice key={g.id} group={g} unit={sheet.version!.unit} choice={choices[g.id!]} stoneId={sheet.stoneProductId} thickness={sheet.thickness} onChange={(p) => set(g.id!, p)} />)}
        <Field label={live.length ? tx('Name of this alternative') : tx('Name (optional)')}><Input maxLength={60} value={name} placeholder={tx('e.g. Royal Red')} onChange={(e) => setName(e.target.value)} /></Field>
        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={printSizes} onChange={(e) => setPrintSizes(e.target.checked)} />{tx('Print the size list after the quotation')}</label>
        <DialogFooter className="gap-2">
          <Button variant="outline" onClick={onClose}>{tx('Back')}</Button>
          <Button disabled={!ready || busy} onClick={() => void create()}>{tx('Create quotation')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function GroupChoice({ group, unit, choice, stoneId, thickness, onChange }: { group: MeasureGroup; unit: string; choice: Choice; stoneId: string | null; thickness: Thickness | null; onChange: (p: Partial<Choice>) => void }) {
  const products = useProductOptions();
  const sizing = useProductSizing(choice.productId || undefined).data;
  const mode = sizing?.sizingMode;
  // The thickness measured on site picks the variant once, when exactly one says it; a choice made by hand stays
  const variants = useProductVariantOptions(choice.productId || undefined).data;
  const filled = useRef('');
  useEffect(() => {
    if (!variants || !choice.productId || choice.productId !== stoneId || filled.current === choice.productId) return;
    filled.current = choice.productId;
    const id = variantOfThickness(variants, thickness);
    if (id && !choice.variantId) onChange({ variantId: id });
  }, [variants, choice.productId, choice.variantId, stoneId, thickness, onChange]);
  const wrong = !!choice.productId && !!sizing && mode !== choice.billBy;
  const factor = unit === 'cm' ? 0.01 : unit === 'mm' ? 0.001 : 1;
  const run = group.rows.reduce((n, r) => n + r.pieces * factor * ((r.runSide ?? choice.runSides[r.id!]) === 'b' ? r.sideB : r.sideA), 0);
  const ask = group.rows.filter((r) => !r.runSide);
  return (
    <div className={cn('space-y-3 rounded-lg border p-3', choice.skip && 'opacity-60')}>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <span className="font-semibold">{group.name}</span>
        <span className="text-xs text-muted-foreground">{group.totals.rows} {tx('rows')} · {group.totals.pieces} {tx('pcs')} · {qty(group.totals.area)} m² · {qty(run)} m</span>
        <label className="ml-auto flex items-center gap-1.5 text-sm"><input type="checkbox" checked={choice.skip} onChange={(e) => onChange({ skip: e.target.checked })} />{tx('Leave out')}</label>
      </div>
      {!choice.skip && <>
        <div className="grid gap-3 sm:grid-cols-[1fr_auto]">
          <div className="space-y-2">
            <SearchableSelect value={choice.productId} onValueChange={(productId) => onChange({ productId, variantId: null })} placeholder={tx('Choose the product')} contentClassName={PRODUCT_PICKER_PANEL}
              options={(products.data ?? []).map((p) => ({ value: p.id, label: p.name, code: p.code ?? undefined }))} loading={products.isLoading} />
            {choice.productId && <VariantSelect productId={choice.productId} value={choice.variantId} onChange={(variantId) => onChange({ variantId })} />}
          </div>
          <div className="inline-flex h-9 overflow-hidden rounded-md border text-sm" role="group" aria-label={tx('Billed')}>
            {(['area', 'length'] as const).map((b) => (
              <button key={b} type="button" aria-pressed={choice.billBy === b} onClick={() => onChange({ billBy: b })}
                className={cn('px-3', b === 'length' && 'border-l', choice.billBy === b ? 'bg-primary/15 font-semibold text-primary' : 'text-muted-foreground')}>{b === 'area' ? tx('Per m²') : tx('Per metre')}</button>
            ))}
          </div>
        </div>
        {wrong && <p className="text-sm text-rose-700 dark:text-rose-300">{!mode ? tx('This product is not sold by size.') : mode === 'length' ? tx('This product is sold per metre.') : mode === 'area' ? tx('This product is sold per m².') : tx('This product is sold by volume.')}</p>}
        {choice.billBy === 'length' && ask.length > 0 && (
          <div className="space-y-1 text-sm">
            <p className="font-medium text-amber-800 dark:text-amber-300">{tx('Which side is the length?')}</p>
            {ask.map((r) => (
              <div key={r.id} className="flex items-center gap-2">
                <span className="tabular-nums">{r.sideA} × {r.sideB}</span> {r.label}
                {(['a', 'b'] as const).map((s) => (
                  <button key={s} type="button" aria-pressed={choice.runSides[r.id!] === s} onClick={() => onChange({ runSides: { ...choice.runSides, [r.id!]: s } })}
                    className={cn('rounded border px-2 py-0.5 tabular-nums', choice.runSides[r.id!] === s ? 'border-primary bg-primary/10 text-primary' : 'border-amber-400')}>{s === 'a' ? r.sideA : r.sideB} {unit}</button>
                ))}
              </div>
            ))}
          </div>
        )}
      </>}
    </div>
  );
}
