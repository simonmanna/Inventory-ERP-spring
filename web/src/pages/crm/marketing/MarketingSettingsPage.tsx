import { useState, type FormEvent, type ReactNode } from 'react';
import { CheckCircle2, Copy, Plug, Plus, RefreshCw, Settings2, Trash2, TriangleAlert } from 'lucide-react';
import { useSearchParams } from 'react-router';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { Textarea } from '@/components/ui/textarea';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { DataTable, type Column } from '@/components/data-table';
import { DataTablePagination, FilterSelect, ListCard, ListPageHeader, SearchInput, StatusPill } from '@/components/list';
import { useAsk } from '@/components/ask-dialog';
import { dateTime } from '@/lib/format';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { useDebouncedValue } from '@/lib/use-debounced-value';
import {
  CHANNELS, CHANNEL_LABEL, PREFERENCE_SOURCE_LABEL, marketingApi, useMarketingAccounts, useMarketingMutation, useMarketingSettings, usePreferences,
  type Channel, type MarketingAccount, type MarketingSettings, type Preference, type Provider,
} from '@/features/crm/marketing-api';
import { ErrorState, Field } from '../crm-ui';
import { act, CHANNEL_ICON, useMarketingRights } from './helpers';
import { ChannelName, Fact } from './parts';

/** Accounts of the three channels, the rules every message keeps to, and who has opted out. */
export function MarketingSettingsPage() {
  const { configure } = useMarketingRights();
  const [params, setParams] = useSearchParams();
  const tab = configure ? params.get('tab') ?? 'accounts' : 'optouts';
  return (
    <div className="space-y-4">
      <ListPageHeader icon={Settings2} title={tx('Marketing settings')} description={tx('The accounts messages are sent with, the rules they keep to, and who does not want any.')} />
      <Tabs value={tab} onValueChange={(v) => setParams({ tab: v }, { replace: true })}>
        {configure && (
          <TabsList>
            <TabsTrigger value="accounts">{tx('Accounts')}</TabsTrigger>
            <TabsTrigger value="rules">{tx('Rules')}</TabsTrigger>
            <TabsTrigger value="optouts">{tx('Opt-outs')}</TabsTrigger>
          </TabsList>
        )}
        {configure && <TabsContent value="accounts"><Accounts /></TabsContent>}
        {configure && <TabsContent value="rules"><RulesTab /></TabsContent>}
        <TabsContent value="optouts"><Preferences /></TabsContent>
      </Tabs>
    </div>
  );
}

// ------------------------------------------------------------------ accounts

interface Entry { key: string; label: string; hint?: string; secret?: boolean; optional?: boolean; options?: Array<[string, string]>; start?: string; placeholder?: string }

const PROVIDERS: Record<Provider, { channel: Channel; name: string; help: string; fields: Entry[] }> = {
  smtp: {
    channel: 'email', name: tx('Mail server (SMTP)'), help: tx('Your mail provider shows these under “SMTP” or “outgoing mail”.'),
    fields: [
      { key: 'host', label: tx('Mail server'), placeholder: 'smtp.example.com' },
      { key: 'port', label: tx('Port'), start: '587' },
      { key: 'security', label: tx('Encryption'), start: 'starttls', options: [['starttls', 'STARTTLS'], ['ssl', 'SSL/TLS'], ['none', tx('None')]] },
      { key: 'username', label: tx('User name'), optional: true },
      { key: 'password', label: tx('Password'), secret: true, optional: true },
      { key: 'fromAddress', label: tx('Sender address'), placeholder: 'news@example.com' },
      { key: 'replyTo', label: tx('Replies go to'), optional: true },
    ],
  },
  africastalking: {
    channel: 'sms', name: "Africa's Talking", help: tx('In the Africa’s Talking dashboard: Settings, API key.'),
    fields: [
      { key: 'username', label: tx('User name') },
      { key: 'apiKey', label: tx('API key'), secret: true },
      { key: 'senderId', label: tx('Sender name or short code'), optional: true, hint: tx('Must be approved by the provider first.') },
    ],
  },
  twilio: {
    channel: 'sms', name: 'Twilio', help: tx('In the Twilio console: Account info.'),
    fields: [
      { key: 'accountSid', label: 'Account SID', placeholder: 'AC…' },
      { key: 'authToken', label: 'Auth token', secret: true },
      { key: 'from', label: tx('Sender number'), optional: true, placeholder: '+1…', hint: tx('This or a messaging service.') },
      { key: 'messagingServiceSid', label: 'Messaging Service SID', optional: true, placeholder: 'MG…' },
    ],
  },
  whatsapp_cloud: {
    channel: 'whatsapp', name: 'WhatsApp Cloud API', help: tx('In the Meta app: WhatsApp, API setup. Use a permanent access token of a system user.'),
    fields: [
      { key: 'phoneNumberId', label: 'Phone number ID' },
      { key: 'businessAccountId', label: 'WhatsApp Business Account ID', optional: true, hint: tx('Needed to choose templates.') },
      { key: 'accessToken', label: 'Access token', secret: true },
      { key: 'appSecret', label: 'App secret', secret: true, optional: true, hint: tx('Proves that delivery reports and replies come from Meta.') },
    ],
  },
};
const PROVIDER_IDS = Object.keys(PROVIDERS) as Provider[];

function Accounts() {
  const { data, isLoading, isError, refetch } = useMarketingAccounts();
  const { data: settings } = useMarketingSettings();
  const [editing, setEditing] = useState<MarketingAccount | null>(null);
  if (isLoading) return <Skeleton className="h-64 w-full" />;
  if (isError || !data) return <ErrorState message={tx('Could not load the accounts.')} onRetry={() => refetch()} />;
  return (
    <div className="space-y-4">
      {settings && !settings.publicUrl && (
        <p className="rounded-xl border border-amber-300 bg-amber-50 p-3 text-sm text-amber-950 dark:border-amber-500/40 dark:bg-amber-500/10 dark:text-amber-100">
          {tx('First enter the address of this system under “Rules”. Without it nobody could opt out, so nothing is sent.')}
        </p>
      )}
      <div className="grid grid-cols-1 gap-4 lg:grid-cols-3">
        {data.map((a) => <AccountCard key={a.channel} a={a} onEdit={() => setEditing(a)} />)}
      </div>
      {editing && <AccountDialog a={editing} onClose={() => setEditing(null)} />}
    </div>
  );
}

/** What a provider said about an account that works: its name, or the credit left on it. */
const said = (a: MarketingAccount) => (a.answer && a.provider === 'africastalking' ? tx('Credit left: {{amount}}', { amount: a.answer }) : a.answer ?? undefined);

function CopyLine({ label, value }: { label: string; value: string }) {
  return (
    <div className="space-y-1">
      <p className="text-xs text-muted-foreground">{label}</p>
      <div className="flex gap-2">
        <Input readOnly dir="ltr" className="h-8 text-xs" aria-label={label} value={value} onFocus={(e) => e.currentTarget.select()} />
        <Button size="icon" variant="outline" className="h-8 w-8 shrink-0" aria-label={tx('Copy')} onClick={() => navigator.clipboard?.writeText(value).then(() => notify.success(tx('Copied')))}><Copy className="h-3.5 w-3.5" /></Button>
      </div>
    </div>
  );
}

function AccountCard({ a, onEdit }: { a: MarketingAccount; onEdit: () => void }) {
  const Icon = CHANNEL_ICON[a.channel];
  const { ask, dialog } = useAsk();
  const check = useMarketingMutation(marketingApi.testAccount);
  const remove = useMarketingMutation(marketingApi.removeAccount);
  const p = a.provider ? PROVIDERS[a.provider] : null;
  const state = !p ? <StatusPill tone="neutral">{tx('Not connected')}</StatusPill>
    : a.problem ? <StatusPill tone="danger">{tx('Problem')}</StatusPill>
      : a.isActive ? <StatusPill tone="success">{tx('Connected')}</StatusPill> : <StatusPill tone="neutral">{tx('Off')}</StatusPill>;
  return (
    <section className="flex flex-col gap-3 rounded-2xl border bg-card p-5 shadow-sm" aria-label={CHANNEL_LABEL[a.channel]}>
      <div className="flex items-center gap-3">
        <span className="flex h-10 w-10 items-center justify-center rounded-lg bg-primary/10 text-primary"><Icon className="h-5 w-5" /></span>
        <div className="min-w-0 flex-1"><h2 className="font-semibold">{CHANNEL_LABEL[a.channel]}</h2>{p && <p className="truncate text-xs text-muted-foreground">{p.name}</p>}</div>
        {state}
      </div>
      {p ? (
        <>
          <dl className="divide-y">
            {p.fields.filter((f) => !f.secret && a.settings?.[f.key]).map((f) => <Fact key={f.key} label={f.label}><span className="break-all" dir="ltr">{f.options?.find(([v]) => v === a.settings![f.key])?.[1] ?? a.settings![f.key]}</span></Fact>)}
          </dl>
          {a.problem && <p className="flex gap-2 text-sm text-rose-700 dark:text-rose-300"><TriangleAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />{a.problem}</p>}
          {a.callbackUrl && <CopyLine label={a.channel === 'whatsapp' ? tx('Callback URL for the webhook in the Meta app') : tx('Address for delivery reports and replies')} value={a.callbackUrl} />}
          {a.verifyToken && a.callbackUrl && <CopyLine label={tx('Verify token')} value={a.verifyToken} />}
          {a.checkedAt && <p className="text-xs text-muted-foreground">{tx('Last checked {{at}}', { at: dateTime(a.checkedAt) })}</p>}
          <div className="mt-auto flex flex-wrap gap-2">
            <Button size="sm" variant="outline" onClick={onEdit}>{tx('Change')}</Button>
            <Button size="sm" variant="outline" disabled={check.isPending} onClick={() => act(check.mutateAsync(a.channel), null, (r) => (r.problem ? notify.error(r.answer ?? r.problem) : notify.success(tx('It works'), said(r))))}>
              <RefreshCw className="me-1.5 h-3.5 w-3.5" />{check.isPending ? tx('Checking…') : tx('Check')}
            </Button>
            <Button size="sm" variant="ghost" className="text-destructive" disabled={remove.isPending} onClick={async () => {
              if (await ask({
                title: tx('Disconnect {{channel}}?', { channel: CHANNEL_LABEL[a.channel] }), confirmLabel: tx('Disconnect'), destructive: true,
                description: tx('Its password or key is deleted. Messages and follow-ups on this channel stop until you connect an account again.'),
              }) !== null) await act(remove.mutateAsync(a.channel), tx('Disconnected'));
            }}><Trash2 className="me-1.5 h-3.5 w-3.5" />{tx('Disconnect')}</Button>
          </div>
        </>
      ) : (
        <>
          <p className="text-sm text-muted-foreground">{a.channel === 'email' ? tx('Send with your own mail account.') : a.channel === 'sms' ? tx('You need an account with an SMS provider. Each SMS costs money there.') : tx('You need a WhatsApp Business account with Meta. Marketing messages cost money there.')}</p>
          <Button className="mt-auto self-start" size="sm" onClick={onEdit}><Plug className="me-1.5 h-4 w-4" />{tx('Connect')}</Button>
        </>
      )}
      {dialog}
    </section>
  );
}

function AccountDialog({ a, onClose }: { a: MarketingAccount; onClose: () => void }) {
  const choices = PROVIDER_IDS.filter((p) => PROVIDERS[p].channel === a.channel);
  const [provider, setProvider] = useState<Provider>(a.provider ?? choices[0]);
  const [values, setValues] = useState<Record<string, string>>(a.settings ?? {});
  const [answer, setAnswer] = useState<MarketingAccount | null>(null);
  const save = useMarketingMutation(marketingApi.saveAccount);
  const p = PROVIDERS[provider];
  const stored = (key: string) => a.provider === provider && !!a.secrets?.includes(key);
  const value = (f: Entry) => values[f.key] ?? f.start ?? '';
  const missing = p.fields.some((f) => !f.optional && !value(f).trim() && !stored(f.key));
  const submit = (e: FormEvent) => {
    e.preventDefault();
    const pick = (secret: boolean) => Object.fromEntries(p.fields.filter((f) => !!f.secret === secret && value(f).trim() !== '').map((f) => [f.key, f.secret ? value(f) : value(f).trim()]));
    void act(save.mutateAsync({ channel: a.channel, provider, settings: pick(false), secrets: pick(true), isActive: true }), null, (r) => {
      if (r.problem) setAnswer(r);
      else {
        notify.success(tx('Connected'), said(r));
        onClose();
      }
    });
  };
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-h-[92vh] max-w-lg overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{tx('Connect {{channel}}', { channel: CHANNEL_LABEL[a.channel] })}</DialogTitle>
          <DialogDescription>{p.help}</DialogDescription>
        </DialogHeader>
        <form className="space-y-3" onSubmit={submit} autoComplete="off">
          {choices.length > 1 && (
            <Field label={tx('Provider')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={provider} onChange={(e) => { setProvider(e.target.value as Provider); setValues(a.provider === e.target.value ? a.settings ?? {} : {}); setAnswer(null); }}>
                {choices.map((c) => <option key={c} value={c}>{PROVIDERS[c].name}</option>)}
              </select>
            </Field>
          )}
          {p.fields.map((f) => (
            <Field key={`${provider}.${f.key}`} label={f.optional ? `${f.label} (${tx('optional')})` : f.label} hint={f.hint}>
              {f.options ? (
                <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={value(f)} onChange={(e) => setValues((v) => ({ ...v, [f.key]: e.target.value }))}>
                  {f.options.map(([v, label]) => <option key={v} value={v}>{label}</option>)}
                </select>
              ) : (
                <Input dir="ltr" type={f.secret ? 'password' : 'text'} autoComplete={f.secret ? 'new-password' : 'off'} value={value(f)} placeholder={stored(f.key) ? tx('Stored. Leave empty to keep it.') : f.placeholder}
                  onChange={(e) => setValues((v) => ({ ...v, [f.key]: e.target.value }))} />
              )}
            </Field>
          ))}
          {answer?.problem && <p role="alert" className="flex gap-2 text-sm text-rose-700 dark:text-rose-300"><TriangleAlert className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />{tx('Saved, but the provider answered: {{answer}}', { answer: answer.problem })}</p>}
          <p className="flex gap-2 text-xs text-muted-foreground"><CheckCircle2 className="h-4 w-4 shrink-0" aria-hidden />{tx('The account is checked when you save it. Nobody is written to. Passwords and keys are stored encrypted and never shown again.')}</p>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{answer ? tx('Close') : tx('Cancel')}</Button>
            <Button type="submit" disabled={missing || save.isPending}>{save.isPending ? tx('Checking…') : tx('Save and check')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

// ------------------------------------------------------------------ rules

function RulesTab() {
  const { data, isLoading, isError, refetch } = useMarketingSettings();
  if (isLoading) return <Skeleton className="h-64 w-full" />;
  if (isError || !data) return <ErrorState message={tx('Could not load the settings.')} onRetry={() => refetch()} />;
  return <RulesForm s={data} />;
}

const TEXTS = ['publicUrl', 'senderName', 'phoneCountryCode', 'quietFrom', 'quietTo', 'emailFooter', 'smsFooter'] as const;
type Texts = Record<(typeof TEXTS)[number], string>;

function Block({ title, hint, children }: { title: string; hint?: string; children: ReactNode }) {
  return (
    <section className="space-y-3 rounded-2xl border bg-card p-5 shadow-sm">
      <div><h2 className="font-semibold">{title}</h2>{hint && <p className="text-sm text-muted-foreground">{hint}</p>}</div>
      {children}
    </section>
  );
}

function RulesForm({ s }: { s: MarketingSettings }) {
  const [t, setT] = useState<Texts>(() => Object.fromEntries(TEXTS.map((k) => [k, k.startsWith('quiet') ? (s[k] ?? '').slice(0, 5) : s[k] ?? ''])) as Texts);
  const [limits, setLimits] = useState<Record<Channel, string>>({ email: String(s.emailDailyLimit), sms: String(s.smsDailyLimit), whatsapp: String(s.whatsappDailyLimit) });
  const [consent, setConsent] = useState<Record<Channel, boolean>>({ email: s.emailNeedsConsent, sms: s.smsNeedsConsent, whatsapp: s.whatsappNeedsConsent });
  const save = useMarketingMutation(marketingApi.saveSettings);
  const set = (k: keyof Texts) => (e: { target: { value: string } }) => setT((x) => ({ ...x, [k]: e.target.value }));
  const here = window.location.origin;
  const submit = (e: FormEvent) => {
    e.preventDefault();
    void act(save.mutateAsync({
      ...Object.fromEntries(TEXTS.map((k) => [k, t[k].trim() || null])),
      ...Object.fromEntries(CHANNELS.flatMap((c) => [[`${c}DailyLimit`, Number(limits[c])], [`${c}NeedsConsent`, consent[c]]])),
    }), tx('Saved'));
  };
  return (
    <form className="space-y-4" onSubmit={submit}>
      <Block title={tx('Sender')}>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label={tx('Address of this system')} hint={tx('Links in messages and the opt-out page open there, so it must be reachable from the internet.')} className="sm:col-span-2">
            <div className="flex gap-2">
              <Input type="url" dir="ltr" aria-label={tx('Address of this system')} value={t.publicUrl} placeholder="https://www.example.com" onChange={set('publicUrl')} />
              {t.publicUrl !== here && here.startsWith('https://') && <Button type="button" variant="outline" className="shrink-0" onClick={() => setT((x) => ({ ...x, publicUrl: here }))}>{tx('Use this address')}</Button>}
            </div>
          </Field>
          <Field label={tx('Sender name')} hint={tx('Shown on emails. Empty = {{name}}.', { name: s.organizationName })}><Input dir="auto" maxLength={60} value={t.senderName} onChange={set('senderName')} /></Field>
          <Field label={tx('Country code for phone numbers')} hint={tx('Added to numbers that start with 0.')}><Input dir="ltr" inputMode="numeric" maxLength={6} value={t.phoneCountryCode} placeholder={s.suggestedCountryCode ?? '256'} onChange={set('phoneCountryCode')} /></Field>
        </div>
      </Block>
      <Block title={tx('When and how many')} hint={tx('Nothing leaves in the quiet hours. What does not fit into a day leaves on the next.')}>
        <div className="grid grid-cols-2 gap-3 sm:max-w-md">
          <Field label={tx('Quiet from')}><Input type="time" required value={t.quietFrom} onChange={set('quietFrom')} /></Field>
          <Field label={tx('Quiet until')}><Input type="time" required value={t.quietTo} onChange={set('quietTo')} /></Field>
        </div>
        <div className="overflow-x-auto">
          <table className="w-full min-w-[30rem] text-sm">
            <thead><tr className="text-start text-xs text-muted-foreground"><th className="pb-2 text-start font-medium">{tx('Channel')}</th><th className="pb-2 text-start font-medium">{tx('At most per day')}</th><th className="pb-2 text-start font-medium">{tx('Who may be written to')}</th></tr></thead>
            <tbody>
              {CHANNELS.map((c) => (
                <tr key={c} className="border-t">
                  <td className="py-2 pe-4"><ChannelName channel={c} /></td>
                  <td className="py-2 pe-4"><Input type="number" min={1} max={100000} step={1} required className="h-9 w-28" aria-label={`${CHANNEL_LABEL[c]}: ${tx('At most per day')}`} value={limits[c]} onChange={(e) => setLimits((x) => ({ ...x, [c]: e.target.value }))} /></td>
                  <td className="py-2">
                    <select className="h-9 rounded-md border bg-background px-2 text-sm" aria-label={`${CHANNEL_LABEL[c]}: ${tx('Who may be written to')}`} value={consent[c] ? 'yes' : 'no'} onChange={(e) => setConsent((x) => ({ ...x, [c]: e.target.value === 'yes' }))}>
                      <option value="yes">{tx('Only who has agreed')}</option>
                      <option value="no">{tx('Everybody who has not opted out')}</option>
                    </select>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <p className="text-xs text-muted-foreground">{tx('The law on marketing messages differs by country. WhatsApp itself demands that people have agreed.')}</p>
      </Block>
      <Block title={tx('The line at the end')} hint={tx('Every email and SMS ends with it. It must contain {{link}}. Empty = the standard text.', { link: '{{opt_out_link}}' })}>
        <Field label={CHANNEL_LABEL.email}><Textarea dir="auto" rows={2} maxLength={400} value={t.emailFooter} placeholder={s.defaultEmailFooter} onChange={set('emailFooter')} /></Field>
        <Field label={CHANNEL_LABEL.sms}><Textarea dir="auto" rows={2} maxLength={400} value={t.smsFooter} placeholder={s.defaultSmsFooter} onChange={set('smsFooter')} /></Field>
      </Block>
      <Button type="submit" disabled={save.isPending}>{save.isPending ? tx('Saving…') : tx('Save')}</Button>
    </form>
  );
}

// ------------------------------------------------------------------ opt-outs

function Preferences() {
  const { write } = useMarketingRights();
  const [status, setStatus] = useState('opted_out');
  const [channel, setChannel] = useState('');
  const [typed, setTyped] = useState('');
  const [page, setPage] = useState(1);
  const [adding, setAdding] = useState(false);
  const q = useDebouncedValue(typed.trim());
  const { data, isLoading, isError, refetch } = usePreferences({ status, channel, q, page, pageSize: 25 });
  const back = <T,>(f: (v: T) => void) => (v: T) => { f(v); setPage(1); };
  const columns: Column<Preference>[] = [
    { key: 'address', header: tx('Address'), render: (x) => <><span className="font-medium" dir="ltr">{x.address}</span>{x.partnerName && <span className="block text-xs text-muted-foreground">{x.partnerName}</span>}</> },
    { key: 'channel', header: tx('Channel'), render: (x) => <ChannelName channel={x.channel} /> },
    { key: 'status', header: tx('Wish'), render: (x) => <StatusPill tone={x.status === 'opted_in' ? 'success' : 'danger'}>{x.status === 'opted_in' ? tx('Has agreed') : tx('No messages')}</StatusPill> },
    { key: 'source', header: tx('How'), render: (x) => <>{PREFERENCE_SOURCE_LABEL[x.source] ?? x.source}{x.note && <span className="block max-w-[40ch] text-xs text-muted-foreground" dir="auto">{x.note}</span>}</> },
    { key: 'when', header: tx('When'), className: 'whitespace-nowrap', render: (x) => <>{dateTime(x.changedAt)}{x.changedByName && <span className="block text-xs text-muted-foreground">{x.changedByName}</span>}</> },
  ];
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2">
        <SearchInput value={typed} onChange={back(setTyped)} placeholder={tx('Name or address…')} />
        <FilterSelect value={status} onChange={back(setStatus)} allLabel={tx('All wishes')} options={[{ value: 'opted_out', label: tx('No messages') }, { value: 'opted_in', label: tx('Has agreed') }]} />
        <FilterSelect value={channel} onChange={back(setChannel)} allLabel={tx('All channels')} options={CHANNELS.map((c) => ({ value: c, label: CHANNEL_LABEL[c] }))} />
        {write && <Button size="sm" className="ms-auto" onClick={() => setAdding(true)}><Plus className="me-1.5 h-4 w-4" />{tx('Record a wish')}</Button>}
      </div>
      {isError ? <ErrorState message={tx('Could not load the opt-outs.')} onRetry={() => refetch()} /> : (
        <ListCard><div className="overflow-x-auto"><DataTable columns={columns} data={data?.data ?? []} loading={isLoading} getRowId={(x) => x.id} cellClassName="py-2 px-4" headerRowClassName="h-9"
          emptyMessage={status === 'opted_out' && !q && !channel ? tx('Nobody has opted out.') : tx('Nobody here.')} /></div></ListCard>
      )}
      {data && data.meta.totalPages > 1 && <DataTablePagination page={data.meta.page} pageSize={data.meta.pageSize} total={data.meta.total} totalPages={data.meta.totalPages} onPageChange={setPage} noun="person" />}
      {adding && <WishDialog onClose={() => setAdding(false)} />}
    </div>
  );
}

function WishDialog({ onClose }: { onClose: () => void }) {
  const [f, setF] = useState({ channel: 'email' as Channel, address: '', status: 'opted_out' as Preference['status'], note: '' });
  const save = useMarketingMutation(marketingApi.savePreference);
  const agreed = f.status === 'opted_in';
  return (
    <Dialog open onOpenChange={(o) => !o && !save.isPending && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Record a wish')}</DialogTitle>
          <DialogDescription>{tx('For somebody who told you in person or by phone.')}</DialogDescription>
        </DialogHeader>
        <form className="space-y-3" onSubmit={(e) => { e.preventDefault(); void act(save.mutateAsync({ ...f, address: f.address.trim(), note: f.note.trim() || undefined }), tx('Saved'), onClose); }}>
          <div className="grid grid-cols-2 gap-3">
            <Field label={tx('Channel')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={f.channel} onChange={(e) => setF((x) => ({ ...x, channel: e.target.value as Channel, address: '' }))}>
                {CHANNELS.map((c) => <option key={c} value={c}>{CHANNEL_LABEL[c]}</option>)}
              </select>
            </Field>
            <Field label={tx('Wish')}>
              <select className="h-9 w-full rounded-md border bg-background px-2 text-sm" value={f.status} onChange={(e) => setF((x) => ({ ...x, status: e.target.value as Preference['status'] }))}>
                <option value="opted_out">{tx('No messages')}</option>
                <option value="opted_in">{tx('Has agreed')}</option>
              </select>
            </Field>
          </div>
          <Field label={f.channel === 'email' ? tx('Email address') : tx('Phone number')}>
            <Input autoFocus dir="ltr" type={f.channel === 'email' ? 'email' : 'tel'} value={f.address} onChange={(e) => setF((x) => ({ ...x, address: e.target.value }))} />
          </Field>
          <Field label={agreed ? tx('How and when did they agree?') : tx('Note (optional)')}><Input dir="auto" maxLength={300} value={f.note} onChange={(e) => setF((x) => ({ ...x, note: e.target.value }))} /></Field>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={save.isPending} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!f.address.trim() || (agreed && !f.note.trim()) || save.isPending}>{tx('Save')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
