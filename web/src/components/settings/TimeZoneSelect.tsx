import { useEffect, useMemo, useState } from 'react';
import { SearchableSelect, type SearchableSelectOption } from '@/components/ui/searchable-select';
import { tx } from '@/lib/i18n/tx';
import { zoneClock, zoneNames } from '@/lib/time-zones';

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
