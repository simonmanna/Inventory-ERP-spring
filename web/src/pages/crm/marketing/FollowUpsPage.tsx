import { useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router';
import { ArrowLeft, HeartHandshake, Plus, Power, PowerOff, Repeat, Save, TestTube2, Trash2, UserPlus, Users, FileClock, type LucideIcon } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { ListPageHeader, StatusPill } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import { OptionalSelect } from '@/pages/fleet/fleet-ui';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import {
  TRIGGER_LABEL, marketingApi, reasonLabel, useAudiences, useCampaigns, useFollowUpPreview, useFollowUps, useMarketingMutation, type FollowUp, type Trigger,
} from '@/features/crm/marketing-api';
import { EmptyState, ErrorState, Field, Panel } from '../crm-ui';
import { act, contentBody, contentOf, count, useMarketingRights, type ContentDraft } from './helpers';
import { ChannelName, ContentFields, Findings, LeftOut, SamplePreview, TestDialog } from './parts';
import { Recipients } from './recipients';

const TRIGGERS: Trigger[] = ['new_customer', 'no_purchase', 'open_quotation'];
const TRIGGER_ICON: Record<Trigger, LucideIcon> = { new_customer: UserPlus, no_purchase: HeartHandshake, open_quotation: FileClock };

/** The rule in one sentence. */
function sentence(trigger: Trigger, days: number) {
  if (trigger === 'new_customer') return days === 0 ? tx('As soon as a customer is added') : days === 1 ? tx('One day after a customer is added') : tx('{{n}} days after a customer is added', { n: days });
  if (trigger === 'no_purchase') return tx('When a customer has bought nothing for {{n}} days', { n: days });
  return days === 1 ? tx('When a quotation is still open one day after it was sent') : tx('When a quotation is still open {{n}} days after it was sent', { n: days });
}

/** Ready-made starts: a name, a number of days and a first text to change. */
const p = (name: string) => `{{${name}}}`;
const hello = tx('Hello {{first_name}},', { first_name: p('first_name') });
const START: Record<Trigger, { title: string; hint: string; days: number; subject: string; body: string }> = {
  new_customer: {
    title: tx('Welcome new customers'), hint: tx('A friendly word after the first contact.'), days: 1, subject: tx('Welcome to {{organization}}', { organization: p('organization') }),
    body: `${hello}\n\n${tx('Thank you for choosing {{organization}}. If you need anything, just get in touch with us.', { organization: p('organization') })}`,
  },
  no_purchase: {
    title: tx('Win customers back'), hint: tx('For customers who have stopped buying.'), days: 60, subject: tx('We miss you, {{first_name}}', { first_name: p('first_name') }),
    body: `${hello}\n\n${tx('We have not seen you for a while. Come by and see what is new at {{organization}}.', { organization: p('organization') })}`,
  },
  open_quotation: {
    title: tx('Remind about quotations'), hint: tx('For quotations without an answer.'), days: 3, subject: tx('Your quotation {{number}}', { number: p('quotation_number') }),
    body: `${hello}\n\n${tx('Our quotation {{number}} over {{total}} is still open for you. Do you have any questions?', { number: p('quotation_number'), total: p('quotation_total') })}`,
  },
};

function State({ f }: { f: FollowUp }) {
  return f.isActive ? <StatusPill tone="success">{tx('Active')}</StatusPill> : <StatusPill tone={f.pausedReason ? 'warning' : 'neutral'}>{f.pausedReason ? tx('Switched itself off') : tx('Off')}</StatusPill>;
}

/** Messages that leave by themselves when something happens, or stops happening. */
export function FollowUpsPage() {
  const navigate = useNavigate();
  const { write } = useMarketingRights();
  const { data, isLoading, isError, refetch } = useFollowUps();
  const used = new Set((data ?? []).map((f) => f.trigger));
  const ideas = TRIGGERS.filter((t) => !used.has(t));
  return (
    <div className="space-y-4">
      <ListPageHeader icon={Repeat} title={tx('Follow-ups')} description={tx('Messages that leave by themselves: a welcome, a call to come back, a reminder.')}
        actions={write && <Button onClick={() => navigate('/crm/marketing/follow-ups/new')}><Plus className="me-1.5 h-4 w-4" />{tx('New follow-up')}</Button>} />
      {isError ? <ErrorState message={tx('Could not load the follow-ups.')} onRetry={() => refetch()} /> : isLoading ? <Skeleton className="h-48 w-full" /> : (
        <>
          {(data ?? []).length > 0 && (
            <ul className="grid grid-cols-1 gap-3 lg:grid-cols-2">
              {data!.map((f) => {
                const Icon = TRIGGER_ICON[f.trigger];
                return (
                  <li key={f.id}>
                    <Link to={`/crm/marketing/follow-ups/${f.id}`} className="flex h-full flex-col gap-3 rounded-2xl border bg-card p-5 shadow-sm transition-colors hover:border-primary/40 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
                      <div className="flex items-start gap-3">
                        <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary"><Icon className="h-4 w-4" /></span>
                        <div className="min-w-0 flex-1">
                          <p className="truncate font-medium">{f.name}</p>
                          <p className="text-sm text-muted-foreground">{sentence(f.trigger, f.days)}</p>
                        </div>
                        <State f={f} />
                      </div>
                      {f.pausedReason && <p className="text-sm text-amber-800 dark:text-amber-200">{reasonLabel(f.pausedReason)}</p>}
                      <p className="mt-auto flex flex-wrap gap-x-4 gap-y-1 text-xs text-muted-foreground">
                        <ChannelName channel={f.channel} />
                        {f.audienceName && <span>{f.audienceName}</span>}
                        <span>{tx('{{n}} sent', { n: count(f.sent) })}</span>
                        {f.linkUrl && <span>{tx('{{n}} clicked', { n: count(f.clicked) })}</span>}
                        {f.optedOut > 0 && <span>{tx('{{n}} opted out', { n: count(f.optedOut) })}</span>}
                      </p>
                    </Link>
                  </li>
                );
              })}
            </ul>
          )}
          {write && ideas.length > 0 && (
            <section className="space-y-2">
              <h2 className="text-sm font-medium text-muted-foreground">{data!.length === 0 ? tx('Start with one of these') : tx('You could add')}</h2>
              <ul className="grid grid-cols-1 gap-3 md:grid-cols-3">
                {ideas.map((t) => {
                  const Icon = TRIGGER_ICON[t];
                  return (
                    <li key={t}>
                      <button type="button" onClick={() => navigate(`/crm/marketing/follow-ups/new?trigger=${t}`)}
                        className="flex h-full w-full items-start gap-3 rounded-2xl border border-dashed p-4 text-start transition-colors hover:border-primary/60 hover:bg-primary/5">
                        <Icon className="mt-0.5 h-5 w-5 shrink-0 text-primary" />
                        <span><span className="block text-sm font-medium">{START[t].title}</span><span className="block text-xs text-muted-foreground">{START[t].hint}</span></span>
                      </button>
                    </li>
                  );
                })}
              </ul>
            </section>
          )}
          {!write && data!.length === 0 && <EmptyState icon={Repeat} title={tx('No follow-ups yet')} />}
        </>
      )}
    </div>
  );
}

/** Makes or changes a follow-up, shows whom it would have reached lately and whom it has written to. */
export function FollowUpPage() {
  const { id } = useParams();
  // the list holds everything there is to know about each of them
  const { data, isLoading, isError, refetch } = useFollowUps();
  const f = data?.find((x) => x.id === id);
  if (id && isLoading) return <Skeleton className="h-96 w-full" />;
  if (id && (isError || !f)) return <ErrorState message={isError ? tx('Could not load the follow-up.') : tx('This follow-up no longer exists.')} onRetry={() => refetch()} />;
  return <Editor key={f?.id ?? 'new'} f={f} />;
}

interface Draft extends ContentDraft { name: string; trigger: Trigger; days: string; audienceId: string; campaignId: string; maxPerDay: string }

function begin(f: FollowUp | undefined, wanted: string | null): Draft {
  if (f) {
    return { name: f.name, trigger: f.trigger, days: String(f.days), audienceId: f.audienceId ?? '', campaignId: f.campaignId ?? '', maxPerDay: String(f.maxPerDay), ...contentOf(f) };
  }
  const trigger = TRIGGERS.find((t) => t === wanted) ?? 'new_customer';
  const s = START[trigger];
  return { ...contentOf(), name: s.title, trigger, days: String(s.days), audienceId: '', campaignId: '', maxPerDay: '100', subject: s.subject, body: s.body };
}

const bodyOf = (d: Draft) => ({
  name: d.name.trim(), trigger: d.trigger, days: Number(d.days), audienceId: d.audienceId || null, campaignId: d.campaignId || null, maxPerDay: Number(d.maxPerDay), ...contentBody(d),
});

function Editor({ f }: { f?: FollowUp }) {
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const { write, send } = useMarketingRights();
  const { ask, dialog } = useAsk();
  const { data: audiences } = useAudiences();
  const { data: campaigns } = useCampaigns();
  // eslint-disable-next-line react-hooks/exhaustive-deps -- as it was opened: what is typed stays when the numbers are read again
  const start = useMemo(() => begin(f, params.get('trigger')), [f?.id]);
  const [d, setD] = useState<Draft>(start);
  const [saved, setSaved] = useState(f ? JSON.stringify(bodyOf(start)) : '');
  const [testing, setTesting] = useState(false);
  const save = useMarketingMutation(marketingApi.saveFollowUp);
  const remove = useMarketingMutation(marketingApi.deleteFollowUp);
  const flip = useMarketingMutation(marketingApi.switchFollowUp);
  const test = useMarketingMutation(marketingApi.testFollowUp);
  const dirty = JSON.stringify(bodyOf(d)) !== saved;
  const locked = !write || !!f?.isActive;
  const set = (x: Partial<Draft>) => setD((o) => ({ ...o, ...x }));
  /** A ready-made text follows the reason as long as nobody has changed it. */
  const setTrigger = (t: Trigger) => {
    const was = START[d.trigger];
    const next = START[t];
    set({
      trigger: t, ...(d.days === String(was.days) ? { days: String(next.days) } : {}), ...(d.name === was.title ? { name: next.title } : {}),
      ...(d.subject === was.subject ? { subject: next.subject } : {}), ...(d.body === was.body ? { body: next.body } : {}),
    });
  };
  const least = d.trigger === 'new_customer' ? 0 : 1;
  const days = Number(d.days);
  const wrongDays = d.days === '' || !Number.isInteger(days) || days < least || days > 730;
  const most = Number(d.maxPerDay);
  const wrongMost = !Number.isInteger(most) || most < 1 || most > 10_000;
  const wrong = wrongDays || wrongMost;
  const store = (then?: () => void) => {
    const body = bodyOf(d);
    return act(save.mutateAsync({ id: f?.id, ...body }), then ? null : tx('Saved'), (r) => {
      setSaved(JSON.stringify(body));
      if (!f) navigate(`/crm/marketing/follow-ups/${r.id}`, { replace: true });
      then?.();
    });
  };
  const known = campaigns?.filter((c) => ['draft', 'active'].includes(c.status) || c.id === d.campaignId) ?? [];

  const switchOn = async () => {
    if (await ask({
      title: tx('Switch this follow-up on?'), confirmLabel: tx('Switch on'),
      description: tx('From now on it writes by itself to everybody the rule becomes true for. Nobody is written to for the time before.'),
    }) !== null) await act(flip.mutateAsync({ id: f!.id, on: true }), tx('It is active now'));
  };

  return (
    <div className="space-y-4">
      <Link to="/crm/marketing/follow-ups" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground"><ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Follow-ups')}</Link>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h1 className="flex flex-wrap items-center gap-3 text-2xl font-bold tracking-tight">{f ? f.name : tx('New follow-up')}{f && <State f={f} />}</h1>
        <div className="flex flex-wrap gap-2">
          {f && !locked && (
            <Button variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={async () => {
              if (await ask({ title: tx('Delete this follow-up?'), confirmLabel: tx('Delete'), destructive: true }) !== null) {
                await act(remove.mutateAsync(f.id), tx('Deleted'), () => navigate('/crm/marketing/follow-ups', { replace: true }));
              }
            }}><Trash2 className="me-1.5 h-4 w-4" />{tx('Delete')}</Button>
          )}
          {!locked && <Button variant={f ? 'outline' : 'default'} disabled={!d.name.trim() || wrong || !dirty || save.isPending} onClick={() => store()}><Save className="me-1.5 h-4 w-4" />{save.isPending ? tx('Saving…') : tx('Save')}</Button>}
          {f && send && <Button variant="outline" disabled={wrong || save.isPending} onClick={() => (dirty && !locked ? store(() => setTesting(true)) : setTesting(true))}><TestTube2 className="me-1.5 h-4 w-4" />{tx('Send a test')}</Button>}
          {f && send && (f.isActive
            ? <Button variant="outline" disabled={flip.isPending} onClick={() => act(flip.mutateAsync({ id: f.id, on: false }), tx('It is off'))}><PowerOff className="me-1.5 h-4 w-4" />{tx('Switch off')}</Button>
            : <Button disabled={dirty || flip.isPending} title={dirty ? tx('Save first') : undefined} onClick={switchOn}><Power className="me-1.5 h-4 w-4" />{tx('Switch on')}</Button>)}
        </div>
      </div>
      {f?.pausedReason && (
        <div role="status" className="rounded-xl border border-amber-300 bg-amber-50 p-4 text-sm text-amber-950 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-100">
          <p className="font-medium">{tx('It switched itself off')}</p>
          <p className="mt-0.5">{reasonLabel(f.pausedReason)}</p>
        </div>
      )}

      <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
        <section className="space-y-4 rounded-2xl border bg-card p-5 shadow-sm">
          {f?.isActive && write && <p className="rounded-lg bg-muted/60 px-3 py-2 text-sm">{tx('Switch it off to change it.')}</p>}
          <Field label={tx('Name')}><Input maxLength={120} disabled={locked} value={d.name} onChange={(e) => set({ name: e.target.value })} /></Field>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-[minmax(0,2fr)_minmax(0,1fr)]">
            <Field label={tx('When')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm disabled:opacity-60" disabled={locked} value={d.trigger} onChange={(e) => setTrigger(e.target.value as Trigger)}>
                {TRIGGERS.map((t) => <option key={t} value={t}>{TRIGGER_LABEL[t]}</option>)}
              </select>
            </Field>
            <Field label={tx('After how many days')}><Input type="number" min={least} max={730} step={1} disabled={locked} value={d.days} aria-invalid={wrongDays || undefined} onChange={(e) => set({ days: e.target.value })} /></Field>
          </div>
          {wrongDays ? <p role="alert" className="text-sm text-destructive">{tx('Enter a number of days from {{from}} to {{to}}.', { from: least, to: 730 })}</p> : <p className="text-sm text-muted-foreground">{sentence(d.trigger, days)}</p>}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label={tx('Only customers of this audience (optional)')}>
              <OptionalSelect value={d.audienceId} onChange={(v) => set({ audienceId: v })} disabled={locked} placeholder={tx('All customers')} noneLabel={tx('All customers')}
                options={(audiences ?? []).filter((a) => a.kind === 'customers').map((a) => ({ value: a.id, label: a.name }))} />
            </Field>
            <Field label={tx('Campaign (optional)')}>
              <OptionalSelect value={d.campaignId} onChange={(v) => set({ campaignId: v })} disabled={locked} placeholder={tx('None')} noneLabel={tx('None')} options={known.map((c) => ({ value: c.id, label: c.name }))} />
            </Field>
          </div>
          <ContentFields value={d} onChange={set} trigger={d.trigger} disabled={locked} />
          <Field label={tx('At most … messages a day')} hint={tx('If more are due, it writes to nobody, switches itself off and tells you.')}>
            <Input type="number" min={1} max={10000} step={1} className="w-32" disabled={locked} value={d.maxPerDay} aria-invalid={wrongMost || undefined} onChange={(e) => set({ maxPerDay: e.target.value })} />
          </Field>
        </section>
        <Lately f={f} dirty={dirty && !locked} />
      </div>
      {f && (f.isActive || f.sent + f.waiting + f.failed + f.skipped + f.unknown > 0) && <Recipients of="follow-ups" id={f.id} counts={f} />}
      {testing && f && <TestDialog channel={f.channel} onSend={(to) => test.mutateAsync({ id: f.id, to })} onClose={() => setTesting(false)} />}
      {dialog}
    </div>
  );
}

/** Whom the saved rule would have reached in the last weeks: shows a wrong rule before it is switched on. */
function Lately({ f, dirty }: { f?: FollowUp; dirty: boolean }) {
  const { data, isError, isFetching, refetch } = useFollowUpPreview(f?.id);
  return (
    <Panel title={tx('Preview')} icon={Users} className="lg:sticky lg:top-4">
      {!f ? <p className="text-sm text-muted-foreground">{tx('Save it to see how it reads and whom it would have reached.')}</p>
        : isError ? <ErrorState message={tx('Could not work out the preview.')} onRetry={() => refetch()} />
          : !data ? <Skeleton className="h-64 w-full" /> : (
            <div className={cn('space-y-4 transition-opacity', (dirty || isFetching) && 'opacity-50')} aria-busy={isFetching}>
              {dirty && <p className="text-sm">{tx('This is the saved version. Save to see your changes.')}</p>}
              <SamplePreview channel={f.channel} sample={data.sample} />
              <div className="rounded-xl border p-3">
                <p className="flex items-baseline justify-between gap-3 text-sm font-medium"><span>{tx('In the last {{n}} days it would have reached', { n: data.days })}</span><span className="text-lg tabular-nums">{count(data.breakdown.reachable)}</span></p>
                <LeftOut reach={data.breakdown} className="mt-1.5" />
              </div>
              <Findings problems={data.problems} />
            </div>
          )}
    </Panel>
  );
}
