import { useAuthStore } from '@/stores/auth.store';
import type { PosTableStatus, PosTableZoneConfig } from './types';
import { tx } from '@/lib/i18n/tx';

/**
 * Status palette. `card` is the full tile background + border; `pill` is the
 * status badge and `pillDot` the dot inside it. Available and occupied use
 * saturated tints and solid badges so a busy floor reads at a glance.
 */
export const STATUS_META: Record<
  PosTableStatus,
  { label: string; bg: string; border: string; card: string; dot: string; pillDot: string; text: string; pill: string }
> = {
  available: {
    label: tx('Available'),
    bg: 'bg-emerald-100',
    border: 'border-emerald-400',
    card: 'bg-emerald-100 border-emerald-500 border-l-[6px]',
    dot: 'bg-emerald-500',
    pillDot: 'bg-white',
    text: 'text-emerald-800',
    pill: 'bg-emerald-600 text-white border-emerald-700 shadow-sm',
  },
  occupied: {
    label: tx('Occupied'),
    bg: 'bg-orange-100',
    border: 'border-orange-400',
    card: 'bg-orange-100 border-orange-500 border-l-[6px]',
    dot: 'bg-orange-500',
    pillDot: 'bg-white',
    text: 'text-orange-800',
    pill: 'bg-orange-500 text-white border-orange-600 shadow-sm',
  },
  reserved: {
    label: tx('Reserved'),
    bg: 'bg-blue-50',
    border: 'border-blue-300',
    card: 'bg-blue-50 border-blue-300',
    dot: 'bg-blue-500',
    pillDot: 'bg-blue-500',
    text: 'text-blue-700',
    pill: 'bg-blue-100 text-blue-700 border-blue-200',
  },
  out_of_service: {
    label: tx('Out of Service'),
    bg: 'bg-slate-100',
    border: 'border-slate-300',
    card: 'bg-slate-100 border-slate-300',
    dot: 'bg-slate-400',
    pillDot: 'bg-slate-400',
    text: 'text-slate-600',
    pill: 'bg-slate-200 text-slate-700 border-slate-300',
  },
};

/**
 * Status styling for any table status. Falls back to Available for values the
 * client no longer knows (e.g. a legacy 'cleaning' row not yet migrated), so a
 * stale row can never crash a render.
 */
export function statusMeta(status: string | null | undefined) {
  return STATUS_META[status as PosTableStatus] ?? STATUS_META.available;
}

/** Label for a zone key against the org's dynamic zone catalog (fallback: key). */
export function zoneLabel(zones: PosTableZoneConfig[], key: string | null | undefined): string {
  if (!key) return 'Unassigned';
  return zones.find((z) => z.key === key)?.name ?? key;
}

/** Color for a zone key against the org's dynamic zone catalog (fallback: null). */
export function zoneColorOf(zones: PosTableZoneConfig[], key: string | null | undefined): string | null {
  if (!key) return null;
  return zones.find((z) => z.key === key)?.color ?? null;
}

/** Zone catalog ordered by sortOrder then name (floor-map grouping order). */
export function sortZones(zones: PosTableZoneConfig[]): PosTableZoneConfig[] {
  return [...zones].sort(
    (a, b) => (a.sortOrder ?? 0) - (b.sortOrder ?? 0) || a.name.localeCompare(b.name),
  );
}

/**
 * Rank of each zone key in the catalog's View Order (index into `sortZones`).
 * Callers group tables by zone key and sort the groups with this map so the
 * POS selling pages match the Manage Zones list exactly — including how ties
 * on `sortOrder` are broken (by zone NAME, not by key).
 */
export function zoneRankMap(zones: PosTableZoneConfig[]): Map<string, number> {
  return new Map(sortZones(zones).map((z, i) => [z.key, i]));
}

/**
 * Comparator for zone KEYS against a `zoneRankMap`. Keys with no zone row
 * (table pointing at an archived/unknown zone) sort last, then alphabetically.
 */
export function compareZoneKeys(
  rank: Map<string, number>,
  a: string,
  b: string,
): number {
  const ra = rank.get(a) ?? Number.MAX_SAFE_INTEGER;
  const rb = rank.get(b) ?? Number.MAX_SAFE_INTEGER;
  return ra - rb || a.localeCompare(b);
}

export const SHAPE_LABEL: Record<string, string> = {
  square: tx('Square'),
  rectangle: tx('Rectangle'),
  circle: tx('Circle'),
};

export const RESERVATION_STATUS_LABEL: Record<string, string> = {
  pending: tx('Pending'),
  seated: tx('Seated'),
  completed: tx('Completed'),
  cancelled: tx('Cancelled'),
  no_show: tx('No-show'),
};

export const RESERVATION_STATUS_COLOR: Record<string, string> = {
  pending: 'bg-blue-100 text-blue-700 border-blue-200',
  seated: 'bg-emerald-100 text-emerald-700 border-emerald-200',
  completed: 'bg-slate-100 text-slate-600 border-slate-200',
  cancelled: 'bg-rose-100 text-rose-700 border-rose-200',
  no_show: 'bg-orange-100 text-orange-700 border-orange-200',
};

export function fmtMoney(amount: number | string | null | undefined, currency?: string) {
  const c = currency ?? useAuthStore.getState().organization?.currencyCode ?? '';
  const n = Number(amount ?? 0);
  if (!Number.isFinite(n)) return `${c} 0`.trim();
  return `${c} ${n.toLocaleString(undefined, { minimumFractionDigits: 0, maximumFractionDigits: 2 })}`.trim();
}

export function minutesBetween(from: string | Date, to: string | Date | null): number {
  const start = new Date(from).getTime();
  const end = to ? new Date(to).getTime() : Date.now();
  if (!Number.isFinite(start) || !Number.isFinite(end) || end <= start) return 0;
  return Math.round((end - start) / 60000);
}