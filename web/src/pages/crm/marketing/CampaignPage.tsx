import { useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { ArrowLeft, Banknote, Copy, ExternalLink, Pencil, Plus, Send, Trash2, UserPlus } from 'lucide-react';
import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { StatusPill } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import { TrendChart } from '@/components/ops-dashboard/charts';
import { useAuthStore } from '@/stores/auth.store';
import { api } from '@/lib/api';
import { date, dateTime, money, useOrgCurrency } from '@/lib/format';
import { localDay } from '@/lib/dates';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import {
  CAMPAIGN_STATUS_LABEL, CAMPAIGN_STATUS_TONE, CAMPAIGN_TYPE_LABEL, MESSAGE_STATUS_LABEL, MESSAGE_STATUS_TONE, marketingApi, useCampaign, useMarketingMutation,
  useMessages, type CampaignCost, type CampaignDetail, type CampaignStatus,
} from '@/features/crm/marketing-api';
import { ErrorState, Field, KpiCard, Panel, EmptyState } from '../crm-ui';
import type { LeadForm } from '../lead-forms';
import { CampaignDialog } from './CampaignsPage';
import { act, count, headline, monthNames, period, share, useMarketingRights } from './helpers';
import { ChannelName, Fact } from './parts';

/** What a campaign can become from where it is. */
const NEXT: Record<CampaignStatus, Array<{ to: CampaignStatus; label: string }>> = {
  draft: [{ to: 'active', label: tx('Start campaign') }, { to: 'cancelled', label: tx('Cancel campaign') }],
  active: [{ to: 'paused', label: tx('Pause') }, { to: 'done', label: tx('Finish') }],
  paused: [{ to: 'active', label: tx('Go on') }, { to: 'done', label: tx('Finish') }],
  done: [{ to: 'active', label: tx('Start again') }],
  cancelled: [{ to: 'draft', label: tx('Plan again') }],
};

/** One campaign: what was planned, what it cost, and the leads, sales and messages that belong to it. */
export function CampaignPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const currency = useOrgCurrency();
  const { write } = useMarketingRights();
  const { ask, dialog } = useAsk();
  const { data: c, isLoading, isError, refetch } = useCampaign(id);
  const messages = useMessages({ campaignId: id, pageSize: 10 });
  const [editing, setEditing] = useState(false);
  const [cost, setCost] = useState<Partial<CampaignCost> | null>(null);
  const status = useMarketingMutation(marketingApi.campaignStatus);
  const remove = useMarketingMutation(marketingApi.deleteCampaign);
  const removeCost = useMarketingMutation(marketingApi.deleteCost);
  const canLeads = useAuthStore((s) => s.hasPermission(PERMISSIONS.crm.leadRead));
  const canDeals = useAuthStore((s) => s.hasPermission(PERMISSIONS.crm.dealRead));
  if (isLoading) return <Skeleton className="h-96 w-full" />;
  if (isError || !c) return <ErrorState message={tx('Could not load the campaign.')} onRetry={() => refetch()} />;
  const months = monthNames(c.months.map((m) => m.month));

  const move = async (to: CampaignStatus) => {
    // what it stops is said before, not after
    if (c.status === 'active' && await ask({
      title: to === 'paused' ? tx('Pause this campaign?') : tx('Finish this campaign?'), confirmLabel: to === 'paused' ? tx('Pause') : tx('Finish'),
      description: tx('Its messages are put on hold and its follow-ups are switched off. Leads and results stay.'),
    }) === null) return;
    await act(status.mutateAsync({ id: c.id, status: to }), (r) => {
      const held = (r.heldMessages ?? 0) + (r.stoppedFollowUps ?? 0);
      return held > 0 ? tx('Done. Messages and follow-ups stopped: {{n}}.', { n: count(held) }) : tx('Done');
    });
  };
  const empty = c.leads === 0 && c.costs.length === 0 && (messages.data?.meta.total ?? 0) === 0;

  return (
    <div className="space-y-4">
      <Link to="/crm/marketing/campaigns" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground"><ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Campaigns')}</Link>
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h1 className="flex flex-wrap items-center gap-3 text-2xl font-bold tracking-tight">{c.name}<StatusPill tone={CAMPAIGN_STATUS_TONE[c.status]}>{CAMPAIGN_STATUS_LABEL[c.status]}</StatusPill></h1>
          <p className="mt-1 text-sm text-muted-foreground">{[CAMPAIGN_TYPE_LABEL[c.type], period(c), c.ownerName].filter((x) => x && x !== '—').join(' · ')}</p>
          {c.goal && <p className="mt-2 max-w-3xl whitespace-pre-wrap text-sm" dir="auto">{c.goal}</p>}
        </div>
        {write && (
          <div className="flex flex-wrap gap-2">
            {empty && (
              <Button variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={async () => {
                if (await ask({ title: tx('Delete this campaign?'), confirmLabel: tx('Delete'), destructive: true }) !== null) {
                  await act(remove.mutateAsync(c.id), tx('Deleted'), () => navigate('/crm/marketing/campaigns', { replace: true }));
                }
              }}><Trash2 className="me-1.5 h-4 w-4" />{tx('Delete')}</Button>
            )}
            <Button variant="outline" onClick={() => setEditing(true)}><Pencil className="me-1.5 h-4 w-4" />{tx('Edit')}</Button>
            {NEXT[c.status].map((n, i) => <Button key={n.to} variant={i === 0 && c.status !== 'active' ? 'default' : 'outline'} disabled={status.isPending} onClick={() => move(n.to)}>{n.label}</Button>)}
          </div>
        )}
      </div>

      <div className="grid grid-cols-2 gap-3 lg:grid-cols-5">
        <KpiCard label={tx('Money spent')} value={headline(c.cost, currency)} tone={c.budget > 0 && c.cost > c.budget ? 'danger' : undefined}
          sub={c.budget > 0 ? tx('{{share}} of {{budget}}', { share: share(c.cost, c.budget), budget: money(c.budget, currency) }) : tx('No budget set')} />
        <KpiCard label={tx('Leads')} value={count(c.leads)} sub={c.expectedLeads ? tx('{{n}} expected', { n: count(c.expectedLeads) }) : undefined} />
        <KpiCard label={tx('Cost per lead')} value={headline(c.costPerLead, currency)} />
        <KpiCard label={tx('Won sales')} value={headline(c.wonValue, currency)} tone={c.won > 0 ? 'success' : undefined}
          sub={c.expectedSales ? tx('{{n}} expected', { n: money(c.expectedSales, currency) }) : tx('{{n}} won', { n: count(c.won) })} />
        <KpiCard label={tx('Still open')} value={headline(c.openValue, currency)} sub={tx('Opportunities: {{n}}', { n: count(c.openCount) })} />
      </div>
      {c.salesPerCost != null && <p className="text-sm text-muted-foreground">{tx('Each {{one}} spent brought {{n}} in won sales.', { one: money(1, currency, 0), n: money(c.salesPerCost, currency) })}</p>}

      <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-2">
        <Panel title={tx('Costs')} icon={Banknote} hint={tx('Only for this comparison. Nothing is posted to the accounts.')}>
          {c.costs.length === 0 ? <EmptyState icon={Banknote} title={tx('No costs entered')} className="py-6" /> : (
            <ul className="divide-y text-sm">
              {c.costs.map((x) => (
                <li key={x.id} className="flex items-center gap-3 py-2">
                  <span className="min-w-0 flex-1"><span className="block truncate" dir="auto" title={x.description}>{x.description}</span><span className="block text-xs text-muted-foreground">{date(x.date)}</span></span>
                  <span className="tabular-nums">{money(x.amount, currency)}</span>
                  {write && (
                    <span className="flex shrink-0">
                      <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Edit')} onClick={() => setCost(x)}><Pencil className="h-3.5 w-3.5" /></Button>
                      <Button size="icon" variant="ghost" className="h-8 w-8" aria-label={tx('Delete')} disabled={removeCost.isPending} onClick={async () => {
                        if (await ask({ title: tx('Delete this cost?'), description: x.description, confirmLabel: tx('Delete'), destructive: true }) !== null) {
                          await act(removeCost.mutateAsync({ campaignId: c.id, id: x.id }), tx('Deleted'));
                        }
                      }}><Trash2 className="h-3.5 w-3.5" /></Button>
                    </span>
                  )}
                </li>
              ))}
            </ul>
          )}
          {write && <Button size="sm" variant="outline" className="mt-3" onClick={() => setCost({ date: localDay() })}><Plus className="me-1.5 h-4 w-4" />{tx('Add a cost')}</Button>}
        </Panel>

        <Panel title={tx('Messages')} icon={Send} href={`/crm/marketing/messages?campaignId=${c.id}`}>
          {(messages.data?.data.length ?? 0) === 0 ? <EmptyState icon={Send} title={tx('No messages in this campaign')} className="py-6" /> : (
            <ul className="divide-y text-sm">
              {messages.data!.data.map((m) => (
                <li key={m.id}>
                  <Link to={`/crm/marketing/messages/${m.id}`} className="flex flex-wrap items-center gap-x-3 gap-y-1 py-2 hover:bg-muted/40">
                    <span className="min-w-0 flex-1 truncate font-medium">{m.name}</span>
                    <ChannelName channel={m.channel} className="text-xs" />
                    <StatusPill tone={MESSAGE_STATUS_TONE[m.status]}>{MESSAGE_STATUS_LABEL[m.status]}</StatusPill>
                    <span className="w-full text-xs text-muted-foreground">
                      {m.startedAt ? `${dateTime(m.startedAt)} · ${tx('{{n}} sent', { n: count(m.sent) })}${m.linkUrl ? ` · ${tx('{{n}} clicked', { n: count(m.clicked) })}` : ''}` : m.status === 'scheduled' ? dateTime(m.scheduledAt) : tx('Not sent yet')}
                    </span>
                  </Link>
                </li>
              ))}
            </ul>
          )}
          {write && ['draft', 'active'].includes(c.status) && (
            <Button size="sm" variant="outline" className="mt-3" onClick={() => navigate(`/crm/marketing/messages/new?campaignId=${c.id}`)}><Plus className="me-1.5 h-4 w-4" />{tx('New message')}</Button>
          )}
        </Panel>

        <Panel title={tx('Where the leads came from')} icon={UserPlus}>
          {c.bySource.length === 0 ? <EmptyState icon={UserPlus} title={tx('No leads yet')} hint={tx('Choose this campaign on a lead, or share the link below.')} className="py-6" /> : (
            <dl className="divide-y">{c.bySource.map((s) => <Fact key={s.name ?? ''} label={s.name ?? tx('No source')}>{count(s.leads)}{s.won > 0 && <span className="ms-2 text-xs font-normal text-muted-foreground">{tx('{{n}} won', { n: count(s.won) })}</span>}</Fact>)}</dl>
          )}
          {c.leads > 0 && (
            <p className="mt-3 flex flex-wrap gap-x-4 text-sm">
              {canLeads && <Link to={`/crm/leads?f=1&campaignId=${c.id}`} className="text-primary hover:underline">{tx('Show the leads')}</Link>}
              {canDeals && <Link to={`/crm/pipeline?f=1&view=list&campaignId=${c.id}`} className="text-primary hover:underline">{tx('Show the opportunities')}</Link>}
            </p>
          )}
          <FormLinks code={c.code} />
        </Panel>

        {c.months.length > 1 && (
          <Panel title={tx('Leads per month')}>
            <TrendChart height={200} format={count} whole data={c.months.map((m, i) => ({ label: months[i], leads: m.leads }))} series={[{ key: 'leads', label: tx('Leads') }]} />
          </Panel>
        )}
      </div>
      {editing && <CampaignDialog campaign={c} onClose={() => setEditing(false)} />}
      {cost && <CostDialog campaign={c} cost={cost} currency={currency} onClose={() => setCost(null)} />}
      {dialog}
    </div>
  );
}

/** Links to the website forms that put an enquiry under this campaign. */
function FormLinks({ code }: { code: string }) {
  const allowed = useAuthStore((s) => s.hasPermission(PERMISSIONS.crm.configure));
  const { data } = useQuery({
    queryKey: ['crm-suite', 'lead-forms'], enabled: allowed,
    queryFn: async () => (await api.get<LeadForm[]>('/crm/config/lead-forms')).data,
  });
  const forms = (data ?? []).filter((f) => f.isActive);
  if (!allowed) return null;
  return (
    <div className="mt-4 space-y-2 border-t pt-3 text-sm">
      <p className="font-medium">{tx('Link for posts and flyers')}</p>
      {forms.length === 0 ? <p className="text-muted-foreground"><Link to="/crm/settings" className="text-primary hover:underline">{tx('Make a website form first')}</Link></p>
        : forms.map((f) => {
          const url = `${window.location.origin}/forms/lead/${f.publicKey}?c=${encodeURIComponent(code)}`;
          return (
            <div key={f.id} className="flex items-center gap-2">
              <span className="w-32 shrink-0 truncate text-muted-foreground" title={f.name}>{f.name}</span>
              <Input readOnly dir="ltr" className="h-8 text-xs" aria-label={f.name} value={url} onFocus={(e) => e.currentTarget.select()} />
              <Button size="icon" variant="outline" className="h-8 w-8 shrink-0" aria-label={tx('Copy')} onClick={() => navigator.clipboard?.writeText(url).then(() => notify.success(tx('Copied')))}><Copy className="h-3.5 w-3.5" /></Button>
              <Button size="icon" variant="ghost" className="h-8 w-8 shrink-0" asChild><a href={url} target="_blank" rel="noreferrer" aria-label={tx('Open')}><ExternalLink className="h-3.5 w-3.5" /></a></Button>
            </div>
          );
        })}
      <p className="text-xs text-muted-foreground">{tx('Everybody who fills in the form through this link becomes a lead of this campaign.')}</p>
    </div>
  );
}

function CostDialog({ campaign, cost, currency, onClose }: { campaign: CampaignDetail; cost: Partial<CampaignCost>; currency: string; onClose: () => void }) {
  const [f, setF] = useState({ date: (cost.date ?? localDay()).slice(0, 10), description: cost.description ?? '', amount: cost.amount == null ? '' : String(cost.amount) });
  const save = useMarketingMutation(marketingApi.saveCost);
  const set = (k: keyof typeof f) => (e: { target: { value: string } }) => setF((x) => ({ ...x, [k]: e.target.value }));
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{cost.id ? tx('Edit cost') : tx('Add a cost')}</DialogTitle>
          <DialogDescription>{tx('Only for this comparison. Nothing is posted to the accounts.')}</DialogDescription>
        </DialogHeader>
        <form className="space-y-3" onSubmit={(e) => {
          e.preventDefault();
          void act(save.mutateAsync({ campaignId: campaign.id, id: cost.id, date: f.date, description: f.description.trim(), amount: f.amount }), tx('Saved'), onClose);
        }}>
          <Field label={tx('What for')}><Input autoFocus required dir="auto" maxLength={200} value={f.description} onChange={set('description')} /></Field>
          <div className="grid grid-cols-2 gap-3">
            <Field label={`${tx('Amount')} (${currency})`}><Input required type="number" min={0} step="any" value={f.amount} onChange={set('amount')} /></Field>
            <Field label={tx('Date')}><Input required type="date" value={f.date} onChange={set('date')} /></Field>
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!f.description.trim() || !(Number(f.amount) > 0) || !f.date || save.isPending}>{tx('Save')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
