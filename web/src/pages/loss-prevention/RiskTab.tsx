import { useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { DataTable, type Column } from '@/components/data-table';
import { DateRangeFilter, ListCard, ListToolbar } from '@/components/list';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import {
  useComputeLpRisk, useLpRisk, useLpRulePerformance, type RiskLevel, type RiskRow, type RulePerformanceRow,
} from '@/features/loss-prevention/api';
import { LEVEL_LABELS, METRIC_LABELS, per100, percent } from './risk';

const LEVEL_VARIANT: Record<RiskLevel, 'destructive' | 'secondary' | 'outline'> = {
  high: 'destructive', medium: 'secondary', low: 'outline', insufficient_data: 'outline',
};

function iso(d: Date) {
  return d.toISOString().slice(0, 10);
}

/**
 * Investigation priority (AI-1, ADR-S102): each cashier's rates per sale against peers of the same branch and role.
 * Needs lp:investigate. The priority says where to look first; it never says anyone did wrong.
 */
export function RiskTab() {
  const yesterday = new Date(Date.now() - 86_400_000);
  const [from, setFrom] = useState(iso(new Date(yesterday.getTime() - 29 * 86_400_000)));
  const [to, setTo] = useState(iso(yesterday));
  const [open, setOpen] = useState<RiskRow | null>(null);
  const risk = useLpRisk({ from, to });
  const compute = useComputeLpRisk();
  const run = () => compute.mutate({ from, to }, {
    onSuccess: (r) => notify.success(`${r.assessed} ${tx('people assessed')}`),
    onError: (e) => notify.error(apiMessage(e, tx('Could not compute the priorities'))),
  });

  const columns: Column<RiskRow>[] = [
    { key: 'subject', header: tx('Person'), render: (r) => r.subjectName ?? r.subjectId },
    { key: 'level', header: tx('Priority'), render: (r) => <Badge variant={LEVEL_VARIANT[r.level]}>{tx(LEVEL_LABELS[r.level])}</Badge> },
    { key: 'score', header: tx('Score'), render: (r) => r.score ?? '–' },
    { key: 'opportunities', header: tx('Sales handled'), render: (r) => r.opportunities },
    {
      key: 'top', header: tx('Main contribution'),
      render: (r) => {
        const top = r.contributions[0];
        if (!top || r.level === 'insufficient_data') return '–';
        return `${tx(METRIC_LABELS[top.metric] ?? top.metric)}: ${per100(top.rate)} ${tx('per 100 sales')} (${tx('peers')} ${per100(top.peerMedian)})`;
      },
    },
  ];

  return (
    <div className="space-y-4">
      <p className="rounded-md border border-amber-200 bg-amber-50 p-3 text-sm text-amber-900 dark:border-amber-900 dark:bg-amber-950/30 dark:text-amber-200">
        {tx('An investigation priority, not proof of wrongdoing. Rates per sale handled are compared with peers of the same branch and role; approved actions are left out, and every figure links the records behind it.')}
      </p>
      <ListToolbar>
        <DateRangeFilter from={from} to={to} onChange={(f, t) => { setFrom(f); setTo(t); }} />
        <Button size="sm" variant="outline" onClick={run} disabled={compute.isPending}>
          <RefreshCw className="mr-1 h-4 w-4" /> {tx('Compute for this period')}
        </Button>
        {risk.data?.computedAt && <span className="text-xs text-muted-foreground">{tx('Computed')} {dateTime(risk.data.computedAt)}</span>}
      </ListToolbar>
      <ListCard>
        <div className="overflow-x-auto">
          <DataTable columns={columns} data={risk.data?.rows ?? []} loading={risk.isLoading} getRowId={(r) => r.id}
            onRowClick={setOpen} emptyMessage={tx('No assessment for this period yet. Compute it, or wait for the nightly run.')} />
        </div>
      </ListCard>
      {open && <RiskDetail row={open} onClose={() => setOpen(null)} />}
    </div>
  );
}

function RiskDetail({ row, onClose }: { row: RiskRow; onClose: () => void }) {
  return (
    <section className="rounded-xl border p-4 text-sm" aria-label={tx('Contributions')}>
      <div className="mb-2 flex items-center justify-between gap-2">
        <h3 className="font-semibold">{row.subjectName ?? row.subjectId} · {tx('peer group')} {row.peerGroup.split('|')[1]}</h3>
        <Button size="sm" variant="ghost" onClick={onClose}>{tx('Close')}</Button>
      </div>
      <div className="overflow-x-auto">
        <table className="w-full text-left text-xs">
          <thead><tr className="text-muted-foreground">
            <th className="py-1 pr-3">{tx('Metric')}</th><th className="pr-3">{tx('Count')}</th>
            <th className="pr-3">{tx('Per 100 sales')}</th><th className="pr-3">{tx('Peers (median)')}</th>
            <th className="pr-3">{tx('Robust z')}</th><th>{tx('Records')}</th>
          </tr></thead>
          <tbody>
            {row.contributions.map((c) => (
              <tr key={c.metric} className="border-t">
                <td className="py-1 pr-3">{tx(METRIC_LABELS[c.metric] ?? c.metric)}</td>
                <td className="pr-3">{c.incidents}</td>
                <td className="pr-3">{per100(c.rate)}</td>
                <td className="pr-3">{per100(c.peerMedian)}</td>
                <td className="pr-3">{c.z ?? '–'}</td>
                <td className="break-all font-mono text-[10px] text-muted-foreground">{c.eventIds.slice(0, 5).join(', ')}{c.eventIds.length > 5 ? ' …' : ''}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}

/** How each rule's cases turned out (AI-1): precision on adjudicated cases only; advice is never applied. */
export function RulePerformancePanel() {
  const yesterday = new Date(Date.now() - 86_400_000);
  const [from, setFrom] = useState(iso(new Date(yesterday.getTime() - 89 * 86_400_000)));
  const [to, setTo] = useState(iso(new Date()));
  const perf = useLpRulePerformance({ from, to });
  const columns: Column<RulePerformanceRow>[] = [
    { key: 'rule', header: tx('Rule'), render: (r) => <span><span className="font-mono">{r.ruleCode}</span> {tx(r.title)}</span> },
    { key: 'total', header: tx('Cases'), render: (r) => r.total },
    { key: 'confirmed', header: tx('Confirmed'), render: (r) => r.confirmed },
    { key: 'falseAlarm', header: tx('False alarms'), render: (r) => r.falseAlarm },
    { key: 'other', header: tx('Explained / inconclusive'), render: (r) => `${r.explained} / ${r.inconclusive}` },
    { key: 'unreviewed', header: tx('Not reviewed'), render: (r) => r.unreviewed },
    {
      key: 'precision', header: tx('Precision'),
      render: (r) => (
        <span className={r.noisy ? 'font-semibold text-amber-700 dark:text-amber-300' : ''} title={r.advice ? tx(r.advice) : undefined}>
          {percent(r.precision)}{r.noisy ? ` · ${tx('noisy')}` : ''}
        </span>
      ),
    },
  ];
  return (
    <div className="space-y-2">
      <ListToolbar><DateRangeFilter from={from} to={to} onChange={(f, t) => { setFrom(f); setTo(t); }} /></ListToolbar>
      <p className="text-xs text-muted-foreground">{perf.data ? tx(perf.data.note) : null}</p>
      <ListCard>
        <div className="overflow-x-auto">
          <DataTable columns={columns} data={perf.data?.rows ?? []} loading={perf.isLoading} getRowId={(r) => r.ruleCode}
            emptyMessage={tx('No cases in this period.')} />
        </div>
      </ListCard>
    </div>
  );
}
