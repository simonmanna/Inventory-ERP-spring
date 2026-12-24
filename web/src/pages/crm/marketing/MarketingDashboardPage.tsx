import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { Banknote, CalendarClock, Megaphone, MousePointerClick, Plug, Plus, Send, TriangleAlert, Trophy, UserPlus, Wallet } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { DateRangeFilter, ListPageHeader, StatusPill } from '@/components/list';
import { TrendChart } from '@/components/ops-dashboard/charts';
import { compactNumber } from '@/pages/sales/reports/report-format';
import { date, dateTime, money, useOrgCurrency } from '@/lib/format';
import { dayFromToday, localDay } from '@/lib/dates';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import {
  CAMPAIGN_STATUS_LABEL, CAMPAIGN_STATUS_TONE, CAMPAIGN_TYPE_LABEL, CHANNEL_LABEL, reasonLabel, useMarketingDashboard, useMarketingSettings,
  type Channel, type MarketingDashboard,
} from '@/features/crm/marketing-api';
import { EmptyState, ErrorState, KpiCard, Panel } from '../crm-ui';
import { CampaignDialog } from './CampaignsPage';
import { count, headline, monthNames, share, useMarketingRights } from './helpers';
import { ChannelName } from './parts';

/** What marketing cost, whom it brought, what was sold from it, and what needs a look. */
export function MarketingDashboardPage() {
  const [range, setRange] = useState({ from: dayFromToday(-89), to: localDay() });
  const [creating, setCreating] = useState(false);
  const navigate = useNavigate();
  const { write, configure } = useMarketingRights();
  const currency = useOrgCurrency();
  const { data: d, isLoading, isError, refetch } = useMarketingDashboard(range.from, range.to);
  const { data: settings } = useMarketingSettings();
  const connected = settings?.channels.some((c) => c.ready) ?? true;
  /** The same figure of the days before, for comparison. */
  const before = (v: string) => tx('before: {{n}}', { n: v });
  const cash = (v: number | null) => (v == null ? '—' : money(v, currency));
  const months = monthNames((d?.months ?? []).map((m) => m.month));

  return (
    <div className="space-y-4">
      <ListPageHeader icon={Megaphone} title={tx('Marketing')} description={tx('What it costs, whom it brings and what is sold from it.')}
        actions={(
          <>
            <DateRangeFilter from={range.from} to={range.to} onChange={(from, to) => setRange({ from: from || dayFromToday(-89), to: to || localDay() })} />
            {write && <Button variant="outline" onClick={() => navigate('/crm/marketing/messages/new')}><Send className="me-1.5 h-4 w-4" />{tx('New message')}</Button>}
            {write && <Button onClick={() => setCreating(true)}><Plus className="me-1.5 h-4 w-4" />{tx('New campaign')}</Button>}
          </>
        )} />

      {!connected && (
        <div className="flex flex-wrap items-center gap-3 rounded-2xl border border-primary/30 bg-primary/5 p-4 text-sm">
          <Plug className="h-5 w-5 shrink-0 text-primary" aria-hidden />
          <p className="min-w-0 flex-1">{tx('No account is connected yet, so messages cannot leave. Campaigns, costs and audiences already work.')}</p>
          {configure ? <Button size="sm" onClick={() => navigate('/crm/marketing/settings')}>{tx('Connect an account')}</Button> : <span className="text-muted-foreground">{tx('Ask an administrator to connect one.')}</span>}
        </div>
      )}

      {isError ? <ErrorState message={tx('Could not load the marketing dashboard.')} onRetry={() => refetch()} /> : isLoading || !d ? <Skeleton className="h-96 w-full" /> : (
        <>
          <div className="grid grid-cols-2 gap-3 lg:grid-cols-5">
            <KpiCard icon={Wallet} label={tx('Money spent')} value={headline(d.now.cost, currency)} sub={before(headline(d.before.cost, currency))} />
            <KpiCard icon={UserPlus} label={tx('Leads')} value={count(d.now.leads)} sub={before(count(d.before.leads))} />
            <KpiCard icon={Banknote} label={tx('Cost per lead')} value={headline(d.now.costPerLead, currency)} sub={before(headline(d.before.costPerLead, currency))} />
            <KpiCard icon={Trophy} label={tx('Won sales')} value={headline(d.now.wonValue, currency)} sub={before(headline(d.before.wonValue, currency))} />
            <KpiCard icon={MousePointerClick} label={tx('Messages sent')} value={count(d.now.sent)} className="col-span-2 lg:col-span-1"
              sub={d.now.sent > 0 ? tx('{{share}} clicked', { share: share(d.now.clicked, d.now.sent) }) : before(count(d.before.sent))} />
          </div>
          {d.now.salesPerCost != null && <p className="text-sm text-muted-foreground">{tx('Each {{one}} spent brought {{n}} in won sales.', { one: money(1, currency, 0), n: money(d.now.salesPerCost, currency) })}</p>}

          {(d.attention.length > 0 || d.upcoming.length > 0) && (
            <div className={cn('grid grid-cols-1 gap-4', d.attention.length > 0 && d.upcoming.length > 0 && 'lg:grid-cols-2')}>
              {d.attention.length > 0 && <Attention rows={d.attention} />}
              {d.upcoming.length > 0 && <Upcoming rows={d.upcoming} />}
            </div>
          )}

          {/* three measures, three charts: money and heads never share an axis */}
          {d.months.length > 0 && (
            <div className="grid grid-cols-1 gap-4 lg:grid-cols-3">
              {([['cost', tx('Spent per month'), compactNumber], ['leads', tx('Leads per month'), count], ['won', tx('Won sales per month'), compactNumber]] as const).map(([key, title, format]) => (
                <Panel key={key} title={title} hint={key === 'leads' ? undefined : currency}>
                  <TrendChart height={180} format={format} whole={key === 'leads'} data={d.months.map((m, i) => ({ label: months[i], [key]: m[key] }))} series={[{ key, label: title }]} />
                </Panel>
              ))}
            </div>
          )}

          <Panel title={tx('Best campaigns')} icon={Megaphone} href="/crm/marketing/campaigns" hint={tx('Since each of them began.')}>
            {d.campaigns.length === 0 ? (
              <EmptyState icon={Megaphone} title={tx('No results yet')} hint={tx('A campaign ties leads, sales and costs together, so you can see which marketing pays off.')} />
            ) : (
              <div className="overflow-x-auto">
                <table className="w-full min-w-[42rem] text-sm">
                  <thead>
                    <tr className="text-xs text-muted-foreground">
                      <th className="pb-2 text-start font-medium">{tx('Campaign')}</th><th className="pb-2 text-start font-medium">{tx('Status')}</th>
                      {[tx('Money spent'), tx('Leads'), tx('Cost per lead'), tx('Won sales'), tx('Sales per {{one}} spent', { one: money(1, currency, 0) })].map((h) => <th key={h} className="pb-2 ps-3 text-end font-medium">{h}</th>)}
                    </tr>
                  </thead>
                  <tbody className="tabular-nums">
                    {d.campaigns.map((c) => (
                      <tr key={c.id} className="border-t">
                        <td className="py-2 pe-3"><Link to={`/crm/marketing/campaigns/${c.id}`} className="font-medium hover:underline">{c.name}</Link><span className="block text-xs text-muted-foreground">{CAMPAIGN_TYPE_LABEL[c.type]}</span></td>
                        <td className="py-2"><StatusPill tone={CAMPAIGN_STATUS_TONE[c.status]}>{CAMPAIGN_STATUS_LABEL[c.status]}</StatusPill></td>
                        <td className="py-2 ps-3 text-end">{cash(c.cost)}</td>
                        <td className="py-2 ps-3 text-end">{count(c.leads)}</td>
                        <td className="py-2 ps-3 text-end">{cash(c.costPerLead)}</td>
                        <td className="py-2 ps-3 text-end">{cash(c.wonValue)}</td>
                        <td className="py-2 ps-3 text-end">{c.salesPerCost == null ? '—' : money(c.salesPerCost)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </Panel>

          {d.channels.length > 0 && (
            <Panel title={tx('Results by channel')} icon={Send}>
              <div className="overflow-x-auto">
                <table className="w-full min-w-[32rem] text-sm">
                  <thead><tr className="text-xs text-muted-foreground"><th className="pb-2 text-start font-medium">{tx('Channel')}</th>{[tx('Sent'), tx('Delivered'), tx('Not delivered'), tx('Clicked'), tx('Opted out')].map((h) => <th key={h} className="pb-2 ps-3 text-end font-medium">{h}</th>)}</tr></thead>
                  <tbody className="tabular-nums">
                    {d.channels.map((c) => (
                      <tr key={c.channel} className="border-t">
                        <td className="py-2"><ChannelName channel={c.channel} /></td>
                        <td className="py-2 ps-3 text-end">{count(c.sent)}</td>
                        {/* mail servers do not report what arrived; the others only do once their reports are set up */}
                        <td className="py-2 ps-3 text-end">{c.channel === 'email' || c.delivered === 0 ? '—' : `${count(c.delivered)} (${share(c.delivered, c.sent)})`}</td>
                        <td className="py-2 ps-3 text-end">{count(c.failed)}</td>
                        <td className="py-2 ps-3 text-end">{count(c.clicked)} ({share(c.clicked, c.sent)})</td>
                        <td className="py-2 ps-3 text-end">{count(c.optedOut)} ({share(c.optedOut, c.sent)})</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </Panel>
          )}
        </>
      )}
      {creating && <CampaignDialog onClose={() => setCreating(false)} onSaved={(c) => navigate(`/crm/marketing/campaigns/${c.id}`)} />}
    </div>
  );
}

type AttentionRow = MarketingDashboard['attention'][number];

const ATTENTION: Record<AttentionRow['kind'], { label: string; to: (r: AttentionRow) => string }> = {
  message: { label: tx('Message on hold'), to: (r) => `/crm/marketing/messages/${r.id}` },
  followUp: { label: tx('Follow-up switched itself off'), to: (r) => `/crm/marketing/follow-ups/${r.id}` },
  account: { label: tx('Account does not work'), to: () => '/crm/marketing/settings' },
  budget: { label: tx('Over its budget'), to: (r) => `/crm/marketing/campaigns/${r.id}` },
  ended: { label: tx('Still running after its last day'), to: (r) => `/crm/marketing/campaigns/${r.id}` },
};

function Attention({ rows }: { rows: AttentionRow[] }) {
  return (
    <Panel title={tx('Needs a look')} icon={TriangleAlert}>
      <ul className="divide-y text-sm">
        {rows.map((r) => (
          <li key={`${r.kind}${r.id}`}>
            <Link to={ATTENTION[r.kind].to(r)} className="block py-2 hover:bg-muted/40">
              <span className="flex justify-between gap-3"><span className="min-w-0 truncate font-medium">{r.kind === 'account' ? CHANNEL_LABEL[r.name as Channel] ?? r.name : r.name}</span><span className="shrink-0 text-xs text-amber-800 dark:text-amber-200">{ATTENTION[r.kind].label}</span></span>
              {r.reason && <span className="block text-xs text-muted-foreground">{r.kind === 'ended' ? date(r.reason) : reasonLabel(r.reason)}</span>}
            </Link>
          </li>
        ))}
      </ul>
    </Panel>
  );
}

function Upcoming({ rows }: { rows: MarketingDashboard['upcoming'] }) {
  return (
    <Panel title={tx('Leaving next')} icon={CalendarClock} href="/crm/marketing/messages">
      <ul className="divide-y text-sm">
        {rows.map((m) => (
          <li key={m.id}>
            <Link to={`/crm/marketing/messages/${m.id}`} className="flex flex-wrap items-center gap-x-3 py-2 hover:bg-muted/40">
              <span className="min-w-0 flex-1 truncate font-medium">{m.name}</span>
              <ChannelName channel={m.channel} className="text-xs" />
              <span className="w-full text-xs text-muted-foreground">{m.scheduledAt ? dateTime(m.scheduledAt) : tx('Being sent now')}{m.confirmedRecipients != null && ` · ${tx('Recipients: {{n}}', { n: count(m.confirmedRecipients) })}`}</span>
            </Link>
          </li>
        ))}
      </ul>
    </Panel>
  );
}
