import { useMemo } from 'react';
import { Link } from 'react-router';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { HandCoins } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { ListPageHeader } from '@/components/list';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import { FilterBar, FilterField, PeriodFields, selectCls } from './reports/ReportFilters';
import { MultiSelect } from '@/components/ui/multi-select';
import { useReading } from './reports/ReportTable';
import { FileButtons, ReportBody, ViewToggle, viewOf } from './reports/ReportViewer';
import { Answer, Freshness } from './reports/ReportStatus';
import { choices, chosen, useChoices } from './reports/local-report';
import { listOf } from './reports/report-filters';
import { rangeOf } from './reports/report-period';
import { useAddress } from './reports/use-address';
import { GROUPS, groupPayments, OFFLINE_PERIOD, offlineReport, pickPayments, SHOW, type OfflinePaymentDay } from './offline-payments-view';

/**
 * ADR-S083 O5 — payment reconciliation: what each rep recorded offline per day against what the server applied: received,
 * allocated as asked, allocated in fact, left on account, and payments refused (dead letters).
 */
export function OfflinePaymentsPage() {
  const { state, change, reset } = useAddress();
  const seesDevices = useAuthStore((s) => s.hasPermission(PERMISSIONS.organization.read));
  const [from, to] = rangeOf(state, OFFLINE_PERIOD);
  const query = useQuery({
    queryKey: ['sync-payment-reconciliation', from, to, state.deviceId ?? ''], placeholderData: keepPreviousData,
    queryFn: async (): Promise<OfflinePaymentDay[]> => (await api.get('/sync/payment-reconciliation', { params: { from, to, deviceId: state.deviceId || undefined } })).data,
  });
  const devices = useQuery({ queryKey: ['pos-devices'], enabled: seesDevices, queryFn: async (): Promise<Array<{ id: string; name: string }>> => (await api.get('/sync/devices')).data });
  const all = useMemo(() => query.data ?? [], [query.data]);
  const reps = useChoices(useMemo(() => choices(groupPayments(all, 'rep'), (r) => r.userId ?? 'none', (r) => r.userName ?? tx('Not assigned')), [all]), state.userId);
  const report = useMemo(() => offlineReport(pickPayments(all, state), state, [from, to], [
    ...chosen(state, 'userId', 'Rep', reps), ...chosen(state, 'deviceId', 'Device', (devices.data ?? []).map((d) => ({ value: d.id, label: d.name }))),
    ...chosen(state, 'show', 'Show only', SHOW.map(([value, label]) => ({ value, label }))),
  ]), [all, state, from, to, reps, devices.data]);
  const reading = useReading(report);
  const view = viewOf(state);
  const active = ['period', 'from', 'to', 'userId', 'deviceId', 'show', 'by'].some((k) => state[k]);

  return (
    <div className="space-y-4">
      <ListPageHeader icon={HandCoins} title={tx('Offline payment reconciliation')} description={tx('Payments reps recorded offline, per rep and day, against what the server applied.')} />
      <div className="flex flex-wrap items-center justify-end gap-2 print:hidden">
        <span className="me-auto flex flex-wrap gap-4 text-sm">
          <Link className="text-primary underline-offset-2 hover:underline" to="/sales/offline-review?kind=payment_allocation">{tx('Payments left on account')}</Link>
          <Link className="text-primary underline-offset-2 hover:underline" to="/settings/devices/rejected">{tx('Refused payments')}</Link>
        </span>
        <Freshness at={query.dataUpdatedAt ? new Date(query.dataUpdatedAt) : null} busy={query.isFetching} onRefresh={() => query.refetch()} />
        <ViewToggle view={view} onChange={change} />
        <FileButtons reading={reading} disabled={!query.data || query.isPlaceholderData} />
      </div>
      <FilterBar active={active} onReset={reset}>
        <PeriodFields state={state} onChange={change} usual={OFFLINE_PERIOD} />
        <FilterField label={tx('Rep')}><MultiSelect label={tx('Rep')} values={listOf(state.userId)} options={reps} onChange={(v) => change({ userId: v.join(',') })} /></FilterField>
        {seesDevices && (
          <FilterField label={tx('Device')}>
            <select aria-label={tx('Device')} className={selectCls} value={state.deviceId ?? ''} onChange={(e) => change({ deviceId: e.target.value })}>
              <option value="">{tx('All devices')}</option>
              {(devices.data ?? []).map((d) => <option key={d.id} value={d.id}>{d.name}</option>)}
            </select>
          </FilterField>
        )}
        <FilterField label={tx('Show only')}>
          <select aria-label={tx('Show only')} className={selectCls} value={state.show ?? ''} onChange={(e) => change({ show: e.target.value })}>
            <option value="">{tx('Everything')}</option>
            {SHOW.map(([k, label]) => <option key={k} value={k}>{label}</option>)}
          </select>
        </FilterField>
        <FilterField label={tx('Group by')}>
          <select aria-label={tx('Group by')} className={selectCls} value={state.by ?? ''} onChange={(e) => change({ by: e.target.value })}>
            {GROUPS.map(([k, label]) => <option key={k} value={k}>{label}</option>)}
          </select>
        </FilterField>
      </FilterBar>
      <Answer query={query} failed={tx('Could not load the offline payments.')}>
        {all.length === 0
          ? <p className="rounded-xl border bg-card p-8 text-center text-sm text-muted-foreground shadow-sm">{tx('No offline payments in this period.')}</p>
          : <ReportBody reading={reading} view={view} onDrill={() => undefined} wide />}
      </Answer>
    </div>
  );
}
