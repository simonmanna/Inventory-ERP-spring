import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { toast } from 'sonner';
import { BadgePercent, FileSignature, Trash2 } from 'lucide-react';
import { AddIcon } from '@/components/ui/add-icon';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { date, money } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { Field } from '@/pages/crm/crm-ui';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { ProductPicker } from '@/pages/fleet/dispatch/dispatch-ui';
import { RuleVariantSelect } from '@/features/products/variant-select';
import { localDay } from '@/lib/dates';

// ---- Types (ADR-S011 S9) ----

interface AgreementLine { id?: string; productId: string; productName?: string; variantId?: string | null; variantName?: string | null; contractQty: number; unitPrice: number; discountPercent?: number; minReleaseQty?: number; releasedQty?: number; balanceQty?: number; releasedPercent?: number }
interface Agreement {
  id: string; number: string; name: string; kind: string; status: string; partnerId: string; partnerName: string;
  startDate: string; endDate: string; allowOverRelease: boolean; notes: string | null; releases: number | Array<{ id: string; number: string; status: string; total: number }>;
  lines?: AgreementLine[]; contractValue?: number; releasedValue?: number;
}
interface Tier { from: number; rate: number; rateType: 'per_unit' | 'percent' }
interface Program { id: string; name: string; partnerId: string | null; partnerName: string | null; productId: string | null; productName: string | null; periodType: string; basis: string; startDate: string; endDate: string | null; tiers: Tier[]; status: string; accrued: number }
interface Accrual { id: string; programName: string; partnerName: string; periodStart: string; periodEnd: string; qualifyingQty: number; qualifyingValue: number; amount: number; rate: number; status: string; creditNoteNumber: string | null }

const sel = 'h-9 w-full rounded-md border bg-background px-2 text-sm';
const th = 'px-3 py-2';

function Tabs<T extends string>({ tabs, value, onChange }: { tabs: Array<[T, string]>; value: T; onChange: (t: T) => void }) {
  return (
    <div className="flex flex-wrap rounded-lg border bg-card p-0.5">
      {tabs.map(([k, l]) => <button key={k} onClick={() => onChange(k)} className={cn('rounded-md px-3 py-1.5 text-sm', value === k ? 'bg-primary text-primary-foreground' : 'hover:bg-muted')}>{l}</button>)}
    </div>
  );
}

function useSave<T>(fn: (v: T) => Promise<unknown>, done?: () => void) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['sales'] }); done?.(); },
    onError: (e) => toast.error(apiErrorMessage(e, tx('Could not save'))),
  });
}

// ---------------------------------------------------------------- agreements + rebates

/** Agreements and rebates (licence salesAgreements). */
export function AgreementsPage() {
  const [tab, setTab] = useState<'agreements' | 'rebates'>('agreements');
  return (
    <div className="space-y-4">
      <ListPageHeader icon={FileSignature} title={tx('Agreements & rebates')} description={tx('Blanket orders and contracts with agreed prices and quantities, and volume rebates.')} />
      <Tabs tabs={[['agreements', tx('Agreements')], ['rebates', tx('Rebates')]]} value={tab} onChange={setTab} />
      {tab === 'agreements' ? <Agreements /> : <Rebates />}
    </div>
  );
}

function Agreements() {
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.agreementManage));
  const [status, setStatus] = useState('');
  const { data } = useQuery({ queryKey: ['sales', 'agreements', status], queryFn: async () => (await api.get<Agreement[]>('/sales/agreements', { params: status ? { status } : {} })).data });
  const [open, setOpen] = useState<string | null>(null);
  const [form, setForm] = useState<{ partnerId: string; partnerName?: string; name: string; kind: string; startDate: string; endDate: string; allowOverRelease: boolean; notes: string; lines: AgreementLine[] } | null>(null);
  const create = useSave(async () => (await api.post('/sales/agreements', form)).data, () => setForm(null));
  const today = localDay();
  return (
    <div className="space-y-2">
      <div className="flex flex-wrap gap-2">
        <select className={cn(sel, 'w-48')} value={status} onChange={(e) => setStatus(e.target.value)}>
          <option value="">{tx('All statuses')}</option>{['draft', 'active', 'expired', 'closed', 'cancelled'].map((s) => <option key={s} value={s}>{s}</option>)}
        </select>
        {canManage && <Button onClick={() => setForm({ partnerId: '', name: '', kind: 'blanket', startDate: today, endDate: today, allowOverRelease: false, notes: '', lines: [] })}><AddIcon className="mr-1 h-4 w-4" />{tx('New agreement')}</Button>}
      </div>
      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[760px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground"><tr>
            <th className={th}>{tx('Number')}</th><th className={th}>{tx('Customer')}</th><th className={th}>{tx('Name')}</th><th className={th}>{tx('Validity')}</th><th className={th}>{tx('Status')}</th><th className={cn(th, 'text-right')}>{tx('Releases')}</th></tr></thead>
          <tbody>
            {(data ?? []).map((a) => (
              <tr key={a.id} className="cursor-pointer border-t hover:bg-muted/30" onClick={() => setOpen(a.id)}>
                <td className={cn(th, 'font-medium')}>{a.number}</td><td className={th}>{a.partnerName}</td><td className={th}>{a.name} <span className="text-xs text-muted-foreground">({a.kind})</span></td>
                <td className={th}>{date(a.startDate)} – {date(a.endDate)}</td><td className={th}>{a.status}</td><td className={cn(th, 'text-right')}>{String(a.releases)}</td>
              </tr>
            ))}
            {data && data.length === 0 && <tr><td colSpan={6} className="p-6 text-center text-muted-foreground">{tx('No agreements yet.')}</td></tr>}
          </tbody>
        </table>
      </div>
      {open && <AgreementDialog id={open} canManage={canManage} onClose={() => setOpen(null)} />}
      {form && (
        <Dialog open onOpenChange={(v) => !v && setForm(null)}>
          <DialogContent className="max-w-3xl">
            <DialogHeader><DialogTitle>{tx('New agreement')}</DialogTitle></DialogHeader>
            <div className="grid gap-3 sm:grid-cols-2">
              <Field label={tx('Customer')}><PartnerPicker value={form.partnerId} label={form.partnerName} onPick={(id, n) => setForm({ ...form, partnerId: id, partnerName: n })} /></Field>
              <Field label={tx('Name')}><Input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} /></Field>
              <Field label={tx('Kind')}><select className={sel} value={form.kind} onChange={(e) => setForm({ ...form, kind: e.target.value })}><option value="blanket">{tx('Blanket order')}</option><option value="contract">{tx('Contract')}</option></select></Field>
              <label className="flex items-center gap-2 self-end text-sm"><input type="checkbox" checked={form.allowOverRelease} onChange={(e) => setForm({ ...form, allowOverRelease: e.target.checked })} />{tx('Allow releases beyond the contract quantity')}</label>
              <Field label={tx('Start')}><Input type="date" value={form.startDate} onChange={(e) => setForm({ ...form, startDate: e.target.value })} /></Field>
              <Field label={tx('End')}><Input type="date" value={form.endDate} onChange={(e) => setForm({ ...form, endDate: e.target.value })} /></Field>
            </div>
            <div className="space-y-2">
              {form.lines.map((l, i) => (
                <div key={i} className="grid grid-cols-[1fr_7rem_7rem_6rem_auto] items-end gap-2">
                  <Field label={tx('Product')}><ProductPicker value={l.productId} label={l.productName} onPick={(p) => { const lines = [...form.lines]; lines[i] = { ...l, productId: p?.id ?? '', productName: p?.name, variantId: null, variantName: null }; setForm({ ...form, lines }); }} />
                    <RuleVariantSelect productId={l.productId || null} value={l.variantId} label={l.variantName} className="mt-1" onChange={(variantId, v) => { const lines = [...form.lines]; lines[i] = { ...l, variantId, variantName: v?.name ?? null }; setForm({ ...form, lines }); }} /></Field>
                  <Field label={tx('Contract qty')}><Input type="number" value={l.contractQty} onChange={(e) => { const lines = [...form.lines]; lines[i] = { ...l, contractQty: Number(e.target.value) }; setForm({ ...form, lines }); }} /></Field>
                  <Field label={tx('Agreed price')}><Input type="number" value={l.unitPrice} onChange={(e) => { const lines = [...form.lines]; lines[i] = { ...l, unitPrice: Number(e.target.value) }; setForm({ ...form, lines }); }} /></Field>
                  <Field label={tx('Min release')}><Input type="number" value={l.minReleaseQty ?? 0} onChange={(e) => { const lines = [...form.lines]; lines[i] = { ...l, minReleaseQty: Number(e.target.value) }; setForm({ ...form, lines }); }} /></Field>
                  <Button variant="ghost" size="icon" onClick={() => setForm({ ...form, lines: form.lines.filter((_, j) => j !== i) })}><Trash2 className="h-4 w-4" /></Button>
                </div>
              ))}
              <Button variant="outline" size="sm" onClick={() => setForm({ ...form, lines: [...form.lines, { productId: '', contractQty: 0, unitPrice: 0 }] })}><AddIcon className="mr-1 h-4 w-4" />{tx('Add line')}</Button>
            </div>
            <Field label={tx('Notes')}><Textarea rows={2} value={form.notes} onChange={(e) => setForm({ ...form, notes: e.target.value })} /></Field>
            <DialogFooter><Button variant="outline" onClick={() => setForm(null)}>{tx('Cancel')}</Button><Button disabled={!form.partnerId || !form.name || create.isPending} onClick={() => create.mutate(undefined)}>{tx('Save draft')}</Button></DialogFooter>
          </DialogContent>
        </Dialog>
      )}
    </div>
  );
}

function AgreementDialog({ id, canManage, onClose }: { id: string; canManage: boolean; onClose: () => void }) {
  const { data: a } = useQuery({ queryKey: ['sales', 'agreement', id], queryFn: async () => (await api.get<Agreement>(`/sales/agreements/${id}`)).data });
  const act = useSave(async (action: string) => (await api.post(`/sales/agreements/${id}/${action}`, {})).data);
  return (
    <Dialog open onOpenChange={(v) => !v && onClose()}>
      <DialogContent className="max-w-3xl">
        <DialogHeader><DialogTitle>{a ? `${a.number} · ${a.name}` : tx('Agreement')}</DialogTitle></DialogHeader>
        {a && (
          <div className="space-y-3 text-sm">
            <p>{a.partnerName} · {a.kind} · {date(a.startDate)} – {date(a.endDate)} · <b>{a.status}</b>{a.allowOverRelease && ` · ${tx('over-release allowed')}`}</p>
            <p>{tx('Contract value')} {money(a.contractValue ?? 0)} · {tx('released')} {money(a.releasedValue ?? 0)}</p>
            <table className="w-full text-sm">
              <thead className="text-left text-xs uppercase text-muted-foreground"><tr><th className="py-1">{tx('Product')}</th><th className="text-right">{tx('Contract')}</th><th className="text-right">{tx('Released')}</th><th className="text-right">{tx('Balance')}</th><th className="text-right">{tx('Price')}</th></tr></thead>
              <tbody>{(a.lines ?? []).map((l) => (
                <tr key={l.id} className="border-t"><td className="py-1">{l.productName}{l.variantName ? ` · ${l.variantName}` : ''}</td><td className="text-right tabular-nums">{l.contractQty}</td>
                  <td className="text-right tabular-nums">{l.releasedQty} <span className="text-xs text-muted-foreground">({l.releasedPercent}%)</span></td>
                  <td className={cn('text-right tabular-nums', Number(l.balanceQty) < 0 && 'text-rose-600')}>{l.balanceQty}</td><td className="text-right tabular-nums">{money(l.unitPrice)}</td></tr>
              ))}</tbody>
            </table>
            {Array.isArray(a.releases) && a.releases.length > 0 && (
              <ul className="text-xs">{a.releases.map((r) => <li key={r.id}><a className="text-primary hover:underline" href={`/sales/orders/${r.id}`}>{r.number}</a> · {r.status} · {money(r.total)}</li>)}</ul>
            )}
          </div>
        )}
        <DialogFooter>
          {canManage && a?.status === 'draft' && <Button onClick={() => act.mutate('activate')}>{tx('Activate')}</Button>}
          {canManage && (a?.status === 'active' || a?.status === 'expired') && <Button variant="outline" onClick={() => act.mutate('close')}>{tx('Close')}</Button>}
          {canManage && (a?.status === 'draft' || a?.status === 'active') && <Button variant="outline" onClick={() => act.mutate('cancel')}>{tx('Cancel agreement')}</Button>}
          <Button variant="ghost" onClick={onClose}>{tx('Done')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function Rebates() {
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.rebateManage));
  const { data: programs } = useQuery({ queryKey: ['sales', 'rebate-programs'], queryFn: async () => (await api.get<Program[]>('/sales/rebates/programs')).data });
  const { data: accruals } = useQuery({ queryKey: ['sales', 'rebate-accruals'], queryFn: async () => (await api.get<Accrual[]>('/sales/rebates/accruals')).data });
  const [form, setForm] = useState<{ name: string; partnerId: string; partnerName?: string; productId: string; productName?: string; periodType: string; basis: string; startDate: string; tiers: Tier[] } | null>(null);
  const save = useSave(async () => (await api.post('/sales/rebates/programs', form)).data, () => setForm(null));
  const accrue = useSave(async () => (await api.post('/sales/rebates/accrue', {})).data, () => toast.success(tx('Rebates accrued')));
  const settle = useSave(async (id: string) => (await api.post(`/sales/rebates/accruals/${id}/settle`, {}, { headers: { 'Idempotency-Key': crypto.randomUUID() } })).data, () => toast.success(tx('Credit note issued')));
  return (
    <div className="space-y-4">
      {canManage && (
        <div className="flex gap-2">
          <Button onClick={() => setForm({ name: '', partnerId: '', productId: '', periodType: 'quarter', basis: 'quantity', startDate: localDay(), tiers: [{ from: 0, rate: 0, rateType: 'per_unit' }] })}><AddIcon className="mr-1 h-4 w-4" />{tx('New programme')}</Button>
          <Button variant="outline" onClick={() => accrue.mutate(undefined)} disabled={accrue.isPending}><BadgePercent className="mr-1 h-4 w-4" />{tx('Accrue now')}</Button>
        </div>
      )}
      <ul className="space-y-1 text-sm">
        {(programs ?? []).map((p) => (
          <li key={p.id} className="rounded border p-2">
            <b>{p.name}</b> · {p.partnerName ?? tx('all customers')} · {p.productName ?? tx('all products')} · {p.periodType} · {p.basis} · {p.status}
            <span className="block text-xs text-muted-foreground">{p.tiers.map((t) => `≥ ${t.from}: ${t.rate}${t.rateType === 'percent' ? '%' : ' / ' + tx('unit')}`).join(' · ')} · {tx('accrued')} {money(p.accrued)}</span>
          </li>
        ))}
        {programs && programs.length === 0 && <li className="text-muted-foreground">{tx('No rebate programmes yet.')}</li>}
      </ul>
      <div className="overflow-x-auto rounded-xl border bg-card shadow-sm">
        <table className="w-full min-w-[820px] text-sm">
          <thead className="bg-muted/40 text-left text-xs font-semibold uppercase text-muted-foreground"><tr>
            <th className={th}>{tx('Programme')}</th><th className={th}>{tx('Customer')}</th><th className={th}>{tx('Period')}</th><th className={cn(th, 'text-right')}>{tx('Qty')}</th>
            <th className={cn(th, 'text-right')}>{tx('Value')}</th><th className={cn(th, 'text-right')}>{tx('Rebate')}</th><th className={th}>{tx('Status')}</th><th /></tr></thead>
          <tbody>
            {(accruals ?? []).map((a) => (
              <tr key={a.id} className="border-t">
                <td className={th}>{a.programName}</td><td className={th}>{a.partnerName}</td><td className={th}>{date(a.periodStart)} – {date(a.periodEnd)}</td>
                <td className={cn(th, 'text-right tabular-nums')}>{a.qualifyingQty}</td><td className={cn(th, 'text-right tabular-nums')}>{money(a.qualifyingValue)}</td>
                <td className={cn(th, 'text-right tabular-nums')}>{money(a.amount)}</td><td className={th}>{a.status}{a.creditNoteNumber && ` · ${a.creditNoteNumber}`}</td>
                <td className={th}>{canManage && a.status === 'accrued' && Number(a.amount) > 0 && new Date(a.periodEnd) < new Date() && <Button size="sm" variant="outline" onClick={() => settle.mutate(a.id)}>{tx('Settle')}</Button>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {form && (
        <Dialog open onOpenChange={(v) => !v && setForm(null)}>
          <DialogContent className="max-w-xl">
            <DialogHeader><DialogTitle>{tx('Rebate programme')}</DialogTitle></DialogHeader>
            <div className="grid gap-3 sm:grid-cols-2">
              <Field label={tx('Name')} className="sm:col-span-2"><Input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} /></Field>
              <Field label={tx('Customer (optional)')}><PartnerPicker value={form.partnerId} label={form.partnerName} onPick={(id, n) => setForm({ ...form, partnerId: id, partnerName: n })} /></Field>
              <Field label={tx('Product (optional)')}><ProductPicker value={form.productId} label={form.productName} onPick={(p) => setForm({ ...form, productId: p?.id ?? '', productName: p?.name })} /></Field>
              <Field label={tx('Period')}><select className={sel} value={form.periodType} onChange={(e) => setForm({ ...form, periodType: e.target.value })}><option value="month">{tx('Month')}</option><option value="quarter">{tx('Quarter')}</option><option value="year">{tx('Year')}</option></select></Field>
              <Field label={tx('Basis')}><select className={sel} value={form.basis} onChange={(e) => setForm({ ...form, basis: e.target.value })}><option value="quantity">{tx('Quantity')}</option><option value="value">{tx('Value')}</option></select></Field>
              <Field label={tx('Start')}><Input type="date" value={form.startDate} onChange={(e) => setForm({ ...form, startDate: e.target.value })} /></Field>
            </div>
            <div className="space-y-2">
              {form.tiers.map((t, i) => (
                <div key={i} className="grid grid-cols-[1fr_1fr_1fr_auto] items-end gap-2">
                  <Field label={tx('From')}><Input type="number" value={t.from} onChange={(e) => { const tiers = [...form.tiers]; tiers[i] = { ...t, from: Number(e.target.value) }; setForm({ ...form, tiers }); }} /></Field>
                  <Field label={tx('Rate')}><Input type="number" value={t.rate} onChange={(e) => { const tiers = [...form.tiers]; tiers[i] = { ...t, rate: Number(e.target.value) }; setForm({ ...form, tiers }); }} /></Field>
                  <Field label={tx('Rate type')}><select className={sel} value={t.rateType} onChange={(e) => { const tiers = [...form.tiers]; tiers[i] = { ...t, rateType: e.target.value as Tier['rateType'] }; setForm({ ...form, tiers }); }}><option value="per_unit">{tx('Per unit')}</option><option value="percent">{tx('% of value')}</option></select></Field>
                  <Button variant="ghost" size="icon" onClick={() => setForm({ ...form, tiers: form.tiers.filter((_, j) => j !== i) })}><Trash2 className="h-4 w-4" /></Button>
                </div>
              ))}
              <Button variant="outline" size="sm" onClick={() => setForm({ ...form, tiers: [...form.tiers, { from: 0, rate: 0, rateType: 'per_unit' }] })}><AddIcon className="mr-1 h-4 w-4" />{tx('Add tier')}</Button>
            </div>
            <DialogFooter><Button variant="outline" onClick={() => setForm(null)}>{tx('Cancel')}</Button><Button disabled={!form.name || save.isPending} onClick={() => save.mutate(undefined)}>{tx('Save')}</Button></DialogFooter>
          </DialogContent>
        </Dialog>
      )}
    </div>
  );
}
