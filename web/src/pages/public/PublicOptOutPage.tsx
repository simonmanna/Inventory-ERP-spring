import { useCallback, useEffect, useState } from 'react';
import { useParams } from 'react-router';
import { BellOff, CheckCircle2, Loader2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { getApiBaseUrl } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { CHANNEL_LABEL, type Channel } from '@/features/crm/marketing-api';

interface Info { test: boolean; organization?: string; channel?: Channel; address?: string; optedOut?: boolean }

/** Where the opt-out link of a marketing message leads (ADR-S109): one press ends it, another takes it back. No login. */
export function PublicOptOutPage() {
  const { token = '' } = useParams();
  const base = `${getApiBaseUrl()}/public/crm/marketing`;
  const [info, setInfo] = useState<Info | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [everything, setEverything] = useState(false);

  const call = useCallback(async (path: string, body?: object) => {
    setError(null);
    try {
      const r = await fetch(`${base}/${path}/${encodeURIComponent(token)}`, {
        method: body ? 'POST' : 'GET', credentials: 'omit', ...(body ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {}),
      });
      const out = await r.json().catch(() => ({}));
      if (!r.ok) throw new Error(r.status === 429 ? tx('Too many attempts. Please wait a minute and try again.') : r.status === 404 ? tx('This link is not valid.') : tx('Something went wrong. Please try again.'));
      setInfo(out);
    } catch (e) {
      // a connection that failed has the browser's own words, which help nobody
      setError(e instanceof TypeError ? tx('Something went wrong. Please try again.') : (e as Error).message);
    }
  }, [base, token]);
  useEffect(() => { void call('opt-out'); }, [call]);
  const press = async (path: string, body: object) => { setBusy(true); await call(path, body); setBusy(false); };

  return (
    <div className="flex min-h-screen items-start justify-center bg-muted/30 px-4 py-10 sm:items-center">
      <main className="w-full max-w-md space-y-4 rounded-2xl border bg-card p-6 text-center shadow-sm">
        {!info && !error && <Loader2 className="mx-auto my-8 h-6 w-6 animate-spin text-muted-foreground" aria-label={tx('Loading')} />}
        {error && <p role="alert" className="text-sm text-rose-700 dark:text-rose-300">{error}</p>}
        {error && !info && <Button variant="outline" onClick={() => call('opt-out')}>{tx('Try again')}</Button>}
        {info?.test && <p className="py-6 text-sm">{tx('This is the opt-out page of a test message. In a real message the person could stop the messages here.')}</p>}
        {info && !info.test && (info.optedOut ? (
          <>
            <CheckCircle2 className="mx-auto h-10 w-10 text-emerald-600" aria-hidden />
            <h1 className="text-lg font-semibold">{tx('You get no more messages')}</h1>
            <p className="text-sm text-muted-foreground">{tx('{{organization}} does not write to {{address}} any more ({{channel}}). Messages about your orders are not affected.', { organization: info.organization!, address: info.address!, channel: CHANNEL_LABEL[info.channel!] })}</p>
            <Button variant="outline" disabled={busy} onClick={() => press('opt-in', {})}>{busy ? tx('Working…') : tx('That was a mistake, keep writing to me')}</Button>
          </>
        ) : (
          <>
            <BellOff className="mx-auto h-10 w-10 text-primary" aria-hidden />
            <h1 className="text-lg font-semibold">{tx('Stop messages from {{organization}}?', { organization: info.organization! })}</h1>
            <p className="text-sm text-muted-foreground">{CHANNEL_LABEL[info.channel!]} · <span dir="ltr">{info.address}</span></p>
            <label className="flex items-center justify-center gap-2 text-sm"><input type="checkbox" className="h-4 w-4 accent-primary" checked={everything} onChange={(e) => setEverything(e.target.checked)} />{tx('Also by email, SMS and WhatsApp')}</label>
            <Button className="w-full" disabled={busy} onClick={() => press('opt-out', { everything })}>{busy ? tx('Working…') : tx('Stop the messages')}</Button>
          </>
        ))}
      </main>
    </div>
  );
}
