import { Link } from 'react-router';
import { Ruler } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Input } from '@/components/ui/input';
import { QUOTE_STATUS_LABEL, type QuoteMeasurement } from '@/features/crm/suite-api';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';

/** The site measurements behind a quotation, and where the two no longer agree (ADR-S111). It warns and never blocks. */
export function QuoteMeasurementPanel({ m, editable, value, onChange }: {
  m: QuoteMeasurement; editable: boolean; value: { name: string; printSizes: boolean }; onChange: (v: { name: string; printSizes: boolean }) => void;
}) {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.sales.measurementRead));
  const ordered = m.others.filter((o) => o.status === 'converted');
  const label = `${m.sheetNumber} · ${tx('version')} ${m.versionNo}`;
  const unit = (by: 'area' | 'length') => (by === 'area' ? 'm²' : 'm');
  return (
    <section className="space-y-2 rounded-xl border bg-card p-3 text-sm shadow-sm">
      <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
        <span className="flex items-center gap-1.5"><Ruler className="h-4 w-4 text-muted-foreground" />{tx('From site measurements')}: {canRead ? <Link className="font-medium text-primary hover:underline" to={`/sales/measurements/${m.sheetId}`}>{label}</Link> : <b>{label}</b>}</span>
        <label className="flex items-center gap-2">{tx('Alternative')}<Input className="h-8 w-48" maxLength={60} disabled={!editable} value={value.name} placeholder={tx('e.g. Royal Red')} onChange={(e) => onChange({ ...value, name: e.target.value })} /></label>
        <label className="flex items-center gap-2"><input type="checkbox" disabled={!editable} checked={value.printSizes} onChange={(e) => onChange({ ...value, printSizes: e.target.checked })} />{tx('Print the size list after the quotation')}</label>
      </div>
      {ordered.length > 0 && <p className="font-medium text-rose-700 dark:text-rose-300">{tx('Another offer for the same measurements is already an order')}: {ordered.map((o) => o.number).join(', ')}</p>}
      {m.newerVersionNo && <p className="text-amber-800 dark:text-amber-300">{tx('The measurements were corrected after this quotation. Newest version')}: {m.newerVersionNo}</p>}
      {m.differences.map((d) => (
        <p key={d.group} className="text-amber-800 dark:text-amber-300">{d.group}: {tx('measured')} {d.measured} {unit(d.billBy)}, {d.quoted === null ? tx('its line was removed') : `${tx('quoted')} ${d.quoted} ${unit(d.billBy)}`}</p>
      ))}
      {m.others.length > 0 && <p className="text-muted-foreground">{tx('Other offers for the same measurements')}: {m.others.map((o) => `${o.number}${o.alternativeName ? ` ${o.alternativeName}` : ''} (${QUOTE_STATUS_LABEL[o.status]})`).join(', ')}</p>}
    </section>
  );
}
