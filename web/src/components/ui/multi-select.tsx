import * as React from 'react';
import { Check, ChevronDown, Search, X } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';

export interface MultiSelectOption { value: string; label: string }

interface MultiSelectProps {
  values: string[];
  onChange: (values: string[]) => void;
  options: MultiSelectOption[];
  /** Name of the control for screen readers. */
  label: string;
  /** Shown while nothing is chosen, which means everything. */
  allLabel?: string;
  /** Names of chosen values that are not among `options` (lists searched on the server). */
  names?: Record<string, string>;
  /** Server-side search: called as the user types; `options` are then shown as they come. */
  onQueryChange?: (query: string) => void;
  loading?: boolean;
  /** A note under the options, e.g. that the list holds more than it shows. */
  footer?: React.ReactNode;
  disabled?: boolean;
  className?: string;
  align?: 'start' | 'end';
}

/** Lists shorter than this are read faster than searched. */
const SEARCH_FROM = 8;

/**
 * Picks any number of values from a list; every click applies at once and the panel stays open for the next one. The
 * chosen values are listed first when the panel opens. Keyboard: ↑/↓ move, Enter toggles, Esc closes.
 */
export function MultiSelect({
  values: given, onChange, options, label, allLabel = tx('All'), names, onQueryChange, loading, footer, disabled, className, align = 'start',
}: MultiSelectProps) {
  const [open, setOpen] = React.useState(false);
  const [query, setQuery] = React.useState('');
  const [active, setActive] = React.useState(0);
  const [first, setFirst] = React.useState<string[]>([]);
  const listRef = React.useRef<HTMLDivElement>(null);
  const id = React.useId();
  const remote = !!onQueryChange;
  // a tick shows at once and the next one adds to it, however long the page takes to draw what the first one changed
  const [values, setValues] = React.useState(given);
  const latest = React.useRef(given);
  const same = given.join('\n');
  React.useEffect(() => {
    latest.current = given;
    setValues(given);
    // the list is made anew every time the page draws; only other values count
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [same]);
  const pick = (next: string[]) => {
    latest.current = next;
    setValues(next);
    onChange(next);
  };

  const nameOf = (v: string) => options.find((o) => o.value === v)?.label ?? names?.[v] ?? v;
  const shown = React.useMemo(() => {
    const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
    if (words.length > 0) return remote ? options : options.filter((o) => words.every((w) => o.label.toLowerCase().includes(w)));
    // what was chosen when the panel opened stays on top; a click does not move rows under the pointer
    const chosen = first.map((v) => ({ value: v, label: options.find((o) => o.value === v)?.label ?? names?.[v] ?? v }));
    return [...chosen, ...options.filter((o) => !first.includes(o.value))];
  }, [options, query, remote, first, names]);

  const change = (o: boolean) => {
    setOpen(o);
    if (o) {
      setFirst(values);
      setQuery('');
      setActive(0);
      onQueryChange?.('');
    }
  };
  const type = (v: string) => {
    setQuery(v);
    setActive(0);
    onQueryChange?.(v);
  };
  const toggle = (v: string) => pick(latest.current.includes(v) ? latest.current.filter((x) => x !== v) : [...latest.current, v]);
  const onKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      setActive((i) => Math.max(0, Math.min(shown.length - 1, i + (e.key === 'ArrowDown' ? 1 : -1))));
    } else if (e.key === 'Enter' && shown[active] && !(e.target as HTMLElement).closest('[data-clear]')) {
      e.preventDefault();
      toggle(shown[active].value);
    }
  };
  React.useEffect(() => {
    if (open) listRef.current?.querySelector('[data-active="true"]')?.scrollIntoView({ block: 'nearest' });
  }, [active, open]);

  const searchable = remote || options.length >= SEARCH_FROM;
  const text = values.length === 0 ? allLabel : values.length === 1 ? nameOf(values[0]) : tx('{{count}} selected', { count: values.length });
  return (
    <Popover open={open} onOpenChange={change}>
      <PopoverTrigger asChild>
        <button type="button" disabled={disabled} aria-label={`${label}: ${text}`} title={values.length > 1 ? values.map(nameOf).join(', ') : undefined}
          className={cn('flex h-9 w-full min-w-0 items-center justify-between gap-2 rounded-md border border-input bg-background px-3 text-sm shadow-sm transition-colors focus:outline-none focus-visible:ring-1 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50',
            values.length > 0 ? 'border-primary/60 bg-primary/5 font-medium' : 'text-muted-foreground', className)}>
          <span className="truncate text-start">{text}</span>
          <ChevronDown className="h-4 w-4 shrink-0 opacity-50" />
        </button>
      </PopoverTrigger>
      <PopoverContent align={align} className="w-[max(var(--radix-popover-trigger-width),16rem)] max-w-[calc(100vw-2rem)] p-0"
        onKeyDown={searchable ? undefined : onKeyDown}
        onOpenAutoFocus={(e) => {
          e.preventDefault();
          (e.currentTarget as HTMLElement).querySelector<HTMLElement>('input, [role="listbox"]')?.focus();
        }}>
        {searchable && (
          <div className="flex items-center gap-2 border-b px-3">
            <Search className="h-4 w-4 shrink-0 opacity-50" />
            <input value={query} onChange={(e) => type(e.target.value)} onKeyDown={onKeyDown} placeholder={tx('Search…')} aria-label={tx('Search…')}
              aria-controls={id} aria-activedescendant={shown[active] ? `${id}-${active}` : undefined}
              className="h-9 w-full bg-transparent text-sm outline-none placeholder:text-muted-foreground focus-visible:ring-0 focus-visible:ring-offset-0" />
          </div>
        )}
        <div ref={listRef} id={id} role="listbox" aria-multiselectable aria-label={label} tabIndex={searchable ? -1 : 0} className="max-h-64 overflow-y-auto p-1 outline-none">
          {shown.length === 0 && <p className="px-3 py-6 text-center text-sm text-muted-foreground">{loading ? '…' : tx('No matches found')}</p>}
          {shown.map((o, i) => {
            const on = values.includes(o.value);
            return (
              <button key={o.value} id={`${id}-${i}`} type="button" role="option" aria-selected={on} tabIndex={-1} data-active={i === active}
                onMouseEnter={() => setActive(i)} onClick={() => toggle(o.value)}
                className={cn('flex w-full items-center gap-2 rounded-sm px-2 py-1.5 text-start text-sm outline-none', i === active && 'bg-accent text-accent-foreground')}>
                <span className={cn('flex h-4 w-4 shrink-0 items-center justify-center rounded border', on ? 'border-primary bg-primary text-primary-foreground' : 'border-input')}>
                  {on && <Check className="h-3 w-3" />}
                </span>
                <span className="min-w-0 flex-1 truncate" title={o.label}>{o.label}</span>
              </button>
            );
          })}
        </div>
        {(footer || values.length > 0) && (
          <div className="flex items-center justify-between gap-2 border-t px-3 py-1.5 text-xs text-muted-foreground">
            <span className="min-w-0">{footer}</span>
            {values.length > 0 && (
              <button type="button" data-clear onClick={() => pick([])} className="inline-flex shrink-0 items-center gap-1 font-medium text-foreground hover:underline">
                <X className="h-3 w-3" />{tx('Clear')}
              </button>
            )}
          </div>
        )}
      </PopoverContent>
    </Popover>
  );
}
