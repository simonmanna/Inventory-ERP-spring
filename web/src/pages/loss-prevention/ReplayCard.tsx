import { useState } from 'react';
import { PlayCircle } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent } from '@/components/ui/card';
import { DateRangeFilter } from '@/components/list';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { type ReplayDay, type ReplayRun, type ReplayVerdict, useLpReplayRuns, useRunLpReplay } from '@/features/loss-prevention/api';

const VERDICT_LABEL: Record<ReplayVerdict, string> = { pass: 'Pass', fail: 'Fail', no_data: 'No data' };
const VERDICT_VARIANT: Record<ReplayVerdict, 'default' | 'destructive' | 'outline'> = {
  pass: 'default', fail: 'destructive', no_data: 'outline',
};
const DAY_LABEL: Record<ReplayDay['status'], string> = {
  identical: 'Identical', differs: 'Differs', not_correlated: 'Not correlated',
};

function iso(d: Date) {
  return d.toISOString().slice(0, 10);
}

/**
 * AI-4 replay regression (ADR-S102 §8): replays the camera rules against the correlations day by day. A pass is the
 * evidence a switch-over needs; it switches nothing. Running needs lp:configure, reading the runs lp:view.
 */
export function ReplayCard({ canConfigure }: { canConfigure: boolean }) {
  const yesterday = new Date(Date.now() - 86_400_000);
  const [from, setFrom] = useState(iso(new Date(yesterday.getTime() - 29 * 86_400_000)));
  const [to, setTo] = useState(iso(yesterday));
  const [shown, setShown] = useState<ReplayRun | null>(null);
  const runs = useLpReplayRuns();
  const replay = useRunLpReplay();
  const start = () => replay.mutate({ from, to }, {
    onSuccess: (r) => { setShown(r); notify.success(`${tx('Replay')}: ${tx(VERDICT_LABEL[r.verdict])}`); },
    onError: (e) => notify.error(apiMessage(e, tx('Could not run the replay'))),
  });
  const latest = runs.data?.[0];

  return (
    <Card>
      <CardContent className="space-y-3 p-4 text-sm">
        <div className="flex flex-wrap items-baseline justify-between gap-2">
          <h3 className="font-semibold">{tx('Replay regression')}</h3>
          <span className="text-xs text-muted-foreground">{tx('Shadow mode · engines do not read correlations')}</span>
        </div>
        <p className="text-xs text-muted-foreground">
          {tx('Each camera day is checked three ways: the rule findings, the correlations recomputed now, and the correlations stored. A pass means every day agrees; switching the rules over stays an owner decision.')}
        </p>
        {canConfigure && (
          <div className="flex flex-wrap items-center gap-2">
            <DateRangeFilter from={from} to={to} onChange={(f, t) => { setFrom(f); setTo(t); }} />
            <Button size="sm" variant="outline" onClick={start} disabled={replay.isPending || !from || !to}>
              <PlayCircle className="mr-1 h-4 w-4" /> {tx('Run replay')}
            </Button>
          </div>
        )}
        {runs.isError && <p className="text-destructive">{tx('Could not load the replay runs. Try again.')}</p>}
        {latest && !shown && <RunSummary run={latest} />}
        {shown && <RunSummary run={shown} />}
        {shown?.result && shown.result.length > 0 && <DayTable days={shown.result} />}
        {runs.data && runs.data.length > 1 && (
          <details className="text-xs">
            <summary className="cursor-pointer text-muted-foreground">{tx('Earlier runs')}</summary>
            <ul className="mt-1 space-y-1">
              {runs.data.slice(1).map((r) => (
                <li key={r.id} className="flex flex-wrap gap-2">
                  <Badge variant={VERDICT_VARIANT[r.verdict]}>{tx(VERDICT_LABEL[r.verdict])}</Badge>
                  <span className="tabular-nums">{r.fromDate} – {r.toDate}</span>
                  <span className="text-muted-foreground">{dateTime(r.createdAt)}</span>
                </li>
              ))}
            </ul>
          </details>
        )}
      </CardContent>
    </Card>
  );
}

function RunSummary({ run }: { run: ReplayRun }) {
  return (
    <div className="flex flex-wrap items-center gap-2 text-xs">
      <Badge variant={VERDICT_VARIANT[run.verdict]}>{tx(VERDICT_LABEL[run.verdict])}</Badge>
      <span className="tabular-nums">{run.fromDate} – {run.toDate}</span>
      <span className="text-muted-foreground">
        {run.days} {tx('days')} · {run.identicalDays} {tx('identical')} · {run.differingDays} {tx('differ')} ·{' '}
        {run.notCorrelatedDays} {tx('not correlated')} · {run.observations} {tx('observations')}
      </span>
      <span className="text-muted-foreground">{dateTime(run.createdAt)}</span>
    </div>
  );
}

function DayTable({ days }: { days: ReplayDay[] }) {
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-xs">
        <thead>
          <tr className="text-left text-muted-foreground">
            <th className="py-1 pr-3 font-medium">{tx('Day')}</th>
            <th className="py-1 pr-3 font-medium">{tx('Result')}</th>
            <th className="py-1 pr-3 font-medium">{tx('Findings')}</th>
            <th className="py-1 pr-3 font-medium">{tx('Observations')}</th>
            <th className="py-1 pr-3 font-medium">{tx('Only in findings')}</th>
            <th className="py-1 font-medium">{tx('Only in correlation')}</th>
          </tr>
        </thead>
        <tbody>
          {days.map((d) => (
            <tr key={`${d.branchId}-${d.businessDate}`} className="border-t">
              <td className="py-1 pr-3 tabular-nums">{d.businessDate}</td>
              <td className="py-1 pr-3">
                <Badge variant={d.status === 'identical' ? 'outline' : 'destructive'}>{tx(DAY_LABEL[d.status])}</Badge>
              </td>
              <td className="py-1 pr-3 tabular-nums">{d.findings}</td>
              <td className="py-1 pr-3 tabular-nums">{d.observations}</td>
              <td className="py-1 pr-3 font-mono">{d.onlyEngine.join(', ') || '–'}</td>
              <td className="py-1 font-mono">{d.onlyCorrelation.join(', ') || '–'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
