import { companyInstant } from '@/lib/dates';
import { localDateTimeInput } from '@/lib/format';
/** Formatting helpers of the fleet screens (ADR-S009). */

export const toOptions = (m: Record<string, string>) => Object.entries(m).map(([value, label]) => ({ value, label }));

/** "12,500.5" for meters and quantities; "—" when absent. */
export function num(value: string | number | null | undefined, digits = 1): string {
  if (value === null || value === undefined || value === '') return '—';
  const n = Number(value);
  return Number.isFinite(n) ? n.toLocaleString(undefined, { maximumFractionDigits: digits }) : String(value);
}

/** A datetime-input value ("2026-10-29T08:30", the company's time) for an instant, and back. */
export const toLocalInput = (at: Date) => localDateTimeInput(at);
export const fromLocalInput = (v: string) => (v ? companyInstant(v) : undefined);
