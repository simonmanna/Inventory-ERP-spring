import { useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { AlertTriangle, Info, Send } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { Skeleton } from '@/components/ui/skeleton';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { OptionalSelect } from '@/pages/fleet/fleet-ui';
import { afterSave } from '@/pages/performance/after-save';
import { useAuthStore } from '@/stores/auth.store';
import { apiErrorMessage } from '@/lib/api-error';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import {
  CHANNELS, CHANNEL_LABEL, NOTE_LABEL, PROBLEM_LABEL, reasonLabel, useMarketingSettings, useWhatsAppTemplates, type Channel, type Reach,
  type ReachReason, type Sample, type Trigger,
} from '@/features/crm/marketing-api';
import { Field } from '../crm-ui';
import { CHANNEL_ICON, count, useMarketingRights, type ContentDraft } from './helpers';

/** Shared parts of the marketing screens (ADR-S109). */

export function ChannelName({ channel, className }: { channel: Channel; className?: string }) {
  const Icon = CHANNEL_ICON[channel];
  return <span className={cn('inline-flex items-center gap-1.5 whitespace-nowrap', className)}><Icon className="h-4 w-4 text-muted-foreground" />{CHANNEL_LABEL[channel]}</span>;
}

// ------------------------------------------------------------------ who gets it

const LEFT_OUT: ReachReason[] = ['no_address', 'opted_out', 'no_consent', 'duplicate'];

/** Why the others of a list get nothing: one line per reason that applies. */
export function LeftOut({ reach, className }: { reach: Reach; className?: string }) {
  const rows = LEFT_OUT.filter((r) => reach[r] > 0);
  if (rows.length === 0) return null;
  return (
    <ul className={cn('space-y-0.5 text-xs text-muted-foreground', className)}>
      {rows.map((r) => <li key={r} className="flex justify-between gap-3"><span>{reasonLabel(r)}</span><span className="tabular-nums">{count(reach[r])}</span></li>)}
    </ul>
  );
}

/** What still stands in the way (red) and what is good to know (blue). */
export function Findings({ problems, notes = [] }: { problems: string[]; notes?: string[] }) {
  if (problems.length + notes.length === 0) return null;
  return (
    <ul className="space-y-1.5 text-sm">
      {problems.map((p) => <li key={p} className="flex gap-2 text-rose-700 dark:text-rose-300"><AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />{PROBLEM_LABEL[p] ?? p}</li>)}
      {notes.map((n) => <li key={n} className="flex gap-2 text-muted-foreground"><Info className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />{NOTE_LABEL[n] ?? n}</li>)}
    </ul>
  );
}

/** The message as somebody gets it. The e-mail runs in a frame of its own that may do nothing. */
export function SamplePreview({ channel, sample }: { channel: Channel; sample: Sample }) {
  if (channel === 'email') {
    return (
      <div className="overflow-hidden rounded-xl border">
        <p className="border-b bg-muted/40 px-3 py-2 text-sm font-medium" dir="auto">{sample.subject || <span className="text-muted-foreground">{tx('No subject yet')}</span>}</p>
        <iframe title={tx('Preview')} sandbox="" srcDoc={sample.html ?? ''} className="h-[27rem] w-full bg-white" />
      </div>
    );
  }
  return (
    <div className="rounded-xl bg-muted/50 p-4">
      <p dir="auto" className={cn('max-w-[34ch] whitespace-pre-wrap break-words rounded-2xl rounded-ss-sm px-3.5 py-2.5 text-sm shadow-sm',
        channel === 'whatsapp' ? 'bg-emerald-100 text-emerald-950 dark:bg-emerald-900/60 dark:text-emerald-50' : 'bg-card')}>
        {sample.text || <span className="text-muted-foreground">{tx('No text yet')}</span>}
      </p>
    </div>
  );
}

// ------------------------------------------------------------------ writing a message

const brace = (name: string) => `{{${name}}}`;
const PERSONAL: Array<[string, string]> = [
  ['first_name', tx('First name')], ['name', tx('Full name')], ['company', tx('Their company')], ['salesperson', tx('Salesperson')], ['organization', tx('Our name')],
];
const QUOTATION: Array<[string, string]> = [
  ['quotation_number', tx('Quotation number')], ['quotation_total', tx('Quotation total')], ['quotation_valid_until', tx('Valid until')],
];

/** Buttons that put a placeholder where the cursor is. */
function Placeholders({ names, onPick, disabled }: { names: Array<[string, string]>; onPick: (text: string) => void; disabled?: boolean }) {
  return (
    <div className="flex flex-wrap items-center gap-1.5 text-xs">
      <span className="text-muted-foreground">{tx('Insert')}</span>
      {names.map(([name, label]) => (
        <button key={name} type="button" disabled={disabled} title={brace(name)} onMouseDown={(e) => e.preventDefault()} onClick={() => onPick(brace(name))}
          className="rounded-full border px-2 py-0.5 hover:bg-muted disabled:opacity-50">{label}</button>
      ))}
    </div>
  );
}

/** Channel, text, link and, for WhatsApp, the approved template with its values. Used by messages and follow-ups. */
export function ContentFields({ value, onChange, trigger, disabled }: {
  value: ContentDraft; onChange: (patch: Partial<ContentDraft>) => void; trigger?: Trigger; disabled?: boolean;
}) {
  const { data: settings } = useMarketingSettings();
  const body = useRef<HTMLTextAreaElement>(null);
  const names = trigger === 'open_quotation' ? [...PERSONAL, ...QUOTATION] : PERSONAL;
  const { channel } = value;
  const state = settings?.channels.find((c) => c.channel === channel);

  const insert = (text: string) => {
    const at = body.current;
    const from = at?.selectionStart ?? value.body.length;
    const to = at?.selectionEnd ?? from;
    onChange({ body: value.body.slice(0, from) + text + value.body.slice(to) });
    requestAnimationFrame(() => { at?.focus(); at?.setSelectionRange(from + text.length, from + text.length); });
  };

  return (
    <div className="space-y-4">
      <div className="space-y-1.5">
        <p className="text-sm font-medium" id="mkt-channel">{tx('Channel')}</p>
        <div className="grid grid-cols-1 gap-2 sm:grid-cols-3" role="radiogroup" aria-labelledby="mkt-channel">
          {CHANNELS.map((c) => {
            const Icon = CHANNEL_ICON[c];
            const ready = settings?.channels.find((x) => x.channel === c)?.ready;
            return (
              <button key={c} type="button" role="radio" aria-checked={c === channel} disabled={disabled} onClick={() => onChange({ channel: c })}
                className={cn('flex items-center gap-2 rounded-lg border px-3 py-2 text-start text-sm transition-colors hover:bg-muted/60 disabled:opacity-60', c === channel && 'border-primary bg-primary/5 font-medium')}>
                <Icon className="h-4 w-4 shrink-0 text-primary" />
                <span className="flex-1">{CHANNEL_LABEL[c]}</span>
                {settings && !ready && <span className="text-xs font-normal text-muted-foreground">{tx('not connected')}</span>}
              </button>
            );
          })}
        </div>
        {settings && state && !state.ready && <ConnectHint />}
      </div>

      {channel === 'whatsapp' ? <WhatsAppFields value={value} onChange={onChange} names={names} disabled={disabled} ready={!!state?.ready} /> : (
        <>
          {channel === 'email' && (
            <Field label={tx('Subject')}><Input dir="auto" maxLength={200} disabled={disabled} value={value.subject} onChange={(e) => onChange({ subject: e.target.value })} /></Field>
          )}
          <div className="space-y-1.5">
            <Field label={tx('Message')}>
              <Textarea ref={body} dir="auto" rows={channel === 'email' ? 10 : 5} disabled={disabled} value={value.body} onChange={(e) => onChange({ body: e.target.value })}
                placeholder={tx('Hello {{first_name}}, …', { first_name: brace('first_name') })} />
            </Field>
            <Placeholders names={[...names, ...(value.linkUrl.trim() ? [['link', tx('Link')] as [string, string]] : [])]} onPick={insert} disabled={disabled} />
          </div>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label={tx('Link (optional)')} hint={tx('Clicks on it are counted.')}>
              <Input type="url" inputMode="url" dir="ltr" disabled={disabled} value={value.linkUrl} placeholder="https://www.example.com/offer" onChange={(e) => onChange({ linkUrl: e.target.value })} />
            </Field>
            {channel === 'email' && value.linkUrl.trim() !== '' && (
              <Field label={tx('Text on the button')}><Input dir="auto" maxLength={60} disabled={disabled} value={value.linkLabel} onChange={(e) => onChange({ linkLabel: e.target.value })} /></Field>
            )}
          </div>
          <p className="text-xs text-muted-foreground">{tx('A way to opt out is added to every message.')}</p>
        </>
      )}
    </div>
  );
}

/** Says where a channel gets connected, to whoever may do that. */
export function ConnectHint() {
  const { configure } = useMarketingRights();
  return (
    <p className="text-xs text-muted-foreground">
      {tx('This channel has no account yet, so nothing can be sent on it.')}{' '}
      {configure ? <Link to="/crm/marketing/settings" className="text-primary hover:underline">{tx('Connect it in the marketing settings')}</Link> : tx('Ask an administrator to connect it.')}
    </p>
  );
}

function WhatsAppFields({ value, onChange, names, disabled, ready }: {
  value: ContentDraft; onChange: (patch: Partial<ContentDraft>) => void; names: Array<[string, string]>; disabled?: boolean; ready: boolean;
}) {
  const { data, isLoading, error, refetch } = useWhatsAppTemplates(ready && !disabled);
  const [last, setLast] = useState(0);
  const inputs = useRef<Array<HTMLInputElement | null>>([]);
  const key = value.templateName ? `${value.templateName}|${value.templateLanguage}` : '';
  const pick = (k: string) => {
    const t = data?.find((x) => `${x.name}|${x.language}` === k);
    onChange(t ? { templateName: t.name, templateLanguage: t.language, body: t.body, templateParams: t.variables.map((v) => ({ name: v, value: value.templateParams.find((p) => p.name === v)?.value ?? '' })) }
      : { templateName: '', templateLanguage: '', body: '', templateParams: [] });
  };
  const setValue = (i: number, v: string) => onChange({ templateParams: value.templateParams.map((p, j) => (j === i ? { ...p, value: v } : p)) });
  const options = (data ?? []).map((t) => ({ value: `${t.name}|${t.language}`, label: `${t.name} (${t.language})` }));
  if (key && !options.some((o) => o.value === key)) options.unshift({ value: key, label: `${value.templateName} (${value.templateLanguage})` });
  const uses = value.templateParams.some((p) => p.value.includes(brace('link')));
  return (
    <div className="space-y-4">
      <Field label={tx('WhatsApp template')} hint={tx('WhatsApp only takes marketing messages from a template that Meta has approved. You make templates in the WhatsApp Manager.')}>
        {isLoading ? <Skeleton className="h-9 w-full" /> : (
          <OptionalSelect value={key} onChange={pick} options={options} placeholder={tx('Choose a template')} noneLabel={tx('None')} disabled={disabled || (!ready && options.length === 0)} />
        )}
      </Field>
      {error && (
        <p className="text-sm text-rose-700 dark:text-rose-300">{apiErrorMessage(error, tx('The templates could not be read.'))}{' '}
          <button type="button" className="underline" onClick={() => refetch()}>{tx('Try again')}</button></p>
      )}
      {data && data.length === 0 && <p className="text-sm text-muted-foreground">{tx('This account has no approved template yet.')}</p>}
      {value.body && <p dir="auto" className="whitespace-pre-wrap rounded-lg bg-muted/50 p-3 text-sm">{value.body}</p>}
      {value.templateParams.length > 0 && (
        <div className="space-y-2">
          <p className="text-sm font-medium">{tx('What to put into the template')}</p>
          {value.templateParams.map((p, i) => (
            <label key={p.name} className="flex items-center gap-3 text-sm">
              <span className="w-24 shrink-0 truncate font-mono text-xs text-muted-foreground" title={p.name}>{brace(p.name)}</span>
              <Input ref={(el) => { inputs.current[i] = el; }} dir="auto" maxLength={300} disabled={disabled} value={p.value} onFocus={() => setLast(i)} onChange={(e) => setValue(i, e.target.value)} />
            </label>
          ))}
          <Placeholders names={[...names, ['link', tx('Link')]]} disabled={disabled} onPick={(t) => {
            const p = value.templateParams[last] ?? value.templateParams[0];
            const at = inputs.current[last]?.selectionStart ?? p.value.length;
            setValue(value.templateParams.indexOf(p), p.value.slice(0, at) + t + p.value.slice(at));
          }} />
        </div>
      )}
      {(uses || value.linkUrl) && (
        <Field label={tx('Link')} hint={tx('Clicks on it are counted.')}>
          <Input type="url" inputMode="url" dir="ltr" disabled={disabled} value={value.linkUrl} placeholder="https://www.example.com/offer" onChange={(e) => onChange({ linkUrl: e.target.value })} />
        </Field>
      )}
    </div>
  );
}

// ------------------------------------------------------------------ trying it out

/** Sends the message to one address of one's own before everybody gets it. */
export function TestDialog({ channel, onSend, onClose }: {
  channel: Channel; onSend: (to: string) => Promise<{ sent: boolean; to: string; reason: string | null }>; onClose: () => void;
}) {
  const email = useAuthStore((s) => s.user?.email) ?? '';
  const [to, setTo] = useState(channel === 'email' ? email : '');
  const [busy, setBusy] = useState(false);
  const [answer, setAnswer] = useState<string | null>(null);
  const submit = async () => {
    setBusy(true);
    setAnswer(null);
    await afterSave(onSend(to), (r) => {
      if (r.sent) {
        notify.success(tx('Test sent to {{to}}', { to: r.to }));
        onClose();
      } else setAnswer(r.reason ?? tx('The test was not accepted.'));
    }, (e) => setAnswer(apiErrorMessage(e, tx('That did not work. Please try again.'))));
    setBusy(false);
  };
  return (
    <Dialog open onOpenChange={(o) => !o && !busy && onClose()}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>{tx('Send a test')}</DialogTitle>
          <DialogDescription>{tx('One message to yourself, with the values of the first person on the list.')}</DialogDescription>
        </DialogHeader>
        <form className="space-y-4" onSubmit={(e) => { e.preventDefault(); void submit(); }}>
          <Field label={channel === 'email' ? tx('Your email address') : tx('Your phone number')}>
            <Input autoFocus dir="ltr" type={channel === 'email' ? 'email' : 'tel'} value={to} onChange={(e) => setTo(e.target.value)} />
          </Field>
          {answer && <p role="alert" className="text-sm text-rose-700 dark:text-rose-300">{answer}</p>}
          <DialogFooter>
            <Button type="button" variant="outline" disabled={busy} onClick={onClose}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={busy || !to.trim()}><Send className="me-1.5 h-4 w-4" />{busy ? tx('Sending…') : tx('Send test')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

/** A setting or fact with its name on the left. */
export function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 py-1.5 text-sm">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="min-w-0 text-end font-medium">{children}</dd>
    </div>
  );
}
