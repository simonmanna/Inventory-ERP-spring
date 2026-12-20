import { useEffect, useMemo, useState } from 'react';
import { SearchableSelect, type SearchableSelectOption } from '@/components/ui/searchable-select';
import { tx } from '@/lib/i18n/tx';

/** The zones a browser without `Intl.supportedValuesOf` still offers: East Africa, the neighbours and UTC. */
const FALLBACK = [
  'Africa/Addis_Ababa', 'Africa/Cairo', 'Africa/Dar_es_Salaam', 'Africa/Johannesburg', 'Africa/Juba', 'Africa/Kampala',
  'Africa/Khartoum', 'Africa/Kigali', 'Africa/Lagos', 'Africa/Nairobi', 'Asia/Dubai', 'Europe/London',
];

/** Every IANA zone this browser knows, with UTC, which browsers leave out. */
export function zoneNames(): string[] {
  const all = (Intl as { supportedValuesOf?: (key: string) => string[] }).supportedValuesOf?.('timeZone') ?? FALLBACK;
  return [...new Set(['UTC', ...all])];
}

/** The time of day in a zone and its distance from UTC at an instant, e.g. `UTC+02:00` and `14:05`. */
export function zoneClock(zone: string, at: number): { offset: string; time: string } {
  const parts = new Intl.DateTimeFormat('en-GB', {
    timeZone: zone, hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZoneName: 'longOffset',
  }).formatToParts(at);
  const part = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
  const offset = part('timeZoneName').replace('GMT', 'UTC');
  return { offset: offset === 'UTC' ? 'UTC+00:00' : offset, time: `${part('hour')}:${part('minute')}` };
}

/**
 * Picks a time zone by place ("Juba") or by offset ("+02:00"). The offset shown is today's: a zone, not an offset, is
 * stored, because countries change theirs (South Sudan did on 2021-02-01).
 */
export function TimeZoneSelect({ id, value, onValueChange, clearLabel, placeholder }: {
  id?: string;
  value: string;
  onValueChange: (zone: string) => void;
  clearLabel?: string;
  placeholder?: string;
}) {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, []);

  const options = useMemo<SearchableSelectOption[]>(() => {
    const names = zoneNames();
    return (value && !names.includes(value) ? [value, ...names] : names).map((zone) => {
      try {
        const { offset, time } = zoneClock(zone, now);
        return { value: zone, label: zone, hint: `${offset} · ${time}`, keywords: zone.replace(/[_/]/g, ' ') };
      } catch {
        return { value: zone, label: zone, hint: tx('Unknown time zone') };
      }
    });
  }, [now, value]);

  return (
    <div id={id}>
      <SearchableSelect value={value} onValueChange={onValueChange} options={options} clearLabel={clearLabel}
        placeholder={placeholder ?? tx('Choose a time zone')} searchPlaceholder={tx('Search a city, e.g. Juba')} />
    </div>
  );
}
