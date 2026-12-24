import { useState } from 'react';
import { useNavigate } from 'react-router';
import { Megaphone, Plus } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DataTable, type Column } from '@/components/data-table';
import { FilterSelect, ListCard, ListPageHeader, ListToolbar, SearchInput, StatusPill, useListState } from '@/components/list';
import { OptionalSelect } from '@/pages/fleet/fleet-ui';
import { money, useOrgCurrency } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useCrmLookups } from '@/features/crm/suite-api';
import {
  CAMPAIGN_STATUS_LABEL, CAMPAIGN_STATUS_TONE, CAMPAIGN_TYPE_LABEL, marketingApi, useCampaigns, useMarketingMutation, type Campaign, type CampaignDetail,
  type CampaignStatus, type CampaignType,
} from '@/features/crm/marketing-api';
import { EmptyState, ErrorState, Field } from '../crm-ui';
import { act, count, period, useMarketingRights } from './helpers';

const TYPES = Object.keys(CAMPAIGN_TYPE_LABEL) as CampaignType[];

/** Every campaign with what it cost and what came of it. */
export function CampaignsPage() {
  const list = useListState({ status: '', type: '' });
  const navigate = useNavigate();
  const currency = useOrgCurrency();
  const { write } = useMarketingRights();
  const [creating, setCreating] = useState(false);
  const { data, isLoading, isError, refetch } = useCampaigns({ ...list.filters, q: list.search });
  const filtered = !!(list.search || list.filters.status || list.filters.type);

  const columns: Column<Campaign>[] = [
    { key: 'name', header: tx('Campaign'), render: (c) => <><span className="font-medium">{c.name}</span><span className="block text-xs text-muted-foreground">{CAMPAIGN_TYPE_LABEL[c.type]} · <bdi>{c.code}</bdi></span></> },
    { key: 'status', header: tx('Status'), render: (c) => <StatusPill tone={CAMPAIGN_STATUS_TONE[c.status]}>{CAMPAIGN_STATUS_LABEL[c.status]}</StatusPill> },
    { key: 'period', header: tx('Period'), className: 'whitespace-nowrap', render: period },
    { key: 'cost', header: tx('Money spent'), className: 'text-end', render: (c) => <span className="tabular-nums">{money(c.cost, currency)}{c.budget > 0 && <span className="block text-xs text-muted-foreground">{tx('of {{budget}}', { budget: money(c.budget, currency) })}</span>}</span> },
    { key: 'leads', header: tx('Leads'), className: 'text-end', render: (c) => <span className="tabular-nums">{count(c.leads)}</span> },
    { key: 'costPerLead', header: tx('Cost per lead'), className: 'text-end', render: (c) => <span className="tabular-nums">{c.costPerLead == null ? '—' : money(c.costPerLead, currency)}</span> },
    { key: 'won', header: tx('Won sales'), className: 'text-end', render: (c) => <span className="tabular-nums">{money(c.wonValue, currency)}<span className="block text-xs text-muted-foreground">{tx('{{n}} won', { n: count(c.won) })}</span></span> },
  ];

  return (
    <div className="space-y-4">
      <ListPageHeader icon={Megaphone} title={tx('Campaigns')} description={tx('What you do to win customers, what it costs and what comes of it.')}
        actions={write && <Button onClick={() => setCreating(true)}><Plus className="me-1.5 h-4 w-4" />{tx('New campaign')}</Button>} />
      <ListToolbar>
        <SearchInput value={list.searchInput} onChange={list.setSearchInput} placeholder={tx('Name or code…')} />
        <FilterSelect value={list.filters.status} onChange={(v) => list.setFilter('status', v)} allLabel={tx('All statuses')}
          options={(Object.keys(CAMPAIGN_STATUS_LABEL) as CampaignStatus[]).map((s) => ({ value: s, label: CAMPAIGN_STATUS_LABEL[s] }))} />
        <FilterSelect value={list.filters.type} onChange={(v) => list.setFilter('type', v)} allLabel={tx('All types')} options={TYPES.map((t) => ({ value: t, label: CAMPAIGN_TYPE_LABEL[t] }))} />
      </ListToolbar>
      {isError ? <ErrorState message={tx('Could not load the campaigns.')} onRetry={() => refetch()} /> : (
        <ListCard>
          <div className="overflow-x-auto">
            <DataTable columns={columns} data={data ?? []} loading={isLoading} getRowId={(c) => c.id} onRowClick={(c) => navigate(`/crm/marketing/campaigns/${c.id}`)}
              cellClassName="py-2.5 px-4" headerRowClassName="h-10"
              emptyMessage={filtered ? tx('No campaign matches these filters.') : (
                <EmptyState icon={Megaphone} title={tx('No campaigns yet')} hint={tx('A campaign ties leads, sales and costs together, so you can see which marketing pays off.')} />
              )} />
          </div>
        </ListCard>
      )}
      {creating && <CampaignDialog onClose={() => setCreating(false)} onSaved={(c) => navigate(`/crm/marketing/campaigns/${c.id}`)} />}
    </div>
  );
}

/** Makes or changes a campaign. */
export function CampaignDialog({ campaign, onClose, onSaved }: { campaign?: Campaign; onClose: () => void; onSaved?: (c: CampaignDetail) => void }) {
  const { data: lk } = useCrmLookups();
  const text = (v: string | number | null | undefined) => (v == null ? '' : String(v));
  const [f, setF] = useState({
    name: text(campaign?.name), code: text(campaign?.code), type: campaign?.type ?? 'social', goal: text(campaign?.goal), startDate: text(campaign?.startDate).slice(0, 10),
    endDate: text(campaign?.endDate).slice(0, 10), budget: campaign?.budget ? text(campaign.budget) : '', expectedLeads: text(campaign?.expectedLeads),
    expectedSales: text(campaign?.expectedSales), ownerId: text(campaign?.ownerId),
  });
  const set = (k: keyof typeof f) => (e: { target: { value: string } }) => setF((x) => ({ ...x, [k]: e.target.value }));
  const save = useMarketingMutation(marketingApi.saveCampaign);
  const number = (v: string) => (v.trim() === '' ? null : Number(v));
  const wrong = !!f.startDate && !!f.endDate && f.endDate < f.startDate;
  const submit = () => act(save.mutateAsync({
    id: campaign?.id, name: f.name.trim(), type: f.type, goal: f.goal.trim() || null, startDate: f.startDate || null, endDate: f.endDate || null,
    budget: number(f.budget) ?? 0, expectedLeads: number(f.expectedLeads), expectedSales: number(f.expectedSales), ownerId: f.ownerId || null,
    ...(f.code.trim() ? { code: f.code.trim() } : {}),
  }), campaign ? tx('Saved') : tx('Campaign created'), (c) => { onClose(); onSaved?.(c); });
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-h-[92vh] max-w-2xl overflow-y-auto">
        <DialogHeader><DialogTitle>{campaign ? tx('Edit campaign') : tx('New campaign')}</DialogTitle></DialogHeader>
        <form className="space-y-4" onSubmit={(e) => { e.preventDefault(); void submit(); }}>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label={tx('Name')} className="sm:col-span-2"><Input autoFocus required maxLength={120} value={f.name} onChange={set('name')} /></Field>
            <Field label={tx('Type')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={f.type} onChange={set('type')}>
                {TYPES.map((t) => <option key={t} value={t}>{CAMPAIGN_TYPE_LABEL[t]}</option>)}
              </select>
            </Field>
            <Field label={tx('Code')} hint={tx('Used in links to your website form. Empty = made from the name.')}><Input dir="ltr" maxLength={30} value={f.code} onChange={set('code')} /></Field>
            <Field label={tx('First day')}><Input type="date" value={f.startDate} max={f.endDate || undefined} onChange={set('startDate')} /></Field>
            <div className="space-y-1.5">
              <Field label={tx('Last day')}><Input type="date" value={f.endDate} min={f.startDate || undefined} aria-invalid={wrong || undefined} onChange={set('endDate')} /></Field>
              {wrong && <p role="alert" className="text-xs text-destructive">{tx('The last day is before the first day.')}</p>}
            </div>
            <Field label={tx('Budget')}><Input type="number" min={0} step="any" value={f.budget} onChange={set('budget')} /></Field>
            <Field label={tx('Responsible')}>
              <OptionalSelect value={f.ownerId} onChange={(v) => setF((x) => ({ ...x, ownerId: v }))} options={(lk?.users ?? []).map((u) => ({ value: u.id, label: u.name }))} placeholder={tx('Nobody')} noneLabel={tx('Nobody')} />
            </Field>
            <Field label={tx('Expected leads')}><Input type="number" min={0} step={1} value={f.expectedLeads} onChange={set('expectedLeads')} /></Field>
            <Field label={tx('Expected sales')}><Input type="number" min={0} step="any" value={f.expectedSales} onChange={set('expectedSales')} /></Field>
            <Field label={tx('Goal')} className="sm:col-span-2"><Textarea rows={2} maxLength={1000} value={f.goal} onChange={set('goal')} /></Field>
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!f.name.trim() || wrong || save.isPending}>{campaign ? tx('Save') : tx('Create')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
