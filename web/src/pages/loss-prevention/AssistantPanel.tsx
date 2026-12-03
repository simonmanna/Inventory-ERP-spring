import { useState } from 'react';
import { Sparkles } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import {
  useLpAssistantDraft, useLpAssistantSettings, useSaveLpAssistantSettings, type AssistantDraft,
} from '@/features/loss-prevention/api';

/**
 * AI-6 (ADR-S102): asks the organization's AI assistant for a draft (a case narrative or the day's summary). The
 * server shows a draft only when it cites the records and accuses no one; nothing is saved to the case.
 */
export function AssistantDraftButton({ caseId }: { caseId?: string }) {
  const draft = useLpAssistantDraft();
  const [result, setResult] = useState<AssistantDraft | null>(null);
  const ask = () => draft.mutate(caseId ? { caseId } : {}, {
    onSuccess: setResult,
    onError: (e) => notify.error(apiMessage(e, tx('The assistant could not answer'))),
  });
  return (
    <div className="space-y-2">
      <Button size="sm" variant="outline" onClick={ask} disabled={draft.isPending}>
        <Sparkles className="mr-1 h-4 w-4" />{caseId ? tx('Draft a narrative (AI)') : tx('Draft the day’s summary (AI)')}
      </Button>
      {result && (
        <div className="space-y-1 rounded-md border bg-muted/30 p-3 text-sm">
          {result.status === 'ok' ? <p className="whitespace-pre-wrap">{result.text}</p> : <p className="text-muted-foreground">{result.message}</p>}
          <p className="text-xs text-muted-foreground">{tx(result.disclaimer)}</p>
        </div>
      )}
    </div>
  );
}

/** Settings (lp:configure): off by default; the key is write-only. */
export function AssistantSettingsPanel() {
  const settings = useLpAssistantSettings();
  const save = useSaveLpAssistantSettings();
  const [key, setKey] = useState('');
  const [model, setModel] = useState<string | null>(null);
  const s = settings.data;
  if (!s) return null;
  const submit = (body: Parameters<typeof save.mutate>[0]) => save.mutate(body, {
    onSuccess: () => { setKey(''); notify.success(tx('Saved')); },
    onError: (e) => notify.error(apiMessage(e, tx('Could not save the assistant settings'))),
  });
  return (
    <div className="space-y-3 text-sm">
      <p className="text-xs text-muted-foreground">{tx(s.note)}</p>
      <p>
        {tx('Status')}: <span className="font-medium">{s.enabled ? tx('On') : tx('Off')}</span> · {tx('Provider')}: {s.provider === 'anthropic' ? 'Claude (Anthropic)' : tx('OpenAI-compatible')} · {tx('Key stored')}: {s.keyConfigured ? tx('yes') : tx('no')}
      </p>
      <div className="grid gap-2 sm:grid-cols-2">
        <div className="space-y-1">
          <Label>{tx('Model')}</Label>
          <Input value={model ?? s.model ?? ''} placeholder={s.defaultModel} onChange={(e) => setModel(e.target.value)} />
        </div>
        <div className="space-y-1">
          <Label>{tx('API key (write-only)')}</Label>
          <Input type="password" autoComplete="off" value={key} onChange={(e) => setKey(e.target.value)} />
        </div>
      </div>
      <div className="flex flex-wrap gap-2">
        <Button size="sm" variant="outline" disabled={save.isPending}
          onClick={() => submit({ ...(key ? { apiKey: key } : {}), ...(model !== null ? { model } : {}) })}>{tx('Save')}</Button>
        <Button size="sm" disabled={save.isPending} onClick={() => submit({ enabled: !s.enabled })}>
          {s.enabled ? tx('Switch off') : tx('Switch on')}
        </Button>
      </div>
    </div>
  );
}
