import { useState } from 'react';
import { Link } from 'react-router';
import { Loader2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { EmployeePicker } from '@/features/hr/EmployeePicker';
import { usePerfSettings, useSavePerfSettings, type PerfSettings } from '@/features/performance/api';
import { Field, Section, selectClass } from '@/pages/hr/hr-ui';
import { wallDay } from '@/lib/format';
import { currentLang, tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { afterSave } from '../after-save';
import { isNumber, numberText } from '../goal-editor';

/** The company's choices behind periods, results, reminders and trends. */
export function SettingsTab() {
  const { data, isLoading, error } = usePerfSettings();
  if (isLoading) return <Skeleton className="h-64" />;
  if (!data) return <p role="alert" className="text-sm text-destructive">{apiMessage(error, tx('The settings could not be loaded.'))}</p>;
  return <SettingsForm key={JSON.stringify(data)} settings={data} />;
}

/** 2024-01-01 was a Monday. */
const weekday = (n: number) => wallDay(`2024-01-0${n}`).toLocaleDateString(currentLang(), { weekday: 'long' });
const monthName = (n: number) => wallDay(`2024-${String(n).padStart(2, '0')}-01`).toLocaleDateString(currentLang(), { month: 'long' });

function SettingsForm({ settings }: { settings: PerfSettings }) {
  const [f, setF] = useState({
    firstWeekday: String(settings.firstWeekday), achievementCap: String(settings.achievementCap), actionBelow: String(settings.actionBelow),
    entryReminderDays: String(settings.entryReminderDays), evaluationReminderDays: String(settings.evaluationReminderDays),
    trendPeriods: String(settings.trendPeriods), trendPoints: String(settings.trendPoints),
    generalManagerId: settings.generalManager?.id ?? '', generalManagerName: settings.generalManager?.name ?? '',
  });
  const save = useSavePerfSettings();
  const put = (patch: Partial<typeof f>) => setF((old) => ({ ...old, ...patch }));
  const numbers = ['achievementCap', 'actionBelow', 'entryReminderDays', 'evaluationReminderDays', 'trendPeriods', 'trendPoints'] as const;
  const ready = numbers.every((k) => isNumber(f[k]));
  const input = (key: (typeof numbers)[number], label: string, hint: string) => (
    <Field label={label} htmlFor={`set-${key}`}>
      <Input id={`set-${key}`} inputMode="decimal" value={f[key]} onChange={(e) => put({ [key]: e.target.value })} />
      <p className="text-xs text-muted-foreground">{hint}</p>
    </Field>
  );
  return (
    <div className="space-y-4">
      <Section title={tx('Company')}>
        <div className="grid items-start gap-4 sm:grid-cols-2">
          <Field label={tx('General manager')} htmlFor="set-gm">
            <EmployeePicker id="set-gm" value={f.generalManagerId} label={f.generalManagerName} clearLabel={tx('Nobody')} onPick={(id, name) => put({ generalManagerId: id, generalManagerName: name })} />
            <p className="text-xs text-muted-foreground">
              {settings.generalManager && !settings.generalManager.hasLogin ? tx('This person has no login yet and cannot prepare anything.') : tx('Prepares the scorecard of the whole company.')}
            </p>
          </Field>
          <Field label={tx('A week begins on')} htmlFor="set-week">
            <select id="set-week" className={selectClass} value={f.firstWeekday} onChange={(e) => put({ firstWeekday: e.target.value })}>
              {[1, 2, 3, 4, 5, 6, 7].map((n) => <option key={n} value={n}>{weekday(n)}</option>)}
            </select>
            <p className="text-xs text-muted-foreground">{tx('Periods that exist already keep their days.')}</p>
          </Field>
        </div>
        <p className="text-xs text-muted-foreground">
          {tx('Quarters and years follow the fiscal year, which begins in {{month}}.', { month: monthName(settings.fiscalStartMonth) })} <Link className="underline" to="/settings">{tx('Company settings')}</Link>
        </p>
      </Section>
      <Section title={tx('Results')}>
        <div className="grid items-start gap-4 sm:grid-cols-2">
          {input('achievementCap', tx('A goal counts at most, in %'), tx('180% reached with a limit of 120 counts as 120 in the overall result. The goal itself shows 180%.'))}
          {input('actionBelow', tx('Corrective action below, in %'), tx('A goal below this needs a corrective action or a reason why not.'))}
        </div>
      </Section>
      <Section title={tx('Reminders and trends')}>
        <div className="grid items-start gap-4 sm:grid-cols-2">
          {input('entryReminderDays', tx('Remind about typed-in figures after days'), tx('When a goal has had no new figure for that long.'))}
          {input('evaluationReminderDays', tx('Remind about an evaluation after days'), tx('Counted from the end of the period.'))}
          {input('trendPeriods', tx('Periods in a row for “consistently under target”'), tx('Closed periods below 100%, one after the other.'))}
          {input('trendPoints', tx('Points for improving or declining'), tx('Above or below the average of the three periods before.'))}
        </div>
      </Section>
      <Button disabled={!ready || save.isPending} onClick={() => afterSave(save.mutateAsync({
        firstWeekday: Number(f.firstWeekday), generalManagerId: f.generalManagerId || null,
        ...Object.fromEntries(numbers.map((k) => [k, numberText(f[k])])),
      }), () => notify.success(tx('Settings saved')), (err) => notify.error(apiMessage(err, tx('The settings could not be saved'))))}>
        {save.isPending && <Loader2 className="me-2 h-4 w-4 animate-spin" />}{tx('Save')}
      </Button>
    </div>
  );
}
