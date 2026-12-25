import { useEffect, useState } from 'react';
import { Link } from 'react-router';
import { ArrowLeft, FileDown, Send, ShieldCheck } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';
import { apiMessage, notify } from '@/lib/notify';
import {
  downloadBrief, useAdvisorOutbound, useAdvisorSettings, useAskAdvisor, useSaveAdvisorSettings,
  type AdvisorCard, type AdvisorCategory, type AdvisorFact, type NarrativeStatus,
} from '@/features/decision/api';
import { Pill, amount, useDecisionRights } from './shared';

const input = 'h-9 w-full rounded-md border bg-background px-2 text-sm';
const primary = 'inline-flex h-9 items-center gap-1.5 rounded-md bg-primary px-3 text-sm text-primary-foreground disabled:opacity-50';
const secondary = 'inline-flex h-9 items-center gap-1.5 rounded-md border px-3 text-sm hover:bg-muted disabled:opacity-50';

/** Questions the rules answer (DC-ADV-1). */
function suggestions(): string[] {
  return [
    tx('What should I do today?'), tx('How is cash?'), tx('How is the business doing?'), tx('Why did profit change?'),
    tx('What is the revenue forecast?'), tx('Which products will run out?'), tx('Which customers pay late?'),
    tx('Which decisions are due for review?'),
  ];
}

function factValue(f: AdvisorFact): string {
  if (f.value == null) return '—';
  switch (f.unit) {
    case 'money': return amount(f.value);
    case 'percent': return `${Number(f.value).toLocaleString(undefined, { maximumFractionDigits: 1 })} %`;
    case 'count': return Number(f.value).toLocaleString();
    case 'months': return `${Number(f.value).toLocaleString(undefined, { maximumFractionDigits: 1 })} ${tx('months')}`;
    case 'days': return `${Number(f.value).toLocaleString(undefined, { maximumFractionDigits: 0 })} ${tx('days')}`;
    case 'points': return Number(f.value).toLocaleString(undefined, { maximumFractionDigits: 1 });
    default: return String(f.value);
  }
}

function confidenceText(c: AdvisorCard['confidence']): string {
  return c === 'high' ? tx('High confidence') : c === 'medium' ? tx('Medium confidence') : c === 'low' ? tx('Low confidence') : tx('No data yet');
}

function narrativeText(s: NarrativeStatus): string {
  switch (s) {
    case 'ok': return tx('Written by the AI from the figures above; every figure was checked against them.');
    case 'rejected': return tx('The AI narrative stated a figure that is not in the data and is not shown.');
    case 'refused': return tx('The AI provider declined to write a narrative.');
    case 'error': return tx('The AI provider did not answer. The figures above are complete without it.');
    case 'limit': return tx("The advisor's daily limit is reached. The figures above are complete without it.");
    default: return '';
  }
}

function categoryText(c: AdvisorCategory): string {
  return c === 'aggregates' ? tx('Totals and ratios (no names)') : c === 'products' ? tx('Product names') : tx('Customer names');
}

function Card({ card }: { card: AdvisorCard }) {
  return (
    <article className="space-y-3 rounded-xl border p-4" aria-live="polite">
      <div className="flex flex-wrap items-center gap-2">
        <Pill tone={card.confidence === 'high' ? 'good' : card.confidence === 'medium' ? 'info' : 'muted'}>{confidenceText(card.confidence)}</Pill>
        {card.asOf && <span className="text-xs text-muted-foreground">{`${tx('As of')} ${card.asOf}`}</span>}
      </div>
      <p className="text-base font-medium" dir="auto">{card.answer}</p>
      {card.data.length > 0 && (
        <table className="w-full text-sm">
          <tbody>
            {card.data.map((f, i) => (
              <tr key={`${f.label}-${i}`} className="border-b last:border-0">
                <td className="py-1.5 pe-3" dir="auto">{f.label}</td>
                <td className="py-1.5 text-end font-medium tabular-nums">{factValue(f)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {card.impact && <p className="text-sm"><span className="font-medium">{tx('Effect')}: </span><span dir="auto">{card.impact}</span></p>}
      {card.recommendation && <p className="rounded-lg bg-muted p-3 text-sm"><span className="font-medium">{tx('Recommendation')}: </span><span dir="auto">{card.recommendation}</span></p>}
      {card.assumptions.length > 0 && (
        <ul className="list-disc space-y-0.5 ps-5 text-xs text-muted-foreground">
          {card.assumptions.map((a) => <li key={a} dir="auto">{a}</li>)}
        </ul>
      )}
      {card.narrativeStatus !== 'off' && (
        <div className="rounded-lg border border-dashed p-3 text-sm">
          {card.narrative && <p className="mb-1" dir="auto">{card.narrative}</p>}
          <p className="text-xs text-muted-foreground">{narrativeText(card.narrativeStatus)}</p>
        </div>
      )}
      {card.links.length > 0 && (
        <div className="flex flex-wrap gap-3 text-sm">
          {card.links.map((l) => <Link key={l.to} to={l.to} className="text-primary hover:underline">{tx(l.label)}</Link>)}
        </div>
      )}
    </article>
  );
}

/** DC-ADV-5: switching on is the company's choice, with the provider's terms recorded and an acknowledgement. */
function SettingsPanel() {
  const q = useAdvisorSettings(true);
  const save = useSaveAdvisorSettings();
  const s = q.data;
  const [provider, setProvider] = useState('anthropic');
  const [model, setModel] = useState('');
  const [baseUrl, setBaseUrl] = useState('');
  const [apiKey, setApiKey] = useState('');
  const [cats, setCats] = useState<AdvisorCategory[]>(['aggregates']);
  const [note, setNote] = useState('');
  const [limit, setLimit] = useState('50');
  const [ack, setAck] = useState(false);
  useEffect(() => {
    if (!s) return;
    setProvider(s.provider); setModel(s.model ?? ''); setBaseUrl(s.baseUrl ?? ''); setCats(s.categories);
    setNote(s.retentionNote ?? ''); setLimit(String(s.dailyLimit));
  }, [s]);
  if (!s) return q.isError ? <p className="text-sm text-destructive">{apiMessage(q.error, tx('Settings could not be loaded.'))}</p> : null;
  const send = (enabled?: boolean) => {
    save.mutateAsync({
      enabled, provider, model: model.trim(), baseUrl: provider === 'openai_compatible' ? baseUrl.trim() : '',
      apiKey: apiKey ? apiKey : undefined, categories: cats, retentionNote: note.trim(), dailyLimit: Number(limit) || 50,
      acknowledge: enabled ? ack : undefined,
    }).then(() => { setApiKey(''); setAck(false); notify.success(tx('Saved')); },
      (err) => notify.error(apiMessage(err, tx('Could not save the settings'))));
  };
  const toggle = (c: AdvisorCategory) => setCats(cats.includes(c) ? cats.filter((x) => x !== c) : [...cats, c]);
  return (
    <section className="space-y-3 rounded-xl border p-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="flex items-center gap-2 font-medium"><ShieldCheck className="h-4 w-4" aria-hidden />{tx('AI narrative (optional)')}</h2>
        <Pill tone={s.enabled ? 'good' : 'muted'}>{s.enabled ? tx('On') : tx('Off')}</Pill>
      </div>
      <p className="text-sm text-muted-foreground">{tx('The answers above never need AI. When switched on, an external model also writes a short narrative of the figures. Only the data you allow below leaves the server, never record ids or the question asked, and every call is logged.')}</p>
      <div className="grid gap-3 md:grid-cols-2">
        <label className="space-y-1 text-sm">
          <span>{tx('Provider')}</span>
          <select className={input} value={provider} onChange={(e) => setProvider(e.target.value)}>
            <option value="anthropic">Anthropic</option>
            <option value="openai_compatible">{tx('OpenAI-compatible server')}</option>
          </select>
        </label>
        <label className="space-y-1 text-sm">
          <span>{tx('Model')}</span>
          <input className={input} value={model} maxLength={100} placeholder={provider === 'anthropic' ? s.defaultModel : ''} onChange={(e) => setModel(e.target.value)} />
        </label>
        {provider === 'openai_compatible' && (
          <label className="space-y-1 text-sm md:col-span-2">
            <span>{tx('Base URL (https)')}</span>
            <input className={input} value={baseUrl} maxLength={300} placeholder="https://" onChange={(e) => setBaseUrl(e.target.value)} />
          </label>
        )}
        <label className="space-y-1 text-sm">
          <span>{s.keyConfigured ? tx('API key (stored; type a new one to replace it)') : tx('API key')}</span>
          <input type="password" autoComplete="off" className={input} value={apiKey} maxLength={500} onChange={(e) => setApiKey(e.target.value)} />
        </label>
        <label className="space-y-1 text-sm">
          <span>{tx('Narratives per day')}</span>
          <input type="number" min={1} max={1000} className={input} value={limit} onChange={(e) => setLimit(e.target.value)} />
        </label>
      </div>
      <fieldset className="space-y-1 text-sm">
        <legend className="mb-1">{tx('Data that may be sent')}</legend>
        {(['aggregates', 'products', 'customers'] as AdvisorCategory[]).map((c) => (
          <label key={c} className="flex items-center gap-2">
            <input type="checkbox" checked={cats.includes(c)} disabled={c === 'aggregates'} onChange={() => toggle(c)} />
            <span>{categoryText(c)}</span>
          </label>
        ))}
        <p className="text-xs text-muted-foreground">{tx('Names not allowed here are replaced by aliases such as customer-1. Staff names, credentials and line-level personal data are never sent.')}</p>
      </fieldset>
      <label className="block space-y-1 text-sm">
        <span>{tx("Provider's data retention and privacy terms")}</span>
        <textarea className="min-h-[4rem] w-full rounded-md border bg-background p-2 text-sm" value={note} maxLength={1000} onChange={(e) => setNote(e.target.value)} />
      </label>
      {s.acknowledgedAt && <p className="text-xs text-muted-foreground">{`${tx('Switched on')} ${dateTime(s.acknowledgedAt)}`}</p>}
      {!s.enabled && (
        <label className="flex items-start gap-2 text-sm">
          <input type="checkbox" className="mt-1" checked={ack} onChange={(e) => setAck(e.target.checked)} />
          <span>{tx('I confirm that the data listed above may be sent to this provider on these terms.')}</span>
        </label>
      )}
      <div className="flex flex-wrap gap-2">
        <button type="button" className={secondary} disabled={save.isPending} onClick={() => send()}>{tx('Save')}</button>
        {s.enabled
          ? <button type="button" className={secondary} disabled={save.isPending} onClick={() => send(false)}>{tx('Switch off')}</button>
          : <button type="button" className={primary} disabled={save.isPending || !ack} onClick={() => send(true)}>{tx('Switch on')}</button>}
      </div>
    </section>
  );
}

/** DC-ADV-6: what left the server: categories, size and the payload's fingerprint, never the payload. */
function OutboundLog() {
  const q = useAdvisorOutbound(true);
  const rows = q.data ?? [];
  return (
    <section className="space-y-2 rounded-xl border p-4">
      <h2 className="font-medium">{tx('Data sent to the provider')}</h2>
      {rows.length === 0 ? <p className="text-sm text-muted-foreground">{tx('Nothing has been sent.')}</p> : (
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead><tr className="border-b text-start text-xs text-muted-foreground">
              <th className="py-1 text-start">{tx('When')}</th><th className="text-start">{tx('Where')}</th>
              <th className="text-start">{tx('Data')}</th><th className="text-end">{tx('Size')}</th><th className="text-start">{tx('Result')}</th>
              <th className="text-start">{tx('Fingerprint')}</th>
            </tr></thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id} className="border-b last:border-0">
                  <td className="py-1 whitespace-nowrap">{dateTime(r.createdAt)}</td>
                  <td dir="ltr">{r.host}</td>
                  <td>{r.categories.map(categoryText).join(', ')}</td>
                  <td className="text-end tabular-nums">{`${r.bytes} B`}</td>
                  <td>{r.status}</td>
                  <td className="font-mono text-xs" dir="ltr">{r.payloadSha256.slice(0, 12)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

export function AdvisorPage() {
  const rights = useDecisionRights();
  const ask = useAskAdvisor();
  const [question, setQuestion] = useState('');
  const [busy, setBusy] = useState(false);
  const go = (text: string) => {
    const q = text.trim();
    if (!q) return;
    setQuestion(q);
    ask.mutate(q, { onError: (err) => notify.error(apiMessage(err, tx('The advisor could not answer'))) });
  };
  const brief = () => {
    setBusy(true);
    downloadBrief().catch((err) => notify.error(apiMessage(err, tx('The brief could not be made')))).finally(() => setBusy(false));
  };
  return (
    <div className="space-y-5 p-4 md:p-6">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Link to="/decision" className="rounded-lg border p-1.5 hover:bg-muted" aria-label={tx('Back to the Decision Center')}><ArrowLeft className="h-4 w-4 rtl:rotate-180" aria-hidden /></Link>
          <div>
            <h1 className="text-xl font-semibold">{tx('Business Advisor')}</h1>
            <p className="text-sm text-muted-foreground">{tx('Ask about your business. Answers come from the books and the Decision Center, with the figures behind them.')}</p>
          </div>
        </div>
        {rights.finance && <button type="button" className={secondary} disabled={busy} onClick={brief}><FileDown className="h-4 w-4" aria-hidden />{tx('Executive brief (PDF)')}</button>}
      </header>
      {rights.advisor ? (
        <>
          <form className="flex gap-2" onSubmit={(e) => { e.preventDefault(); go(question); }}>
            <input className={input} value={question} maxLength={500} placeholder={tx('For example: what should I do today?')} aria-label={tx('Question')} onChange={(e) => setQuestion(e.target.value)} />
            <button type="submit" className={primary} disabled={!question.trim() || ask.isPending}><Send className="h-4 w-4 rtl:rotate-180" aria-hidden />{tx('Ask')}</button>
          </form>
          <div className="flex flex-wrap gap-2">
            {suggestions().map((s) => <button key={s} type="button" className="rounded-full border px-3 py-1 text-sm hover:bg-muted" onClick={() => go(s)}>{s}</button>)}
          </div>
          {ask.isPending && <p className="text-sm text-muted-foreground">{tx('Working it out…')}</p>}
          {ask.data && !ask.isPending && <Card card={ask.data} />}
        </>
      ) : <p className="text-sm text-muted-foreground">{tx('You do not have access to the advisor.')}</p>}
      {rights.configure && <SettingsPanel />}
      {rights.configure && <OutboundLog />}
    </div>
  );
}
