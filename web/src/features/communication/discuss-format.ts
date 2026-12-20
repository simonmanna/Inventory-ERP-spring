import { tx } from '@/lib/i18n/tx';
import { dateAs } from '@/lib/format';
import { dayFromToday, localDay, localDayOf } from '@/lib/dates';

/** Quick reactions and the composer's emoji picker. */
export const QUICK_REACTIONS = ['👍', '❤️', '😂', '🎉', '👀', '✅'];
export const EMOJIS = [
  '😀', '😁', '😂', '🙂', '😉', '😊', '😍', '😎', '🤔', '😐', '😴', '😢', '😡', '🙏', '👏', '🙌',
  '👍', '👎', '👌', '💪', '👀', '🎉', '🔥', '⭐', '✅', '❌', '⚠️', '❤️', '💡', '📌', '📦', '🚚',
  '💰', '📈', '📉', '⏰', '☕', '🍰', '🍽️', '🛠️',
];

export function initialsOf(name: string | null | undefined): string {
  const parts = (name ?? '').trim().split(/\s+/).filter(Boolean);
  if (parts.length === 0) return '?';
  return ((parts[0][0] ?? '') + (parts.length > 1 ? parts[parts.length - 1][0] : '')).toUpperCase();
}

export function formatTime(iso: string): string {
  return dateAs(iso, { hour: '2-digit', minute: '2-digit' });
}

export function formatDateTime(iso: string): string {
  return dateAs(iso, { dateStyle: 'medium', timeStyle: 'short' });
}

export function relativeTime(iso: string): string {
  const diff = Date.now() - new Date(iso).getTime();
  const m = Math.floor(diff / 60_000);
  if (m < 1) return tx('now');
  if (m < 60) return `${m}m`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h}h`;
  const d = Math.floor(h / 24);
  if (d < 7) return `${d}d`;
  return dateAs(iso, { day: 'numeric', month: 'short' });
}

export function dayKey(iso: string): string {
  return localDayOf(iso);
}

export function dayLabel(iso: string): string {
  if (dayKey(iso) === localDay()) return tx('Today');
  if (dayKey(iso) === dayFromToday(-1)) return tx('Yesterday');
  return dateAs(iso, { weekday: 'long', day: 'numeric', month: 'long', year: 'numeric' });
}

export function fileSize(bytes: number | null | undefined): string {
  if (bytes == null) return '';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}
