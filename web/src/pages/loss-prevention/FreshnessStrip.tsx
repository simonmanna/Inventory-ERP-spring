import { AlertTriangle, Cpu, Database, RefreshCw, Video } from 'lucide-react';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import type { Freshness, SourceStatus } from '@/features/loss-prevention/api';
import { age, sortSources, sourceLabel } from './freshness';

const STATUS_STYLE: Record<SourceStatus, string> = {
  live: 'border-emerald-200 bg-emerald-50 text-emerald-800 dark:border-emerald-900 dark:bg-emerald-950/40 dark:text-emerald-200',
  recent: 'border-sky-200 bg-sky-50 text-sky-800 dark:border-sky-900 dark:bg-sky-950/40 dark:text-sky-200',
  stale: 'border-slate-200 bg-slate-50 text-slate-700 dark:border-slate-800 dark:bg-slate-900/60 dark:text-slate-300',
  replay: 'border-amber-200 bg-amber-50 text-amber-900 dark:border-amber-900 dark:bg-amber-950/40 dark:text-amber-200',
};
const STATUS_LABEL: Record<SourceStatus, string> = {
  live: tx('Live'), recent: tx('Last 24 h'), stale: tx('Stale'), replay: tx('Replay / demo'),
};

/**
 * Where the overview's figures come from (AI-0, ADR-S102): each ledger source with its last event, the edge agents'
 * heartbeat and the last reconciliation run. A replayed demo gets a banner of its own.
 */
export function FreshnessStrip({ freshness, now }: { freshness: Freshness; now: number }) {
  const warn = freshness.state !== 'live';
  const sources = sortSources(freshness.sources);
  const heartbeat = age(freshness.agents.lastHeartbeatAt, now);
  const run = age(freshness.lastRunAt, now);
  return (
    <section aria-label={tx('Data sources')}
      className={cn('rounded-xl border p-3 text-sm', warn
        ? 'border-amber-300 bg-amber-50/70 dark:border-amber-900 dark:bg-amber-950/20' : 'bg-muted/30')}>
      {warn && (
        <p className="mb-2 flex items-start gap-2 font-medium text-amber-900 dark:text-amber-200">
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" aria-hidden />
          {tx(freshness.message)}
        </p>
      )}
      <div className="flex flex-wrap items-center gap-2">
        {sources.map((s) => (
          <span key={s.source} className={cn('inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs', STATUS_STYLE[s.status])}
            title={`${s.events.toLocaleString()} ${tx('events in 90 days')} · ${s.ingested24h.toLocaleString()} ${tx('received in 24 h')}`}>
            {s.kind === 'edge' ? <Video className="h-3.5 w-3.5" aria-hidden /> : <Database className="h-3.5 w-3.5" aria-hidden />}
            <span className="font-semibold">{tx(sourceLabel(s.source, s.kind))}</span>
            <span>· {STATUS_LABEL[s.status]}</span>
            {s.lastOccurredAt && <span className="opacity-80">· {tx('last event')} {tx(age(s.lastOccurredAt, now) ?? '')}</span>}
          </span>
        ))}
        {sources.length === 0 && <span className="text-xs text-muted-foreground">{tx('No events yet.')}</span>}
        <span className="inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs text-muted-foreground">
          <Cpu className="h-3.5 w-3.5" aria-hidden />
          {tx('Edge agents')}: {freshness.agents.online}/{freshness.agents.active} {tx('online')}
          {heartbeat && <> · {tx('heartbeat')} {tx(heartbeat)}</>}
        </span>
        <span className="inline-flex items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs text-muted-foreground">
          <RefreshCw className="h-3.5 w-3.5" aria-hidden />
          {tx('Last reconciliation')}: {run ? tx(run) : tx('never')}
        </span>
      </div>
    </section>
  );
}
