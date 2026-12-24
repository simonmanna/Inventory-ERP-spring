import { useState, type ReactNode } from 'react';
import { Link, useNavigate, useParams } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { ArrowLeft, BadgeCheck, Plus, Save, Send, Trash2, UserPlus, Users2, UsersRound } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { MultiSelect } from '@/components/ui/multi-select';
import { Skeleton } from '@/components/ui/skeleton';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DataTable, type Column } from '@/components/data-table';
import { ListCard, ListPageHeader } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import { useProductSearch } from '@/features/products/product-search';
import { useSearchPicker } from '@/lib/use-search-picker';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import { useOrgCurrency } from '@/lib/format';
import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { useCrmLookups } from '@/features/crm/suite-api';
import {
  CHANNELS, CHANNEL_LABEL, marketingApi, useAudience, useAudienceLookups, useAudiencePreview, useAudiences, useCampaigns, useMarketingMutation,
  type Audience, type AudienceKind, type Channel, type Rules,
} from '@/features/crm/marketing-api';
import { EmptyState, ErrorState, Field, Panel } from '../crm-ui';
import { act, count, useMarketingRights } from './helpers';
import { ChannelName, LeftOut } from './parts';

const KIND_LABEL: Record<AudienceKind, string> = { customers: tx('Customers'), leads: tx('Leads and opportunities') };

/** Saved groups of people to write to. Who is in one is worked out anew every time it is used. */
export function AudiencesPage() {
  const navigate = useNavigate();
  const { write } = useMarketingRights();
  const { data, isLoading, isError, refetch } = useAudiences();
  const columns: Column<Audience>[] = [
    { key: 'name', header: tx('Audience'), render: (a) => <><span className="font-medium">{a.name}</span>{a.description && <span className="block max-w-[60ch] truncate text-xs text-muted-foreground">{a.description}</span>}</> },
    { key: 'kind', header: tx('Made of'), render: (a) => KIND_LABEL[a.kind] },
    { key: 'rules', header: tx('Rules'), render: (a) => { const n = Object.keys(a.rules).length; return n === 0 ? tx('Everybody') : n === 1 ? tx('1 rule') : tx('{{n}} rules', { n }); } },
  ];
  return (
    <div className="space-y-4">
      <ListPageHeader icon={UsersRound} title={tx('Audiences')} description={tx('Groups of customers or leads you write to. A group follows your data: whoever fits today is in it today.')}
        actions={write && <Button onClick={() => navigate('/crm/marketing/audiences/new')}><Plus className="me-1.5 h-4 w-4" />{tx('New audience')}</Button>} />
      {isError ? <ErrorState message={tx('Could not load the audiences.')} onRetry={() => refetch()} /> : (
        <ListCard>
          <div className="overflow-x-auto">
            <DataTable columns={columns} data={data ?? []} loading={isLoading} getRowId={(a) => a.id} onRowClick={(a) => navigate(`/crm/marketing/audiences/${a.id}`)}
              cellClassName="py-2.5 px-4" headerRowClassName="h-10"
              emptyMessage={<EmptyState icon={UsersRound} title={tx('No audiences yet')} hint={tx('For example: customers in one district, people who spent over an amount, or who have not bought for 60 days.')} />} />
          </div>
        </ListCard>
      )}
    </div>
  );
}

/** Makes or changes an audience, with the number of people it finds beside the rules. */
export function AudiencePage() {
  const { id } = useParams();
  const { data, isLoading, isError, refetch } = useAudience(id);
  if (id && isLoading) return <Skeleton className="h-96 w-full" />;
  if (id && (isError || !data)) return <ErrorState message={tx('Could not load the audience.')} onRetry={() => refetch()} />;
  return <Editor key={id ?? 'new'} a={data} />;
}

function Editor({ a }: { a?: Audience }) {
  const navigate = useNavigate();
  const { write, send } = useMarketingRights();
  const { ask, dialog } = useAsk();
  const [name, setName] = useState(a?.name ?? '');
  const [description, setDescription] = useState(a?.description ?? '');
  const [kind, setKind] = useState<AudienceKind>(a?.kind ?? 'customers');
  const [rules, setRules] = useState<Rules>(a?.rules ?? {});
  const [saved, setSaved] = useState(JSON.stringify([a?.name ?? '', a?.description ?? '', a?.kind ?? 'customers', a?.rules ?? {}]));
  const [consent, setConsent] = useState<Channel | null>(null);
  const save = useMarketingMutation(marketingApi.saveAudience);
  const remove = useMarketingMutation(marketingApi.deleteAudience);
  const dirty = JSON.stringify([name, description, kind, rules]) !== saved;

  const settled = useDebouncedValue(rules, 500);
  const preview = useAudiencePreview(kind, settled);
  const p = preview.data;

  /** An empty value takes the rule away. */
  const set = (k: string, v: string[] | number | boolean | null) => setRules((r) => {
    const next = { ...r };
    if (v === null || v === false || (Array.isArray(v) && v.length === 0)) delete next[k];
    else next[k] = v;
    return next;
  });

  const submit = () => act(save.mutateAsync({ id: a?.id, name: name.trim(), description: description.trim() || null, kind, rules }), tx('Saved'), (r) => {
    setSaved(JSON.stringify([name, description, kind, rules]));
    if (!a) navigate(`/crm/marketing/audiences/${r.id}`, { replace: true });
  });

  return (
    <div className="space-y-4">
      <Link to="/crm/marketing/audiences" className="inline-flex items-center gap-1 text-sm text-muted-foreground hover:text-foreground"><ArrowLeft className="h-4 w-4 rtl:rotate-180" />{tx('Audiences')}</Link>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h1 className="text-2xl font-bold tracking-tight">{a ? a.name : tx('New audience')}</h1>
        <div className="flex flex-wrap gap-2">
          {a && write && (
            <Button variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={async () => {
              if (await ask({ title: tx('Delete this audience?'), description: tx('The customers themselves stay.'), confirmLabel: tx('Delete'), destructive: true }) !== null) {
                await act(remove.mutateAsync(a.id), tx('Deleted'), () => navigate('/crm/marketing/audiences', { replace: true }));
              }
            }}><Trash2 className="me-1.5 h-4 w-4" />{tx('Delete')}</Button>
          )}
          {a && write && <Button variant="outline" disabled={dirty} title={dirty ? tx('Save first') : undefined} onClick={() => navigate(`/crm/marketing/messages/new?audienceId=${a.id}`)}><Send className="me-1.5 h-4 w-4" />{tx('Write to them')}</Button>}
          {write && <Button disabled={!name.trim() || !dirty || save.isPending} onClick={submit}><Save className="me-1.5 h-4 w-4" />{save.isPending ? tx('Saving…') : tx('Save')}</Button>}
        </div>
      </div>

      <div className="grid grid-cols-1 items-start gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
        <fieldset disabled={!write} className="min-w-0 space-y-6 rounded-2xl border bg-card p-5 shadow-sm">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label={tx('Name')}><Input autoFocus={!a} maxLength={120} value={name} onChange={(e) => setName(e.target.value)} /></Field>
            <Field label={tx('Made of')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={kind} onChange={(e) => { setKind(e.target.value as AudienceKind); setRules({}); }}>
                {(['customers', 'leads'] as const).map((k) => <option key={k} value={k}>{KIND_LABEL[k]}</option>)}
              </select>
            </Field>
            <Field label={tx('Note (optional)')} className="sm:col-span-2"><Textarea rows={2} maxLength={500} value={description} onChange={(e) => setDescription(e.target.value)} /></Field>
          </div>
          <p className="text-sm text-muted-foreground">{tx('Somebody is in the audience when every rule you set fits. Without a rule it is everybody.')}</p>
          {kind === 'customers' ? <CustomerRules r={rules} set={set} names={a?.names} /> : <LeadRules r={rules} set={set} />}
        </fieldset>

        <Panel title={tx('Who is in it now')} icon={Users2} className="lg:sticky lg:top-4">
          {preview.isError ? <ErrorState message={tx('Could not count the people. Check the rules.')} onRetry={() => preview.refetch()} /> : !p ? <Skeleton className="h-56 w-full" /> : (
            <div className={cn('space-y-4 transition-opacity', (preview.isFetching || settled !== rules) && 'opacity-50')} aria-live="polite">
              <p><span className="text-3xl font-semibold tabular-nums">{count(p.total)}</span> <span className="text-sm text-muted-foreground">{kind === 'customers' ? tx('customers') : tx('leads and opportunities')}</span></p>
              <ul className="space-y-3">
                {CHANNELS.map((c) => (
                  <li key={c} className="rounded-xl border p-3">
                    <p className="flex items-center justify-between gap-3 text-sm"><ChannelName channel={c} /><span className="font-medium">{tx('{{n}} can be reached', { n: count(p.reach[c].reachable) })}</span></p>
                    <LeftOut reach={p.reach[c]} className="mt-1.5" />
                    {send && a && !dirty && p.reach[c].no_consent > 0 && (
                      <Button size="sm" variant="outline" className="mt-2" onClick={() => setConsent(c)}><BadgeCheck className="me-1.5 h-4 w-4" />{tx('They have agreed…')}</Button>
                    )}
                  </li>
                ))}
              </ul>
              {p.sample.length > 0 && (
                <div>
                  <p className="mb-1 text-xs font-medium text-muted-foreground">{p.total > p.sample.length ? tx('The first {{n}}', { n: p.sample.length }) : tx('Everybody')}</p>
                  <ul className="divide-y text-sm">
                    {p.sample.map((x) => (
                      <li key={x.dealId ?? x.partnerId} className="flex justify-between gap-3 py-1.5"><span className="min-w-0 truncate" dir="auto">{x.name}</span><span className="min-w-0 truncate text-xs text-muted-foreground" dir="ltr">{x.phone ?? x.email ?? ''}</span></li>
                    ))}
                  </ul>
                </div>
              )}
            </div>
          )}
        </Panel>
      </div>
      {consent && a && <ConsentDialog a={a} channel={consent} n={p?.reach[consent].no_consent ?? 0} onClose={() => setConsent(null)} />}
      {dialog}
    </div>
  );
}

// ------------------------------------------------------------------ rules

type SetRule = (k: string, v: string[] | number | boolean | null) => void;
const listOf = (r: Rules, k: string) => (Array.isArray(r[k]) ? (r[k] as string[]) : []);
const option = (x: { id: string; name: string }) => ({ value: x.id, label: x.name });
/** With the number of customers it stands for: “Kampala (10)”. */
const counted = (x: { id: string; n: number }, name = x.id) => ({ value: x.id, label: `${name} (${count(x.n)})` });

function Group({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div className="space-y-3">
      <h3 className="border-b pb-1.5 text-sm font-semibold">{title}</h3>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">{children}</div>
    </div>
  );
}

/** A rule that is met by any of the chosen values. */
function Pick({ label, k, r, set, options }: { label: string; k: string; r: Rules; set: SetRule; options: Array<{ value: string; label: string }> }) {
  // a list with nothing to choose from only takes room, unless a saved rule uses it
  if (options.length === 0 && listOf(r, k).length === 0) return null;
  return <Field label={label}><MultiSelect label={label} allLabel={tx('Any')} values={listOf(r, k)} onChange={(v) => set(k, v)} options={options} /></Field>;
}

/** A whole number or an amount; empty takes the rule away. */
function NumberRule({ label, k, r, set, min = 0, step = 1, unit }: { label: string; k: string; r: Rules; set: SetRule; min?: number; step?: number | 'any'; unit?: string }) {
  return (
    <Field label={unit ? `${label} (${unit})` : label}>
      <Input type="number" min={min} step={step} value={typeof r[k] === 'number' ? String(r[k]) : ''}
        onChange={(e) => set(k, e.target.value === '' ? null : step === 1 ? Math.max(min, Math.trunc(Number(e.target.value))) : Math.max(min, Number(e.target.value)))} />
    </Field>
  );
}

const WHEN_KEYS = ['boughtWithinDays', 'notBoughtForDays', 'neverBought'] as const;

function CustomerRules({ r, set, names }: { r: Rules; set: SetRule; names?: Record<string, string> }) {
  const currency = useOrgCurrency();
  const { data: lk } = useAudienceLookups();
  const { data: crm } = useCrmLookups();
  // whoever may not look at products or customers gets no list to choose from, only the names already chosen
  const { write } = useMarketingRights();
  const may = useAuthStore((s) => s.hasPermission);
  const findProducts = write && may(PERMISSIONS.product.read);
  const findPeople = write && may(PERMISSIONS.partner.read);
  const products = useProductSearch({ enabled: findProducts });
  const people = useSearchPicker<{ id: string; name: string; code?: string | null }>({ key: 'partners', url: '/partners', params: { type: 'customer' }, enabled: findPeople, toOption: (x) => ({ value: x.id, label: x.name, code: x.code ?? undefined }) });
  const when = WHEN_KEYS.find((k) => r[k] !== undefined) ?? '';
  const chooseWhen = (v: string) => WHEN_KEYS.forEach((k) => set(k, k !== v ? null : k === 'neverBought' ? true : 60));
  const productDays = listOf(r, 'productIds').length > 0 || listOf(r, 'productCategoryIds').length > 0;
  return (
    <>
      <Group title={tx('Who they are')}>
        <Pick label={tx('Customer type')} k="customerTypes" r={r} set={set} options={(lk?.customerTypes ?? []).map((v) => counted(v, tx(v.id.charAt(0).toUpperCase() + v.id.slice(1).replace(/_/g, ' '))))} />
        <Pick label={tx('District')} k="districts" r={r} set={set} options={(lk?.districts ?? []).map((v) => counted(v))} />
        <Pick label={tx('Category')} k="categoryIds" r={r} set={set} options={(lk?.categories ?? []).map(option)} />
        <Pick label={tx('Branch')} k="branchIds" r={r} set={set} options={(lk?.branches ?? []).map(option)} />
        <Pick label={tx('Salesperson')} k="salespersonIds" r={r} set={set} options={(crm?.users ?? []).map(option)} />
        <Pick label={tx('Loyalty level')} k="levels" r={r} set={set} options={(lk?.levels ?? []).map((v) => counted(v))} />
        <NumberRule label={tx('New customer within the last … days')} k="newWithinDays" r={r} set={set} min={1} />
      </Group>
      <Group title={tx('When they bought')}>
        <Field label={tx('Last purchase')}>
          <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={when} onChange={(e) => chooseWhen(e.target.value)}>
            <option value="">{tx('Any')}</option>
            <option value="boughtWithinDays">{tx('Within the last … days')}</option>
            <option value="notBoughtForDays">{tx('Longer ago than … days')}</option>
            <option value="neverBought">{tx('Never bought anything')}</option>
          </select>
        </Field>
        {(when === 'boughtWithinDays' || when === 'notBoughtForDays') && <NumberRule key={when} label={tx('Days')} k={when} r={r} set={(k, v) => set(k, v ?? 1)} min={1} />}
      </Group>
      <Group title={tx('How much they bought')}>
        <NumberRule label={tx('Spent at least')} k="spentMin" r={r} set={set} step="any" unit={currency} />
        <NumberRule label={tx('Spent at most')} k="spentMax" r={r} set={set} step="any" unit={currency} />
        <NumberRule label={tx('Bought at least … times')} k="salesMin" r={r} set={set} />
        <NumberRule label={tx('Bought at most … times')} k="salesMax" r={r} set={set} />
        <NumberRule label={tx('Counted over the last … days (empty = always)')} k="periodDays" r={r} set={set} min={1} />
      </Group>
      <Group title={tx('What they bought')}>
        {(findProducts || listOf(r, 'productIds').length > 0) && (
          <Field label={tx('One of these products')}>
            <MultiSelect label={tx('One of these products')} allLabel={tx('Any')} values={listOf(r, 'productIds')} onChange={(v) => set('productIds', v)} options={products.options}
              names={namesOf(listOf(r, 'productIds'), names, products.labelOf)} onQueryChange={products.onQueryChange} loading={products.loading} footer={products.footer} />
          </Field>
        )}
        <Pick label={tx('Product category')} k="productCategoryIds" r={r} set={set} options={(lk?.productCategories ?? []).map(option)} />
        {productDays && <NumberRule label={tx('Within the last … days (empty = ever)')} k="productDays" r={r} set={set} min={1} />}
      </Group>
      {(findPeople || listOf(r, 'includeIds').length > 0 || listOf(r, 'excludeIds').length > 0) && (
        <Group title={tx('Particular people')}>
          {([['includeIds', tx('Also these customers')], ['excludeIds', tx('Never these customers')]] as const).map(([k, label]) => (
            <Field key={k} label={label}>
              <MultiSelect label={label} allLabel={tx('Nobody')} values={listOf(r, k)} onChange={(v) => set(k, v)} options={people.options} names={namesOf(listOf(r, k), names, people.labelOf)}
                onQueryChange={people.onQueryChange} loading={people.loading} footer={people.footer} />
            </Field>
          ))}
        </Group>
      )}
    </>
  );
}

const namesOf = (ids: string[], names: Record<string, string> | undefined, found: (id: string) => string | null) =>
  Object.fromEntries(ids.map((id) => [id, found(id) ?? names?.[id] ?? '…']));

function LeadRules({ r, set }: { r: Rules; set: SetRule }) {
  const { data: lk } = useCrmLookups();
  const { data: campaigns } = useCampaigns();
  return (
    <>
      <Group title={tx('Where they stand')}>
        <Pick label={tx('Kind')} k="kinds" r={r} set={set} options={[{ value: 'lead', label: tx('Leads') }, { value: 'opportunity', label: tx('Opportunities') }]} />
        <Pick label={tx('Status')} k="statuses" r={r} set={set} options={[{ value: 'open', label: tx('Open') }, { value: 'won', label: tx('Won') }, { value: 'lost', label: tx('Lost') }]} />
        <Pick label={tx('Stage')} k="stageIds" r={r} set={set} options={(lk?.stages ?? []).filter((s) => s.isActive).map(option)} />
        <Pick label={tx('Lost reason')} k="lostReasonIds" r={r} set={set} options={(lk?.lostReasons ?? []).map(option)} />
      </Group>
      <Group title={tx('Where they came from')}>
        <Pick label={tx('Source')} k="sourceIds" r={r} set={set} options={(lk?.sources ?? []).map(option)} />
        <Pick label={tx('Campaign')} k="campaignIds" r={r} set={set} options={(campaigns ?? []).map(option)} />
        <NumberRule label={tx('Created within the last … days')} k="createdWithinDays" r={r} set={set} min={1} />
        <NumberRule label={tx('Created longer ago than … days')} k="createdBeforeDays" r={r} set={set} min={1} />
      </Group>
      <Group title={tx('Who looks after them')}>
        <Pick label={tx('Salesperson')} k="ownerIds" r={r} set={set} options={(lk?.users ?? []).map(option)} />
        <Pick label={tx('Sales team')} k="teamIds" r={r} set={set} options={(lk?.teams ?? []).map(option)} />
        <Pick label={tx('Tags')} k="tagIds" r={r} set={set} options={(lk?.tags ?? []).map(option)} />
      </Group>
    </>
  );
}

/** Records that the people of an audience agreed to messages, with how they did. Whoever opted out stays out. */
function ConsentDialog({ a, channel, n, onClose }: { a: Audience; channel: Channel; n: number; onClose: () => void }) {
  const [note, setNote] = useState('');
  const save = useMarketingMutation(marketingApi.audienceConsent);
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Record that they agreed to {{channel}}', { channel: CHANNEL_LABEL[channel] })}</DialogTitle>
          <DialogDescription>{tx('For everybody in “{{name}}” who has not agreed yet ({{n}}). Whoever opted out stays out. Only do this when they really said yes.', { n: count(n), name: a.name })}</DialogDescription>
        </DialogHeader>
        <form className="space-y-4" onSubmit={(e) => { e.preventDefault(); void act(save.mutateAsync({ id: a.id, channel, note: note.trim() }), (r) => tx('Recorded. Number of people: {{n}}', { n: count(r.recorded) }), onClose); }}>
          <Field label={tx('How and when did they agree?')}><Textarea autoFocus rows={2} maxLength={300} value={note} placeholder={tx('For example: signed the customer card in the shop')} onChange={(e) => setNote(e.target.value)} /></Field>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!note.trim() || save.isPending}><UserPlus className="me-1.5 h-4 w-4" />{tx('Record')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
