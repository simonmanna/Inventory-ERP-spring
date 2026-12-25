import { useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { ArrowLeft, CalendarClock, CopyPlus, PauseCircle, PlayCircle, Save, Send, TestTube2, Trash2, Users, XCircle } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { StatusPill } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import { OptionalSelect } from '@/pages/fleet/fleet-ui';
import { dateTime, localDateTimeInput, money } from '@/lib/format';
import { companyInstant } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import {
  CHANNEL_LABEL, MESSAGE_STATUS_LABEL, MESSAGE_STATUS_TONE, marketingApi, reasonLabel, useAudiences, useCampaigns, useMarketingMutation, useMessage,
  useMessageCheck, type MarketingMessage, type MessageCheck,
} from '@/features/crm/marketing-api';
import { ErrorState, Field, KpiCard, Panel } from '../crm-ui';
import { act, contentBody, contentOf, count, share, useMarketingRights, type ContentDraft } from './helpers';
import { ChannelName, ContentFields, Findings, LeftOut, SamplePreview, TestDialog } from './parts';
import { Recipients } from './recipients';

/** One message: written, checked and sent while it is a draft; its results afterwards. */
export function MessagePage() {
  const { id } = useParams();
  const { data, isLoading, isError, refetch } = useMessage(id);
  if (id && isLoading) return <Skeleton className="h-96 w-full" />;
  if (id && (isError || !data)) return <ErrorState message={tx('Could not load the message.')} onRetry={() => refetch()} />;
  // a planned message or one on hold that never started has no results yet
  if (data && data.status !== 'draft') return <Results m={data} />;
  return <Composer key={data?.id ?? 'new'} m={data} />;
}

function Back() {
  return <Link to="/crm/marketing/messages" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground"><ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Messages')}</Link>;
}

// ------------------------------------------------------------------ writing

interface Draft extends ContentDraft { name: string; campaignId: string; audienceId: string }

const bodyOf = (d: Draft) => ({ name: d.name.trim(), campaignId: d.campaignId || null, audienceId: d.audienceId || null, ...contentBody(d) });

function Composer({ m }: { m?: MarketingMessage }) {
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const { write, send } = useMarketingRights();
  const { ask, dialog } = useAsk();
  const { data: audiences } = useAudiences();
  const { data: campaigns } = useCampaigns();
  const start = useMemo<Draft>(() => ({
    name: m?.name ?? '', campaignId: m?.campaignId ?? params.get('campaignId') ?? '', audienceId: m?.audienceId ?? params.get('audienceId') ?? '', ...contentOf(m),
    // only the message as it was opened: what is typed must not be lost when the numbers are read again
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }), [m?.id]);
  const [d, setD] = useState<Draft>(start);
  const [saved, setSaved] = useState(JSON.stringify(bodyOf(start)));
  const [open, setOpen] = useState<'test' | 'send' | null>(null);
  const dirty = JSON.stringify(bodyOf(d)) !== saved;
  const check = useMessageCheck(m?.id, m?.updatedAt, !!m);
  const save = useMarketingMutation(marketingApi.saveMessage);
  const remove = useMarketingMutation(marketingApi.deleteMessage);
  const test = useMarketingMutation(marketingApi.testMessage);
  const set = (p: Partial<Draft>) => setD((x) => ({ ...x, ...p }));

  // the browser asks before a tab with unsaved text is closed
  useEffect(() => {
    if (!dirty) return undefined;
    const stop = (e: BeforeUnloadEvent) => e.preventDefault();
    window.addEventListener('beforeunload', stop);
    return () => window.removeEventListener('beforeunload', stop);
  }, [dirty]);

  const store = (then?: (r: MarketingMessage) => void) => {
    const body = bodyOf(d);
    return act(save.mutateAsync({ id: m?.id, ...body }), then ? null : tx('Saved'), (r) => {
      setSaved(JSON.stringify(body));
      if (!m) navigate(`/crm/marketing/messages/${r.id}`, { replace: true });
      then?.(r);
    });
  };
  const go = (what: 'test' | 'send') => (dirty ? store(() => setOpen(what)) : setOpen(what));
  const known = campaigns?.filter((c) => ['draft', 'active'].includes(c.status) || c.id === d.campaignId) ?? [];

  return (
    <div className="space-y-4">
      <Back />
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h1 className="text-2xl font-bold tracking-tight">{m ? m.name : tx('New message')}</h1>
        <div className="flex flex-wrap gap-2">
          {m && write && (
            <Button variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={async () => {
              if (await ask({ title: tx('Delete this draft?'), confirmLabel: tx('Delete'), destructive: true }) !== null) {
                await act(remove.mutateAsync(m.id), tx('Deleted'), () => navigate('/crm/marketing/messages', { replace: true }));
              }
            }}><Trash2 className="me-1.5 h-4 w-4" />{tx('Delete')}</Button>
          )}
          {write && <Button variant="outline" disabled={!d.name.trim() || !dirty || save.isPending} onClick={() => store()}><Save className="me-1.5 h-4 w-4" />{save.isPending ? tx('Saving…') : tx('Save draft')}</Button>}
          {send && m && <Button variant="outline" disabled={save.isPending} onClick={() => go('test')}><TestTube2 className="me-1.5 h-4 w-4" />{tx('Send a test')}</Button>}
          {send && m && <Button disabled={save.isPending} onClick={() => go('send')}><Send className="me-1.5 h-4 w-4" />{tx('Check and send')}</Button>}
        </div>
      </div>

      <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
        <section className="space-y-4 rounded-2xl border bg-card p-5 shadow-sm">
          <Field label={tx('Name')} hint={tx('Only your team sees it.')}><Input autoFocus={!m} maxLength={120} disabled={!write} value={d.name} onChange={(e) => set({ name: e.target.value })} /></Field>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1.5">
              <Field label={tx('Audience')}>
                <OptionalSelect value={d.audienceId} onChange={(v) => set({ audienceId: v })} disabled={!write} placeholder={tx('Choose who gets it')} noneLabel={tx('None')}
                  options={(audiences ?? []).map((a) => ({ value: a.id, label: a.name }))} />
              </Field>
              {audiences?.length === 0 && <p className="text-xs text-muted-foreground"><Link to="/crm/marketing/audiences/new" className="text-primary hover:underline">{tx('Make your first audience')}</Link></p>}
            </div>
            <Field label={tx('Campaign (optional)')}>
              <OptionalSelect value={d.campaignId} onChange={(v) => set({ campaignId: v })} disabled={!write} placeholder={tx('None')} noneLabel={tx('None')}
                options={known.map((c) => ({ value: c.id, label: c.name }))} />
            </Field>
          </div>
          <ContentFields value={d} onChange={set} disabled={!write} />
        </section>

        <Panel title={tx('Preview')} icon={Users} className="lg:sticky lg:top-4">
          {!m ? <p className="text-sm text-muted-foreground">{tx('Save the draft to see how it reads and who gets it.')}</p>
            : check.isError ? <ErrorState message={tx('Could not check the message.')} onRetry={() => check.refetch()} />
              : !check.data ? <Skeleton className="h-64 w-full" /> : (
                <div className={cn('space-y-4 transition-opacity', (dirty || check.isFetching) && 'opacity-50')} aria-busy={check.isFetching}>
                  {dirty && <p className="text-sm">{tx('This is the saved version. Save to see your changes.')}</p>}
                  <SamplePreview channel={m.channel} sample={check.data.sample} />
                  <WhoGetsIt c={check.data} />
                  <Findings problems={check.data.problems} notes={check.data.notes} />
                </div>
              )}
        </Panel>
      </div>
      {open === 'test' && m && <TestDialog channel={m.channel} onSend={(to) => test.mutateAsync({ id: m.id, to })} onClose={() => setOpen(null)} />}
      {open === 'send' && m && <SendDialog m={m} onClose={() => setOpen(null)} />}
      {dialog}
    </div>
  );
}

function WhoGetsIt({ c }: { c: MessageCheck }) {
  return (
    <div className="rounded-xl border p-3">
      <p className="flex items-baseline justify-between gap-3 text-sm font-medium"><span>{tx('People who get it')}</span><span className="text-lg tabular-nums">{count(c.recipients)}</span></p>
      <LeftOut reach={c.breakdown} className="mt-1.5" />
      {!!c.smsTotal && <p className="mt-1.5 text-xs text-muted-foreground">{tx('SMS to pay for: {{n}}', { n: count(c.smsTotal) })}</p>}
    </div>
  );
}

// ------------------------------------------------------------------ sending

/** The last look before many people are written to: how many, when, and how long it takes. Also lets a held message start. */
function SendDialog({ m, onClose }: { m: MarketingMessage; onClose: () => void }) {
  const resume = m.status === 'paused';
  const { data: c, isError, refetch } = useMessageCheck(m.id, m.updatedAt);
  const [later, setLater] = useState(false);
  const [at, setAt] = useState('');
  const start = useMarketingMutation(marketingApi.sendMessage);
  const go = useMarketingMutation(marketingApi.messageAction);
  const busy = start.isPending || go.isPending;
  const submit = () => {
    const recipients = c!.recipients;
    void act(resume ? go.mutateAsync({ id: m.id, action: 'resume', recipients })
      : start.mutateAsync({ id: m.id, recipients, ...(later ? { scheduledAt: companyInstant(at) } : {}) }),
    later && !resume ? tx('Planned') : tx('The message is on its way'), onClose);
  };
  return (
    <Dialog open onOpenChange={(o) => !o && !busy && onClose()}>
      <DialogContent className="max-h-[92vh] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{tx('Send “{{name}}”', { name: m.name })}</DialogTitle>
          <DialogDescription>{CHANNEL_LABEL[m.channel]}{m.audienceName ? ` · ${m.audienceName}` : ''}</DialogDescription>
        </DialogHeader>
        {isError ? <ErrorState onRetry={() => refetch()} /> : !c ? <Skeleton className="h-40 w-full" /> : (
          <div className="space-y-4">
            <WhoGetsIt c={c} />
            <Findings problems={c.problems} notes={later ? c.notes.filter((n) => n !== 'quiet_now') : c.notes} />
            {c.problems.length === 0 && (
              <>
                {!resume && (
                  <fieldset className="space-y-2 text-sm">
                    <legend className="mb-1 font-medium">{tx('When')}</legend>
                    <label className="flex items-center gap-2"><input type="radio" name="when" checked={!later} onChange={() => setLater(false)} className="accent-primary" />{tx('Now')}</label>
                    <label className="flex flex-wrap items-center gap-2"><input type="radio" name="when" checked={later} onChange={() => setLater(true)} className="accent-primary" />{tx('At a set time')}
                      {later && <Input type="datetime-local" aria-label={tx('Date and time')} className="h-9 w-56" min={localDateTimeInput()} value={at} onChange={(e) => setAt(e.target.value)} />}
                    </label>
                  </fieldset>
                )}
                <p className="text-sm text-muted-foreground">
                  {c.days > 1 ? tx('At most {{limit}} leave per day on this channel, so this takes about {{days}} days.', { limit: count(c.dailyLimit), days: c.days }) + ' ' : ''}
                  {c.quietFrom !== c.quietTo ? tx('Nothing is sent between {{from}} and {{to}}.', { from: c.quietFrom.slice(0, 5), to: c.quietTo.slice(0, 5) }) : ''}
                </p>
              </>
            )}
          </div>
        )}
        <DialogFooter>
          <Button variant="outline" disabled={busy} onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={busy || !c || c.problems.length > 0 || (later && !at)} onClick={submit}>
            {later ? <CalendarClock className="me-1.5 h-4 w-4" /> : <Send className="me-1.5 h-4 w-4" />}
            {busy ? tx('Working…') : c?.recipients === 1 ? (later ? tx('Plan for 1 person') : tx('Send to 1 person'))
              : later ? tx('Plan for {{n}} people', { n: count(c?.recipients) }) : tx('Send to {{n}} people', { n: count(c?.recipients) })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

// ------------------------------------------------------------------ results

function Results({ m }: { m: MarketingMessage }) {
  const navigate = useNavigate();
  const { write, send } = useMarketingRights();
  const { ask, dialog } = useAsk();
  const [sending, setSending] = useState(false);
  const action = useMarketingMutation(marketingApi.messageAction);
  const copy = useMarketingMutation(marketingApi.copyMessage);
  const started = !!m.startedAt;
  const total = m.sent + m.waiting + m.failed + m.unknown;
  const does = (a: 'pause' | 'resume' | 'cancel', said: string) => act(action.mutateAsync({ id: m.id, action: a }), said);
  return (
    <div className="space-y-4">
      <Back />
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h1 className="flex flex-wrap items-center gap-3 text-2xl font-bold tracking-tight">{m.name}<StatusPill tone={MESSAGE_STATUS_TONE[m.status]}>{MESSAGE_STATUS_LABEL[m.status]}</StatusPill></h1>
          <p className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-muted-foreground">
            <ChannelName channel={m.channel} />
            {m.audienceName && <span>{m.audienceName}</span>}
            {m.campaignId && <Link to={`/crm/marketing/campaigns/${m.campaignId}`} className="text-primary hover:underline">{m.campaignName}</Link>}
            <span>{m.status === 'scheduled' ? tx('leaves {{at}}', { at: dateTime(m.scheduledAt) }) : started ? tx('started {{at}}', { at: dateTime(m.startedAt) }) : ''}</span>
          </p>
        </div>
        <div className="flex flex-wrap gap-2">
          {send && m.status === 'sending' && <Button variant="outline" disabled={action.isPending} onClick={() => does('pause', tx('On hold'))}><PauseCircle className="me-1.5 h-4 w-4" />{tx('Hold')}</Button>}
          {send && m.status === 'paused' && (
            <Button disabled={action.isPending} onClick={() => (started ? does('resume', tx('The message is on its way')) : setSending(true))}><PlayCircle className="me-1.5 h-4 w-4" />{started ? tx('Go on') : tx('Check and send')}</Button>
          )}
          {send && ['scheduled', 'sending', 'paused'].includes(m.status) && (
            <Button variant="outline" disabled={action.isPending} onClick={async () => {
              const answer = await ask({
                title: started ? tx('Stop this message?') : tx('Take this message back?'), destructive: started, confirmLabel: started ? tx('Stop sending') : tx('Back to draft'),
                description: started ? tx('Not sent yet: {{n}}. They will not get it any more. This cannot be undone.', { n: count(m.waiting) }) : tx('It becomes a draft again. Nobody has got it.'),
              });
              if (answer !== null) await does('cancel', started ? tx('Stopped') : tx('It is a draft again'));
            }}><XCircle className="me-1.5 h-4 w-4" />{started ? tx('Stop sending') : tx('Back to draft')}</Button>
          )}
          {write && <Button variant="outline" disabled={copy.isPending} onClick={() => act(copy.mutateAsync(m.id), tx('Copied to a new draft'), (r) => navigate(`/crm/marketing/messages/${r.id}`))}><CopyPlus className="me-1.5 h-4 w-4" />{tx('Copy')}</Button>}
        </div>
      </div>

      {m.status === 'paused' && (
        <div role="status" className="rounded-xl border border-amber-300 bg-amber-50 p-4 text-sm text-amber-950 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-100">
          <p className="font-medium">{tx('This message is on hold')}</p>
          {m.pausedReason && <p className="mt-0.5">{reasonLabel(m.pausedReason)}</p>}
        </div>
      )}

      {started && (
        <>
          {m.waiting > 0 && (
            <div className="rounded-2xl border bg-card p-4 shadow-sm">
              <div className="flex justify-between text-sm"><span>{tx('{{n}} of {{total}} done', { n: count(total - m.waiting), total: count(total) })}</span><span className="tabular-nums">{share(total - m.waiting, total)}</span></div>
              <div className="mt-2 h-2 overflow-hidden rounded-full bg-muted" role="progressbar" aria-valuemin={0} aria-valuemax={total} aria-valuenow={total - m.waiting} aria-label={tx('Sent')}>
                <div className="h-full rounded-full bg-primary transition-[width] duration-500" style={{ width: `${total ? ((total - m.waiting) / total) * 100 : 0}%` }} />
              </div>
            </div>
          )}
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-6">
            <KpiCard label={tx('Sent')} value={count(m.sent)} sub={m.smsCost ? money(m.smsCost, m.smsCostCurrency ?? undefined) : undefined} />
            <KpiCard label={tx('Delivered')} value={m.channel === 'email' || m.delivered === 0 ? '—' : count(m.delivered)} sub={m.channel === 'email' ? tx('Not reported for email') : m.delivered === 0 ? tx('No reports yet') : share(m.delivered, m.sent)} />
            <KpiCard label={tx('Clicked')} value={m.linkUrl ? count(m.clicked) : '—'} sub={m.linkUrl ? share(m.clicked, m.sent) : tx('No link')} />
            <KpiCard label={tx('Opted out')} value={count(m.optedOut)} sub={share(m.optedOut, m.sent)} />
            <KpiCard label={tx('Not delivered')} value={count(m.failed + m.unknown)} tone={m.failed > 0 ? 'danger' : undefined} sub={m.unknown > 0 ? tx('{{n}} not certain', { n: count(m.unknown) }) : undefined} />
            <KpiCard label={tx('Bought since')} value={m.audienceKind === 'leads' ? '—' : count(m.bought)} sub={tx('within two weeks')} />
          </div>
        </>
      )}

      <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
        {started ? <Recipients of="messages" id={m.id} counts={m} /> : <Planned m={m} />}
        <div className="space-y-4">
          <Panel title={tx('The message')}><Written m={m} /></Panel>
          {(m.reasons?.length ?? 0) > 0 && (
            <Panel title={tx('Why some got nothing')}>
              <ul className="space-y-1 text-sm">
                {m.reasons!.map((r) => <li key={`${r.status}${r.reason}`} className="flex justify-between gap-3"><span className="min-w-0 break-words">{reasonLabel(r.reason)}</span><span className="tabular-nums text-muted-foreground">{count(r.n)}</span></li>)}
              </ul>
            </Panel>
          )}
        </div>
      </div>
      {sending && <SendDialog m={m} onClose={() => setSending(false)} />}
      {dialog}
    </div>
  );
}

function Planned({ m }: { m: MarketingMessage }) {
  const { data } = useMessageCheck(m.id, m.updatedAt);
  return (
    <Panel title={tx('Who gets it')} icon={Users} hint={tx('The list is made when the message leaves.')}>
      {data ? <div className="space-y-3"><WhoGetsIt c={data} /><Findings problems={data.problems} /></div> : <Skeleton className="h-24 w-full" />}
    </Panel>
  );
}

function Written({ m }: { m: MarketingMessage }) {
  // a template is shown with what goes into it: "Hello {{first_name}}" in place of "Hello {{1}}"
  const given = new Map((m.templateParams ?? []).map((p) => [p.name, p.value]));
  const text = m.channel === 'whatsapp' ? (m.body ?? '').replace(/\{\{\s*(\w+)\s*\}\}/g, (all, name: string) => given.get(name) || all) : m.body;
  return (
    <div className="space-y-2 text-sm">
      {m.channel === 'email' && <p className="font-medium" dir="auto">{m.subject}</p>}
      {m.channel === 'whatsapp' && <p className="text-xs text-muted-foreground">{tx('Template')}: <span className="font-mono">{m.templateName}</span></p>}
      <p className="whitespace-pre-wrap break-words" dir="auto">{text}</p>
      {m.linkUrl && <p className="break-all text-xs"><a href={m.linkUrl} target="_blank" rel="noreferrer" className="text-primary hover:underline" dir="ltr">{m.linkUrl}</a></p>}
    </div>
  );
}
