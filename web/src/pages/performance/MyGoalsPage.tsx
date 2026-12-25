import { useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { PencilLine, Plus, UserRound } from 'lucide-react';
import { ListPageHeader } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { useMyPerformance, type EntryGoal, type ScorecardRow } from '@/features/performance/api';
import { wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { ActionList } from './actions';
import { EntriesDialog } from './dialogs';
import { LEVEL_LABEL, figure, percent, periodLabel, ratingNow } from './perf-format';
import { CompareLink, GoalCounts, Note, StatusTag } from './perf-ui';

/** What concerns the reader: decisions, figures to type in, the own scorecards and those of the own people. */
export function MyGoalsPage() {
  const { data, isLoading, error } = useMyPerformance();
  const [entries, setEntries] = useState<string | null>(null);
  return (
    <div className="space-y-6">
      <ListPageHeader icon={UserRound} title={tx('My goals')} description={tx('Your scorecards, the figures you type in and what waits for you.')}
        actions={data?.canManage && (
          <Button asChild><Link to="/performance/scorecards/new"><Plus className="me-1.5 h-4 w-4" />{tx('New scorecard')}</Link></Button>
        )} />
      {isLoading && <Skeleton className="h-64" />}
      {!!error && <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('Your goals could not be loaded.'))}</p>}
      {data && (
        <>
          {!data.employee && <Note>{tx('Your login is not linked to an employee, so you have no goals of your own. HR can link it on the employee.')}</Note>}
          {data.decide.length > 0 && <Group title={tx('Waits for your decision')}><Cards rows={data.decide} /></Group>}
          {data.entries.length > 0 && (
            <Group title={tx('Figures you type in')}>
              <ul className="divide-y rounded-xl border bg-card shadow-sm">
                {data.entries.map((e) => <EntryRow key={e.goalId} goal={e} onOpen={() => setEntries(e.goalId)} />)}
              </ul>
            </Group>
          )}
          {data.actions.length > 0 && <Group title={tx('Actions you have to do')}><ActionList actions={data.actions} withScorecard /></Group>}
          {data.employee && (
            <Group title={tx('My scorecards')}>
              {data.scorecards.length > 0 && <CompareLink level="employee" ownerId={data.employee.id} type={data.scorecards[0].periodType} />}
              {data.scorecards.length ? <Cards rows={data.scorecards} /> : <p className="text-sm text-muted-foreground">{tx('No approved goals for you yet.')}</p>}
            </Group>
          )}
          {data.canManage && (
            <Group title={tx('Scorecards I prepare')}>
              {data.prepared.length ? <Cards rows={data.prepared} /> : <p className="text-sm text-muted-foreground">{tx('None is open. Start with a new scorecard.')}</p>}
            </Group>
          )}
        </>
      )}
      {entries && <EntriesDialog goalId={entries} onClose={() => setEntries(null)} />}
    </div>
  );
}

function Group({ title, children }: { title: string; children: ReactNode }) {
  return <section className="space-y-2"><h2 className="text-base font-semibold">{title}</h2>{children}</section>;
}

function Cards({ rows }: { rows: ScorecardRow[] }) {
  return (
    <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3">
      {rows.map((s) => (
        <Link key={s.id} to={`/performance/scorecards/${s.id}`} className="block rounded-xl border bg-card p-4 shadow-sm transition-colors hover:border-primary/50">
          <span className="flex items-start justify-between gap-2">
            <span className="min-w-0">
              <span className="block truncate font-medium">{s.owner.name}</span>
              <span className="block truncate text-xs text-muted-foreground">{LEVEL_LABEL[s.level]} · {periodLabel(s.periodType, s.startDate, s.endDate)}</span>
            </span>
            <StatusTag status={s.status} />
          </span>
          <span className="mt-3 flex items-end justify-between gap-3">
            <span>
              <span className="block text-2xl font-semibold tabular-nums">{percent(s.overall)}</span>
              <span className="block text-xs text-muted-foreground">{ratingNow(s) ?? ' '}</span>
            </span>
            <GoalCounts card={s} />
          </span>
        </Link>
      ))}
    </div>
  );
}

function EntryRow({ goal, onOpen }: { goal: EntryGoal; onOpen: () => void }) {
  return (
    <li className="flex flex-wrap items-center justify-between gap-3 px-4 py-3">
      <div className="min-w-0">
        <div className="text-sm font-medium">{tx(goal.name)}</div>
        <div className="text-xs text-muted-foreground">
          {goal.ownerName} · {periodLabel(goal.periodType, goal.startDate, goal.endDate)} · {goal.lastDate ? tx('last entry {{day}}', { day: wallDate(goal.lastDate) }) : tx('no entry yet')}
        </div>
      </div>
      <div className="flex items-center gap-3">
        <span className="whitespace-nowrap text-sm tabular-nums">{figure(goal.actual, goal)} / {figure(goal.target, goal)}</span>
        <Button size="sm" variant="outline" onClick={onOpen}><PencilLine className="me-1.5 h-4 w-4" />{tx('Type in')}</Button>
      </div>
    </li>
  );
}
