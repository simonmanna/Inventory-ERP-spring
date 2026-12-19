import { useMemo } from 'react';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { useAccounts } from '@/features/accounting/api';
import { idempotencyOf } from '@/lib/idempotent-request';
import { tx } from '@/lib/i18n/tx';
import { companyClock } from '@/lib/dates';

/** The message to show for a failed request: the idempotency note when the outcome is uncertain, else the server's. */
export function errorText(e: unknown): string {
  const info = idempotencyOf(e);
  if (info?.message) return info.message;
  const m = (e as { response?: { data?: { message?: unknown } } } | null)?.response?.data?.message;
  if (Array.isArray(m)) return m.join(', ');
  return typeof m === 'string' && m ? m : tx('Error');
}

const pad = (n: number) => String(n).padStart(2, '0');

/** Today as YYYY-MM-DD in the browser's time zone. */
export function todayIso(): string {
  const d = companyClock();
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

/** The month before the current one, YYYY-MM: the latest month that has ended. */
export function lastEndedMonth(): string {
  const d = companyClock();
  d.setDate(1);
  d.setMonth(d.getMonth() - 1);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}`;
}

/** The last day of the previous month, YYYY-MM-DD (a typical go-live balance date). */
export function lastMonthEnd(): string {
  const d = companyClock();
  d.setDate(0);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

/** Labels of the asset ledger movements (ADR-S103). */
export function movementLabel(kind: string): string {
  switch (kind) {
    case 'capitalisation': return tx('Capitalisation');
    case 'cost_adjustment': return tx('Cost adjustment');
    case 'opening': return tx('Opening balance');
    case 'depreciation': return tx('Depreciation');
    case 'impairment': return tx('Impairment');
    case 'impairment_reversal': return tx('Impairment reversal');
    case 'revaluation': return tx('Revaluation');
    case 'disposal': return tx('Disposal');
    case 'reversal': return tx('Reversal');
    default: return kind.replace(/_/g, ' ');
  }
}

/** An active, postable GL account; '' = none (the organization's account mapping applies). */
export function AccountSelect({ value, onChange, noneLabel }: { value: string; onChange: (id: string) => void; noneLabel?: string }) {
  const { data, isLoading } = useAccounts();
  const options = useMemo(
    () => (data?.data ?? [])
      .filter((a) => a.isPostable && a.isActive)
      .map((a) => ({ value: a.id, label: a.name, code: a.code, keywords: a.code })),
    [data],
  );
  const none = noneLabel ?? tx('Organization default');
  return (
    <SearchableSelect
      value={value}
      onValueChange={onChange}
      options={options}
      placeholder={none}
      searchPlaceholder={tx('Search accounts...')}
      clearLabel={none}
      loading={isLoading}
    />
  );
}
