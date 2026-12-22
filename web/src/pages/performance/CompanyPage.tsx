import { Link, useSearchParams } from 'react-router';
import { Building2, Plus, Target } from 'lucide-react';
import { ListPageHeader } from '@/components/list';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import { useCompanyView, type CompanyView, type PeriodType, type ScorecardRow } from '@/features/performance/api';
import { tx } from '@/lib/i18n/tx';
import { apiMessage } from '@/lib/notify';
import { LEVEL_LABEL, PERIOD_LABEL, figure, measures, percent, ratingNow } from './perf-format';
import { AchievementBar, FiguresNote, GoalCounts, Note, OverallResult, PeriodPicker, ProgressTag, ResultTag, StatusTag, isOver } from './perf-ui';

/** One period of the whole company: its own result, every department and team, and the goals that need attention. */
export function CompanyPage() {
  const [params, setParams] = useSearchParams();
  const asked = params.get('period') as PeriodType | null;
  const type: PeriodType = asked && asked in PERIOD_LABEL ? asked : 'month';
  const date = params.get('date') ?? undefined;
  const view = useCompanyView(type, date);
  const choose = (t: PeriodType, d?: string) =>
    setParams({ period: t, ...(d ? { date: d } : {}) }, { replace: true });
  const data = view.data;
  return (
    <div className="space-y-4">
      <ListPageHeader icon={Target} title={tx('Performance')} description={tx('Targets and results of the company, its departments and its teams.')}
        actions={data?.canManage && (
          <Button asChild><Link to="/performance/scorecards/new"><Plus className="me-1.5 h-4 w-4" />{tx('New scorecard')}</Link></Button>
        )} />
      <PeriodPicker type={type} date={date} onChange={choose} />
      {view.isError && <p role="alert" className="text-sm text-destructive">{apiMessage(view.error, tx('The figures could not be loaded.'))}</p>}
      {view.isLoading && <Skeleton className="h-64" />}
      {data && !view.isError && <Content data={data} />}
    </div>
  );
}

function Content({ data }: { data: CompanyView }) {
  const nothing = !data.company && !data.departments.length && !data.teams.length;
  return (
    <div className="space-y-4">
      <div className="grid gap-4 lg:grid-cols-3">
        <CompanyCard card={data.company} visible={data.companyVisible} />
        <Attention goals={data.goals} />
      </div>
      {data.overdueActions > 0 && (
        <Note tone="warning">
          <Link to="/performance/actions?status=overdue" className="font-medium underline">{tx('{{n}} corrective actions are overdue', { n: data.overdueActions })}</Link>
        </Note>
      )}
      {nothing && data.companyVisible && (
        <Note>{tx('There are no scorecards for departments or teams in this period yet.')}</Note>
      )}
      {data.departments.length > 0 && <Owners title={tx('Departments')} rows={data.departments} />}
      {data.teams.length > 0 && <Owners title={tx('Teams')} rows={data.teams} showDepartment />}
    </div>
  );
}

function CompanyCard({ card, visible }: { card: ScorecardRow | null; visible: boolean }) {
  return (
    <Card>
      <CardHeader className="flex flex-row items-center justify-between gap-2 space-y-0 pb-2">
        <CardTitle className="flex items-center gap-2 text-base"><Building2 className="h-4 w-4 text-muted-foreground" aria-hidden />{tx('Company')}</CardTitle>
        {card && <StatusTag status={card.status} />}
      </CardHeader>
      <CardContent className="space-y-3">
        {card ? (
          <>
            <OverallResult card={card} large />
            <GoalCounts card={card} />
            <FiguresNote card={card} failed={card.failed} />
            <Button asChild variant="outline" size="sm"><Link to={`/performance/scorecards/${card.id}`}>{tx('Open scorecard')}</Link></Button>
          </>
        ) : (
          <p className="text-sm text-muted-foreground">
            {visible ? tx('The company has no scorecard for this period yet.')
              : tx('You work with certain branches only, so the figures of the whole company are not shown.')}
          </p>
        )}
      </CardContent>
    </Card>
  );
}

/** Goals at risk or behind, the worst first. */
function Attention({ goals }: { goals: CompanyView['goals'] }) {
  return (
    <Card className="lg:col-span-2">
      <CardHeader className="pb-2"><CardTitle className="text-base">{tx('Goals that need attention')}</CardTitle></CardHeader>
      <CardContent>
        {goals.length === 0 ? <p className="text-sm text-muted-foreground">{tx('No goal is at risk or behind.')}</p> : (
          <ul className="divide-y sm:max-h-96 sm:overflow-y-auto">
            {goals.map((g) => (
              <li key={g.id}>
                <Link to={`/performance/scorecards/${g.scorecardId}`} className="-mx-2 block rounded-lg px-2 py-2 hover:bg-muted/60">
                  <span className="flex flex-wrap items-center justify-between gap-2">
                    <span className="min-w-0">
                      <span className="block truncate text-sm font-medium">{tx(g.name)}</span>
                      <span className="block truncate text-xs text-muted-foreground">{LEVEL_LABEL[g.level]}: {g.owner} · {measures(g)}</span>
                    </span>
                    {isOver(g.cardStatus) ? <ResultTag achievement={g.achievement} /> : <ProgressTag progress={g.progress} />}
                  </span>
                  <span className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
                    <span className="whitespace-nowrap tabular-nums">{figure(g.actual, g)} / {figure(g.target, g)}</span>
                    <AchievementBar achievement={g.achievement} progress={g.progress} className="flex-1 basis-48" />
                  </span>
                </Link>
              </li>
            ))}
          </ul>
        )}
      </CardContent>
    </Card>
  );
}

function Owners({ title, rows, showDepartment }: { title: string; rows: ScorecardRow[]; showDepartment?: boolean }) {
  return (
    <section className="space-y-2">
      <h2 className="text-base font-semibold">{title}</h2>
      <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3">
        {rows.map((r) => (
          <Link key={r.id} to={`/performance/scorecards/${r.id}`} className="block rounded-xl border bg-card p-4 shadow-sm transition-colors hover:border-primary/50">
            <span className="flex items-start justify-between gap-2">
              <span className="min-w-0">
                <span className="block truncate font-medium">{r.owner.name}</span>
                <span className="block truncate text-xs text-muted-foreground">
                  {[showDepartment && r.department, r.responsible?.name].filter(Boolean).join(' · ') || '—'}
                </span>
              </span>
              <StatusTag status={r.status} />
            </span>
            <span className="mt-3 flex items-end justify-between gap-3">
              <span>
                <span className="block text-2xl font-semibold tabular-nums">{percent(r.overall)}</span>
                <span className="block text-xs text-muted-foreground">{ratingNow(r) ?? ' '}</span>
              </span>
              <GoalCounts card={r} />
            </span>
          </Link>
        ))}
      </div>
    </section>
  );
}
