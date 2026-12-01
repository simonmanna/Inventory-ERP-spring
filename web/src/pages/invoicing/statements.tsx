import { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { ExternalLink } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { usePartners } from '@/features/partners/api';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { StatementPanel } from '@/pages/partners/StatementPanel';

/** Statements of account for any customer or supplier: pick the side and the partner, then the shared panel. */
export function StatementsPage() {
  const navigate = useNavigate();
  const [side, setSide] = useState<'ar' | 'ap'>('ar');
  const [partnerId, setPartnerId] = useState('');
  const { data: partners, isLoading } = usePartners({ page: 1, pageSize: 1000, type: side === 'ar' ? 'customer' : 'supplier', sortBy: 'name', sortOrder: 'asc' });
  const rows = useMemo(() => partners?.data ?? [], [partners]);
  const options = useMemo(() => rows.map((p) => ({ value: p.id, label: p.name, code: p.code })), [rows]);
  const partner = rows.find((p) => p.id === partnerId);

  return (
    <div className="space-y-4 px-2 py-3 md:px-4">
      <div>
        <h1 className="text-2xl font-semibold tracking-tight">{tx('Statements')}</h1>
        <p className="text-sm text-muted-foreground">
          {tx('Customer and supplier statements of account: running balance, open items and aging. Print, download or e-mail them.')}
        </p>
      </div>
      <div className="flex flex-wrap items-end gap-3 rounded-xl border bg-card p-3 shadow-sm">
        <div className="flex gap-1 rounded-lg bg-muted/60 p-1" role="tablist" aria-label={tx('Statement type')}>
          {(['ar', 'ap'] as const).map((s) => (
            <button
              key={s}
              type="button"
              role="tab"
              aria-selected={side === s}
              onClick={() => { setSide(s); setPartnerId(''); }}
              className={cn('rounded-md px-3 py-1.5 text-sm font-medium transition-colors',
                side === s ? 'bg-background text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground')}
            >
              {s === 'ar' ? tx('Customers') : tx('Suppliers')}
            </button>
          ))}
        </div>
        <div className="w-80 max-w-full space-y-1">
          <Label>{side === 'ar' ? tx('Customer') : tx('Supplier')}</Label>
          <SearchableSelect value={partnerId} onValueChange={setPartnerId} options={options} placeholder={isLoading ? tx('Loading…') : tx('Select…')} />
        </div>
        {partner && (
          <Button variant="ghost" size="sm" onClick={() => navigate(`/${side === 'ar' ? 'customers' : 'suppliers'}/${partner.id}?tab=statement`)}>
            <ExternalLink className="mr-1.5 h-4 w-4" />{side === 'ar' ? tx('Open customer') : tx('Open supplier')}
          </Button>
        )}
      </div>

      {!partner ? (
        <p className="rounded-xl border border-dashed py-10 text-center text-sm text-muted-foreground">
          {side === 'ar' ? tx('Choose a customer to see the statement.') : tx('Choose a supplier to see the statement.')}
        </p>
      ) : (
        <StatementPanel
          key={`${side}-${partner.id}`}
          side={side}
          partnerId={partner.id}
          partnerName={partner.name}
          partnerEmail={partner.email ?? partner.contacts?.find((c) => c.isPrimary)?.email}
        />
      )}
    </div>
  );
}
