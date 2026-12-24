import { BadgePercent } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { ListPageHeader } from '@/components/list';
import { useAuthStore } from '@/stores/auth.store';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { patched } from '../reports/report-filters';
import { useAddress } from '../reports/use-address';
import { Rules } from './Rules';
import { Statements } from './Statements';
import { Targets } from './Targets';

type Tab = 'statements' | 'rules' | 'targets';
/** Filters that mean something on one tab only. */
const OWN = { status: '', metric: '', teamId: '', branchId: '', basis: '' };

/** Commission statements and rules, sales targets. The tab and its filters are in the address. */
export function CommissionsPage() {
  const canManage = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.commissionManage));
  const seesTargets = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.reportRead));
  const address = useAddress();
  const tabs: Array<[Tab, string]> = [['statements', tx('Statements')]];
  if (canManage) tabs.push(['rules', tx('Rules')]);
  if (seesTargets) tabs.push(['targets', tx('Targets')]);
  const tab = tabs.find(([k]) => k === address.state.tab)?.[0] ?? 'statements';
  return (
    <div className="space-y-4">
      <ListPageHeader icon={BadgePercent} title={tx('Commissions & targets')} description={tx('Monthly commission statements into payroll, commission rules and sales targets.')} />
      <div className="flex w-fit max-w-full flex-wrap rounded-lg border bg-card p-0.5" role="tablist" aria-label={tx('Commissions & targets')}>
        {tabs.map(([k, label]) => (
          <button key={k} type="button" role="tab" aria-selected={tab === k} onClick={() => address.write((now) => patched(now, { ...OWN, tab: k === 'statements' ? '' : k }), true)}
            className={cn('rounded-md px-3 py-1.5 text-sm', tab === k ? 'bg-primary text-primary-foreground' : 'hover:bg-muted')}>{label}</button>
        ))}
      </div>
      {tab === 'statements' && <Statements {...address} canManage={canManage} />}
      {tab === 'rules' && <Rules {...address} />}
      {tab === 'targets' && <Targets {...address} />}
    </div>
  );
}
