import { useState } from 'react';
import { CheckCircle2, Info, Loader2 } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Card, CardContent } from '@/components/ui/card';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { useHrDepartments } from '@/features/hr/api';
import {
  type AttendanceCheck,
  type AttendanceFigures,
  type AttendanceRules,
  type DayKind,
  type EmployeeName,
  useAttendanceCheck,
  useAttendanceDays,
  useConfirmAttendanceRules,
  useHrTeams,
} from '@/features/hr/teams-api';
import { Field, Section, selectClass } from '@/pages/hr/hr-ui';
import { firstOfMonth, lastOfMonth } from '@/lib/dates';
import { dateTime, wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { cn } from '@/lib/utils';

const percent = (v: number | null) => (v === null ? tx('No data') : `${v.toLocaleString(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 })}%`);

const KIND_LABEL: Record<DayKind, string> = {
  present: tx('Present'),
  absent: tx('Absent'),
  no_record: tx('No record'),
  left_out: tx('No record, not counted'),
  leave: tx('Approved leave'),
  day_off: tx('Weekend'),
  holiday: tx('Holiday'),
  off: tx('Off day'),
  suspended: tx('Suspended'),
  not_employed: tx('Not employed'),
};

const KIND_TONE: Partial<Record<DayKind, string>> = {
  present: 'bg-emerald-100 text-emerald-800 dark:bg-emerald-950 dark:text-emerald-300',
  absent: 'bg-rose-100 text-rose-800 dark:bg-rose-950 dark:text-rose-300',
  no_record: 'bg-rose-100 text-rose-800 dark:bg-rose-950 dark:text-rose-300',
  leave: 'bg-sky-100 text-sky-800 dark:bg-sky-950 dark:text-sky-300',
};

/**
 * Attendance and lateness as the performance targets count them (ADR-S104, ATT-12), with the days behind every figure.
 * HR checks them here and confirms two rules before anybody is measured by them.
 */
export function HrAttendanceCheckPage() {
  const [from, setFrom] = useState(firstOfMonth());
  const [to, setTo] = useState(lastOfMonth());
  const [departmentId, setDepartmentId] = useState('');
  const [teamId, setTeamId] = useState('');
  const [search, setSearch] = useState('');
  const [preview, setPreview] = useState<boolean | undefined>(undefined);
  const [person, setPerson] = useState<EmployeeName | null>(null);
  const { data: departments } = useHrDepartments();
  const { data: teams } = useHrTeams({ isActive: true, pageSize: 200 });
  const check = useAttendanceCheck({
    from,
    to,
    departmentId: departmentId || undefined,
    teamId: teamId || undefined,
    search: search.trim() || undefined,
    noRecordIsAbsence: preview,
  });
  const data = check.data;

  return (
    <div className="space-y-4 p-4 sm:p-6">
      <div>
        <h1 className="text-xl font-semibold">{tx('Attendance check')}</h1>
        <p className="text-sm text-muted-foreground">
          {tx('Attendance and lateness the way performance targets count them. Check the days before people are measured by them.')}
        </p>
      </div>

      {data && <RulesCard rules={data.rules} preview={preview} onPreview={setPreview} />}

      <div className="flex flex-wrap items-end gap-3">
        <Field label={tx('From')} htmlFor="check-from">
          <Input id="check-from" type="date" value={from} onChange={(e) => setFrom(e.target.value)} />
        </Field>
        <Field label={tx('To')} htmlFor="check-to">
          <Input id="check-to" type="date" min={from} value={to} onChange={(e) => setTo(e.target.value)} />
        </Field>
        <Field label={tx('Department')} htmlFor="check-department">
          <select id="check-department" className={selectClass} value={departmentId} onChange={(e) => setDepartmentId(e.target.value)}>
            <option value="">{tx('All departments')}</option>
            {(departments?.rows ?? []).map((d: { id: string; name: string }) => (
              <option key={d.id} value={d.id}>{d.name}</option>
            ))}
          </select>
        </Field>
        <Field label={tx('Team')} htmlFor="check-team">
          <select id="check-team" className={selectClass} value={teamId} onChange={(e) => setTeamId(e.target.value)}>
            <option value="">{tx('All teams')}</option>
            {(teams?.data ?? []).map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}
          </select>
        </Field>
        <Field label={tx('Employee')} htmlFor="check-search">
          <Input id="check-search" value={search} placeholder={tx('Name or code')} onChange={(e) => setSearch(e.target.value)} />
        </Field>
      </div>

      {check.isError && (
        <p role="alert" className="text-sm text-destructive">{apiMessage(check.error, tx('The list could not be loaded.'))}</p>
      )}
      {check.isLoading && <Skeleton className="h-40" />}
      {data && !check.isError && <CheckTable data={data} onOpen={setPerson} />}
      {person && <DaysDialog person={person} from={from} to={to} preview={preview} onClose={() => setPerson(null)} />}
    </div>
  );
}

/** The two answers of the company; attendance targets stay closed until somebody confirms them. */
function RulesCard({ rules, preview, onPreview }: {
  rules: AttendanceCheck['rules'];
  preview: boolean | undefined;
  onPreview: (v: boolean | undefined) => void;
}) {
  const confirm = useConfirmAttendanceRules();
  const [shiftsUsed, setShiftsUsed] = useState(rules.shiftsUsed);
  const absence = preview ?? rules.noRecordIsAbsence;
  const changed = absence !== rules.noRecordIsAbsence || shiftsUsed !== rules.shiftsUsed;
  const save = () =>
    confirm.mutate({ noRecordIsAbsence: absence, shiftsUsed }, {
      onSuccess: (saved: AttendanceRules) => {
        onPreview(undefined);
        setShiftsUsed(saved.shiftsUsed);
        notify.success(tx('Attendance rules confirmed'));
      },
      onError: (err) => notify.error(apiMessage(err, tx('The rules could not be saved'))),
    });
  return (
    <Section
      title={tx('Rules')}
      actions={rules.confirmed
        ? <Badge variant="secondary"><CheckCircle2 className="mr-1 h-3.5 w-3.5" />{tx('Confirmed')}</Badge>
        : <Badge variant="outline">{tx('Not confirmed')}</Badge>}
    >
      <p className="flex gap-2 text-sm text-muted-foreground">
        <Info className="mt-0.5 h-4 w-4 shrink-0" />
        {rules.confirmed
          ? tx('Confirmed by {{name}} on {{when}}. A change counts for every period that is not closed yet.', { name: rules.confirmedBy || '—', when: dateTime(rules.confirmedAt) })
          : tx('Attendance and lateness cannot be used in targets until somebody confirms these two rules.')}
      </p>
      <label className="flex items-start gap-2 text-sm">
        <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={absence} onChange={(e) => onPreview(e.target.checked)} />
        <span>
          {tx('A working day without any record counts as an absence')}
          <span className="block text-xs text-muted-foreground">{tx('Switched off, such days are left out. The list below shows the effect at once.')}</span>
        </span>
      </label>
      <label className="flex items-start gap-2 text-sm">
        <input type="checkbox" className="mt-0.5 h-4 w-4 accent-primary" checked={shiftsUsed} onChange={(e) => setShiftsUsed(e.target.checked)} />
        <span>
          {tx('We use shifts and clock-ins')}
          <span className="block text-xs text-muted-foreground">{tx('Lateness compares the clock-in with the start of the shift plus its grace minutes.')}</span>
        </span>
      </label>
      {(changed || !rules.confirmed) && (
        <div className="flex flex-wrap gap-2">
          <Button size="sm" disabled={confirm.isPending} onClick={save}>
            {confirm.isPending && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
            {tx('Confirm rules')}
          </Button>
          {changed && (
            <Button size="sm" variant="outline" onClick={() => { onPreview(undefined); setShiftsUsed(rules.shiftsUsed); }}>
              {tx('Undo')}
            </Button>
          )}
        </div>
      )}
    </Section>
  );
}

const COLUMNS: { key: keyof AttendanceFigures; label: string; hint?: string }[] = [
  { key: 'workingDays', label: tx('Working days') },
  { key: 'leave', label: tx('Approved leave') },
  { key: 'off', label: tx('Off days') },
  { key: 'expected', label: tx('Expected') },
  { key: 'present', label: tx('Present') },
  { key: 'absent', label: tx('Absent') },
  { key: 'noRecord', label: tx('of which no record') },
  { key: 'late', label: tx('Late') },
  { key: 'notJudged', label: tx('No shift'), hint: tx('Days with a clock-in but no shift: lateness cannot be judged') },
  { key: 'extra', label: tx('Extra'), hint: tx('Worked on a day off, a holiday or a leave day') },
];

function CheckTable({ data, onOpen }: { data: AttendanceCheck; onOpen: (e: EmployeeName) => void }) {
  if (!data.lastDay) {
    return <p className="text-sm text-muted-foreground">{tx('No day of this period is completed yet.')}</p>;
  }
  return (
    <Card>
      <CardContent className="space-y-2 p-0">
        <p className="px-4 pt-3 text-xs text-muted-foreground">
          {tx('{{n}} people, counted until {{day}}. {{none}} without any attendance record show "No data" and are not part of the total.', {
            n: data.people, day: wallDate(data.lastDay), none: data.withoutRecords,
          })}
        </p>
        <div className="overflow-x-auto">
          <table className="w-full text-sm">
            <thead>
              <tr className="border-b text-xs text-muted-foreground">
                <th scope="col" className="sticky start-0 bg-card px-4 py-2 text-start font-medium">{tx('Employee')}</th>
                {COLUMNS.map((c) => (
                  <th key={c.key} scope="col" title={c.hint} className="whitespace-nowrap px-2 py-2 text-end font-medium">{c.label}</th>
                ))}
                <th scope="col" className="px-2 py-2 text-end font-medium">{tx('Attendance')}</th>
                <th scope="col" className="px-4 py-2 text-end font-medium">{tx('Lateness')}</th>
              </tr>
            </thead>
            <tbody>
              {data.data.map((r) => (
                <tr key={r.employee.id} className="border-b last:border-0 hover:bg-muted/40">
                  <th scope="row" className="sticky start-0 bg-card px-4 py-1.5 text-start font-normal">
                    <button type="button" className="text-start hover:underline" onClick={() => onOpen(r.employee)}>
                      <span className="block font-medium">{r.employee.name}</span>
                      <span className="block text-xs text-muted-foreground">{r.employee.employeeCode}{r.employee.department ? ` · ${r.employee.department}` : ''}</span>
                    </button>
                  </th>
                  <FigureCells f={r} />
                </tr>
              ))}
              {data.data.length === 0 && (
                <tr><td colSpan={COLUMNS.length + 3} className="px-4 py-6 text-center text-muted-foreground">{tx('Nobody matches.')}</td></tr>
              )}
            </tbody>
            {data.data.length > 0 && (
              <tfoot>
                <tr className="border-t font-semibold">
                  <th scope="row" className="sticky start-0 bg-card px-4 py-2 text-start">{tx('Total')}</th>
                  <FigureCells f={data.totals} />
                </tr>
              </tfoot>
            )}
          </table>
        </div>
      </CardContent>
    </Card>
  );
}

function FigureCells({ f }: { f: AttendanceFigures }) {
  return (
    <>
      {COLUMNS.map((c) => (
        <td key={c.key} className={cn('px-2 py-1.5 text-end tabular-nums', !f[c.key] && 'text-muted-foreground')}>{Number(f[c.key]).toLocaleString()}</td>
      ))}
      <td className="whitespace-nowrap px-2 py-1.5 text-end tabular-nums">{percent(f.attendance)}</td>
      <td className="whitespace-nowrap px-4 py-1.5 text-end tabular-nums">{percent(f.lateness)}</td>
    </>
  );
}

/** One person day by day, so a figure can be counted by hand. */
function DaysDialog({ person, from, to, preview, onClose }: {
  person: EmployeeName;
  from: string;
  to: string;
  preview: boolean | undefined;
  onClose: () => void;
}) {
  const days = useAttendanceDays(person.id, { from, to, noRecordIsAbsence: preview });
  const t = days.data?.totals;
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-h-[90vh] overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{person.employeeCode} · {person.name}</DialogTitle>
          <DialogDescription>
            {t && tx('{{present}} present of {{expected}} expected days: {{pct}}. Late {{late}} of {{judged}}: {{latePct}}.', {
              present: t.present, expected: t.expected, pct: percent(t.attendance), late: t.late, judged: t.judged, latePct: percent(t.lateness),
            })}
          </DialogDescription>
        </DialogHeader>
        {days.isLoading && <Skeleton className="h-40" />}
        {days.isError && <p className="text-sm text-destructive">{tx('The days could not be loaded.')}</p>}
        <ul className="divide-y text-sm">
          {(days.data?.days ?? []).map((d) => (
            <li key={d.date} className="flex flex-wrap items-center justify-between gap-2 py-1.5">
              <span className="tabular-nums">{wallDate(d.date)}</span>
              <span className="flex flex-wrap gap-1">
                {d.extra && <Badge variant="outline">{tx('Worked')}</Badge>}
                {d.leaveWithoutRequest && <Badge variant="outline">{tx('Leave without a request')}</Badge>}
                {d.late && <Badge variant="outline">{tx('Late')}</Badge>}
                {d.kind === 'present' && !d.judged && <Badge variant="outline">{tx('No shift')}</Badge>}
                <Badge variant="secondary" className={KIND_TONE[d.kind]}>{KIND_LABEL[d.kind]}</Badge>
              </span>
            </li>
          ))}
        </ul>
      </DialogContent>
    </Dialog>
  );
}
