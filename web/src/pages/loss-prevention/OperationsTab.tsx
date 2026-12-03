import { useState } from 'react';
import { Link } from 'react-router-dom';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent } from '@/components/ui/card';
import { DataTable, type Column } from '@/components/data-table';
import { DateRangeFilter, ListCard, ListToolbar } from '@/components/list';
import { tx } from '@/lib/i18n/tx';
import {
  useLpAbandonment, useLpBranches, useLpBriefing, useLpServiceTimes, useLpStaffing,
  type AbandonmentRow, type BranchRow, type ServiceTimeRow, type StaffingRow,
} from '@/features/loss-prevention/api';
import { minutes, percent } from './risk';
import { AssistantDraftButton } from './AssistantPanel';

function iso(d: Date) {
  return d.toISOString().slice(0, 10);
}

const SEVERITY: Record<string, 'destructive' | 'secondary' | 'outline'> = { critical: 'destructive', warning: 'secondary', info: 'outline' };

/**
 * Operations (AI-5, ADR-S102): the daily briefing, service times, queue abandonment, staffing against footfall and
 * the branch comparison. Figures per station, zone, hour or branch; never per person.
 */
export function OperationsTab() {
  const yesterday = new Date(Date.now() - 86_400_000);
  const [from, setFrom] = useState(iso(new Date(yesterday.getTime() - 13 * 86_400_000)));
  const [to, setTo] = useState(iso(yesterday));
  const f = { from, to };
  const brief = useLpBriefing({});
  const times = useLpServiceTimes(f);
  const branches = useLpBranches(f);
  const staffing = useLpStaffing(f);
  const abandon = useLpAbandonment(f);

  const timeCols: Column<ServiceTimeRow>[] = [
    { key: 'station', header: tx('Station'), render: (r) => r.station || tx('(none)') },
    { key: 'tickets', header: tx('Tickets'), render: (r) => r.tickets },
    { key: 'prep', header: tx('Prepared P50 / P90'), render: (r) => `${minutes(r.prepP50Seconds)} / ${minutes(r.prepP90Seconds)}` },
    { key: 'serve', header: tx('Served P50 / P90'), render: (r) => `${minutes(r.serveP50Seconds)} / ${minutes(r.serveP90Seconds)}` },
  ];
  const branchCols: Column<BranchRow>[] = [
    { key: 'name', header: tx('Branch'), render: (r) => r.name ?? r.branchId },
    { key: 'sales', header: tx('Sales'), render: (r) => r.sales },
    { key: 'avg', header: tx('Average ticket'), render: (r) => r.averageTicket ?? '–' },
    { key: 'voids', header: tx('Voids / 100'), render: (r) => r.voidsPer100 ?? '–' },
    { key: 'refunds', header: tx('Refunds / 100'), render: (r) => r.refundsPer100 ?? '–' },
    { key: 'nosale', header: tx('No-sales / 100'), render: (r) => r.noSalesPer100 ?? '–' },
    { key: 'cases', header: tx('Open cases'), render: (r) => r.openCases },
    { key: 'sla', header: tx('SLA breaches'), render: (r) => r.slaBreaches },
    { key: 'loss', header: tx('Confirmed loss'), render: (r) => r.confirmedLoss ?? '–' },
  ];
  const staffCols: Column<StaffingRow>[] = [
    { key: 'hour', header: tx('Hour'), render: (r) => `${String(r.hour).padStart(2, '0')}:00` },
    { key: 'in', header: tx('People in'), render: (r) => r.peopleIn },
    { key: 'staff', header: tx('Staff-hours on the POS'), render: (r) => r.staffHours },
    { key: 'ratio', header: tx('People per staff'), render: (r) => r.peoplePerStaff ?? '–' },
    { key: 'advice', header: tx('Suggestion'), render: (r) => (r.advice ? tx(r.advice) : '–') },
  ];
  const abandonCols: Column<AbandonmentRow>[] = [
    { key: 'name', header: tx('Queue'), render: (r) => r.name },
    { key: 'waits', header: tx('Waited'), render: (r) => r.waits },
    { key: 'served', header: tx('Served'), render: (r) => r.served },
    { key: 'abandoned', header: tx('Left without a sale'), render: (r) => r.abandoned },
    { key: 'rate', header: tx('Rate'), render: (r) => percent(r.abandonmentRate) },
    {
      key: 'coverage', header: tx('Coverage'),
      render: (r) => <span title={tx('Waits left out: inferred, or during a camera gap')}>{percent(r.coverage)}{r.incomplete ? ` · ${r.incomplete} ${tx('incomplete')}` : ''}</span>,
    },
  ];

  return (
    <div className="space-y-4">
      <Card>
        <CardContent className="space-y-2 p-4 text-sm">
          <h3 className="font-semibold">{tx('Daily briefing')} {brief.data && <span className="font-normal text-muted-foreground">· {brief.data.businessDate}</span>}</h3>
          {brief.isLoading && <p className="text-muted-foreground">{tx('Loading…')}</p>}
          <ul className="space-y-1">
            {brief.data?.items.map((i) => (
              <li key={i.kind} className="flex flex-wrap items-start gap-2">
                <Badge variant={SEVERITY[i.severity]}>{tx(i.severity)}</Badge>
                <Link to={i.link} className="hover:underline">{i.text}</Link>
              </li>
            ))}
          </ul>
          {brief.data && <p className="text-xs text-muted-foreground">{tx(brief.data.note)}</p>}
          <AssistantDraftButton />
        </CardContent>
      </Card>
      <ListToolbar><DateRangeFilter from={from} to={to} onChange={(a, b) => { setFrom(a); setTo(b); }} /></ListToolbar>
      <Section title={tx('Kitchen service times')}>
        <DataTable columns={timeCols} data={(times.data?.rows ?? []).filter((r) => r.hour === null)} loading={times.isLoading}
          getRowId={(r) => r.station} emptyMessage={tx('No kitchen tickets in this period.')} />
      </Section>
      <Section title={tx('Branch comparison')}>
        <DataTable columns={branchCols} data={branches.data?.rows ?? []} loading={branches.isLoading}
          getRowId={(r) => r.branchId} emptyMessage={tx('No sales in this period.')} />
      </Section>
      <Section title={tx('Staffing against footfall')} note={staffing.data?.status === 'insufficient_data'
        ? `${tx('Suggestions start after 7 days of sales')} (${staffing.data.days})` : staffing.data?.note}>
        <DataTable columns={staffCols} data={staffing.data?.rows ?? []} loading={staffing.isLoading}
          getRowId={(r) => String(r.hour)} emptyMessage={tx('No sales in this period.')} />
      </Section>
      <Section title={tx('Queue abandonment')} note={abandon.data?.note}>
        <DataTable columns={abandonCols} data={abandon.data?.rows ?? []} loading={abandon.isLoading}
          getRowId={(r) => r.zoneId} emptyMessage={tx('No queue zone linked to a till, or nobody waited.')} />
      </Section>
    </div>
  );
}

function Section({ title, note, children }: { title: string; note?: string; children: React.ReactNode }) {
  return (
    <section className="space-y-1">
      <h3 className="text-sm font-semibold">{title}</h3>
      {note && <p className="text-xs text-muted-foreground">{tx(note)}</p>}
      <ListCard><div className="overflow-x-auto">{children}</div></ListCard>
    </section>
  );
}
