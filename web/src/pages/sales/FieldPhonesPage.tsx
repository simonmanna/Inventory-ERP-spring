import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { Smartphone } from 'lucide-react';
import { toast } from 'sonner';
import { DataTable, type Column } from '@/components/data-table';
import { ListCard, ListPageHeader, StatusPill } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { phoneState, useFieldPhones, usePhoneAction, useRecoveredJobs, type FieldPhone } from '@/features/sales/field-phones-api';
import { thicknessText } from '@/features/sales/measurements-api';
import { notifyApiError } from '@/lib/api-error';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

type Step = { phone: FieldPhone; kind: 'block' | 'recover' | 'wipe' };

/** Phones of field operators: block a lost one, and decide what happens to jobs it never sent (ADR-S111). */
export function FieldPhonesPage() {
  const navigate = useNavigate();
  const { data, isLoading, isError } = useFieldPhones();
  const recovered = useRecoveredJobs().data ?? [];
  const action = usePhoneAction();
  const [step, setStep] = useState<Step | null>(null);
  const [reason, setReason] = useState('');

  const act = async (path: string, body: Record<string, unknown> | undefined, done: string) => {
    try {
      const r = await action.mutateAsync({ path, body });
      toast.success(done);
      return r;
    } catch (e) {
      notifyApiError(e, tx('Could not do this'));
      return null;
    }
  };
  const confirm = async () => {
    if (!step) return;
    const { phone, kind } = step;
    const ok = kind === 'block'
      ? await act(`${phone.id}/revoke`, { reason: reason.trim() }, tx('The phone is blocked'))
      : await act(`${phone.id}/decide`, { decision: kind, ...(kind === 'wipe' ? { confirm: true } : {}) },
        kind === 'recover' ? tx('The phone hands in its jobs when it next connects') : tx('The phone is emptied when it next connects'));
    if (ok) { setStep(null); setReason(''); }
  };

  const columns: Column<FieldPhone>[] = [
    { key: 'user', header: tx('Operator'), render: (p) => <span className="font-medium">{p.userName ?? '—'}</span> },
    { key: 'phone', header: tx('Phone'), render: (p) => <span>{p.label ?? '—'} <span className="text-xs text-muted-foreground">{p.appVersion}</span></span> },
    { key: 'seen', header: tx('Last connected'), render: (p) => (p.lastSeenAt ? dateTime(p.lastSeenAt) : '—') },
    { key: 'unsent', header: tx('Jobs not sent'), render: (p) => (p.wipedAt ? '—' : p.unsentJobs) },
    { key: 'state', header: tx('Status'), render: (p) => { const s = phoneState(p); return <span title={p.revokeReason ?? undefined}><StatusPill tone={s.tone}>{s.label}</StatusPill></span>; } },
    {
      key: 'actions', header: '', render: (p) => (
        <div className="flex justify-end gap-2">
          {!p.revokedAt && <Button size="sm" variant="outline" onClick={() => setStep({ phone: p, kind: 'block' })}>{tx('Block')}</Button>}
          {p.revokedAt && !p.wipedAt && !p.recoveredAt && p.decision !== 'recover' && <Button size="sm" variant="outline" onClick={() => setStep({ phone: p, kind: 'recover' })}>{tx('Recover jobs')}</Button>}
          {p.revokedAt && !p.wipedAt && p.decision !== 'wipe' && <Button size="sm" variant="outline" onClick={() => setStep({ phone: p, kind: 'wipe' })}>{tx('Empty phone')}</Button>}
        </div>
      ),
    },
  ];

  const text = !step ? null : {
    block: { title: tx('Block this phone?'), body: tx('It is refused at once and locks itself when it next connects. This cannot be undone; the operator can sign in on another phone.'), yes: tx('Block') },
    recover: { title: tx('Recover the jobs on this phone?'), body: tx('When it next connects it hands in the jobs it never sent, once, for you to look through here. Then it is emptied. Choose this only if the phone is in good hands.'), yes: tx('Recover jobs') },
    wipe: { title: tx('Empty this phone?'), body: tx('When it next connects everything on it is deleted. Jobs it never sent are lost for good.'), yes: tx('Empty phone') },
  }[step.kind];

  return (
    <div className="space-y-4">
      <p className="text-sm"><Link to="/sales/measurements" className="font-medium text-primary hover:underline">{tx('Site Measurements')}</Link></p>
      <ListPageHeader icon={Smartphone} title={tx('Phones of field operators')} description={tx('A phone appears here when an operator signs in on the field app.')} />
      {recovered.length > 0 && (
        <section className="space-y-3 rounded-lg border border-amber-300 bg-amber-50 p-4 dark:border-amber-700 dark:bg-amber-950/40">
          <h2 className="font-semibold">{tx('Recovered jobs to look through')}</h2>
          {recovered.map((r) => (
            <article key={r.id} className="space-y-2 rounded-md border bg-background p-3 text-sm">
              <div className="flex flex-wrap items-start justify-between gap-2">
                <div>
                  <p className="font-medium">{r.content.prospectName || tx('No name')}{r.sheetNumber ? ` · ${r.sheetNumber}` : ''}</p>
                  <p className="text-muted-foreground">{[r.userName, r.label, r.content.siteText, r.content.stone, thicknessText(r.content.thickness ?? null), dateTime(r.createdAt)].filter(Boolean).join(' · ')}</p>
                </div>
                <div className="flex gap-2">
                  <Button size="sm" disabled={action.isPending} onClick={async () => {
                    const s = await act(`recovered/${r.id}/accept`, undefined, tx('A new sheet was made'));
                    if (s?.id) navigate(`/sales/measurements/${s.id}`);
                  }}>{tx('Make a sheet')}</Button>
                  <Button size="sm" variant="outline" disabled={action.isPending} onClick={() => void act(`recovered/${r.id}/dismiss`, undefined, tx('Dismissed'))}>{tx('Dismiss')}</Button>
                </div>
              </div>
              {r.content.notes && <p className="whitespace-pre-wrap">{r.content.notes}</p>}
              {r.content.groups?.map((g, i) => (
                <p key={i}><b>{g.name}</b>: <bdi>{g.rows.map((x) => `${x.sideA} × ${x.sideB} · ${x.pieces ?? 1}${x.pieces == null || x.piecesSource === 'inferred' ? '?' : ''}${x.label ? ` ${x.label}` : ''}`).join(', ')}</bdi></p>
              ))}
              {r.photos.length > 0 && <div className="flex flex-wrap gap-2">{r.photos.map((u) => <a key={u} href={u} target="_blank" rel="noreferrer"><img src={u} alt={tx('Photo of the site')} className="h-20 w-20 rounded object-cover" /></a>)}</div>}
            </article>
          ))}
        </section>
      )}
      <ListCard>
        <div className="overflow-x-auto">
          <DataTable columns={columns} data={data ?? []} loading={isLoading} loadingRows={3} getRowId={(p) => p.id} cellClassName="py-2.5 px-4" headerRowClassName="h-10"
            emptyMessage={isError ? tx('Could not load the phones. Try again.') : tx('No phones yet.')} />
        </div>
      </ListCard>
      {step && text && (
        <Dialog open onOpenChange={(o) => { if (!o) setStep(null); }}>
          <DialogContent>
            <DialogHeader><DialogTitle>{text.title}</DialogTitle><DialogDescription>{text.body}</DialogDescription></DialogHeader>
            <p className="text-sm font-medium">{step.phone.userName} · {step.phone.label} · {tx('Jobs not sent')}: {step.phone.unsentJobs}</p>
            {step.kind === 'block' && <Input autoFocus aria-label={tx('Reason')} placeholder={tx('Reason')} value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} />}
            <DialogFooter>
              <Button variant="outline" onClick={() => setStep(null)}>{tx('Cancel')}</Button>
              <Button variant={step.kind === 'recover' ? 'default' : 'destructive'} disabled={action.isPending || (step.kind === 'block' && !reason.trim())} onClick={() => void confirm()}>{text.yes}</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
      )}
    </div>
  );
}
