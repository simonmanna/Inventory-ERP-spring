import { Link } from 'react-router';
import { ShieldAlert } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { useLedgerFindings } from '@/features/accounting/api';
import { openFindingsSummary } from '@/features/accounting/ledger-findings';
import { useCanViewReport } from '@/features/reports/access-api';
import { date } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';

/**
 * Accounting Wave D (D3): shown while the nightly ledger check has an open finding, on the dashboard and on the
 * period close checklist. An open finding holds every period close, so it must not wait in a notification list.
 * Renders nothing without `report:accounting` (the findings route needs it) and while no finding is open.
 */
export function LedgerFindingsBanner({ className = '' }: { className?: string }) {
  const allowed = useAuthStore((s) => s.hasPermission)(PERMISSIONS.report.accounting);
  const findings = useLedgerFindings(allowed);
  // the page is a configurable report: a role it is hidden from still sees the banner, without the link
  const canOpen = useCanViewReport()('accounting.ledger-integrity');
  const open = openFindingsSummary(findings.data);
  if (!allowed || !open) return null;
  return (
    <div
      role="alert"
      className={`flex flex-wrap items-center gap-3 rounded-lg border border-destructive/40 bg-destructive/5 px-4 py-3 text-sm ${className}`}
    >
      <ShieldAlert className="h-5 w-5 shrink-0 text-destructive" aria-hidden />
      <div className="min-w-0 flex-1">
        <p className="font-semibold text-destructive">
          {open.count === 1
            ? tx('1 ledger check is failing')
            : tx('{{count}} ledger checks are failing', { count: open.count })}
        </p>
        <p className="text-muted-foreground">
          {tx('Open since {{date}}. A period cannot be closed while a ledger finding is open.', { date: date(open.since) })}
        </p>
      </div>
      {canOpen && (
        <Link to="/ledger-integrity" className="shrink-0 font-semibold text-destructive underline underline-offset-2">
          {tx('Review the findings')}
        </Link>
      )}
    </div>
  );
}
