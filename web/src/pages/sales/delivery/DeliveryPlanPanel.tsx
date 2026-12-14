import { useState } from 'react';
import { ChevronDown, Crosshair } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { date as fmtDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import type { PlanMethod } from '@/features/sales/delivery-api';
import type { HandoverForm } from '../handover-draft';
import { Labeled, useStockLocations } from './DeliveryEditorDialog';
import { PLAN_MAIN, PLAN_MORE, filledMore } from './delivery-view';
import { METHOD_TO_PLAN, MethodSelect, PLAN_TO_METHOD } from './delivery-ui';

export const PLAN_METHODS: PlanMethod[] = ['pickup', 'delivery', 'transfer', 'courier'];

/**
 * Order-level delivery plan: how the goods reach the customer, from where, to where, and whether the order may be split
 * into several deliveries. These are the defaults every new delivery starts from. Only the fields of the chosen method
 * show; the rest folds under "Location & site details". Invoices reuse it: {@code methods} limits the methods to what
 * the document supports and {@code hide} drops fields it does not store (a hidden {@code locationId} shows the
 * document's fixed stock location read-only).
 */
export function DeliveryPlanPanel({ value, onChange, locked, fallbackLocationName, methods = PLAN_METHODS, hide = [], defaultOpen = false, trackedPerDelivery }: {
  value: HandoverForm; onChange: (f: HandoverForm) => void; locked: boolean; fallbackLocationName?: string | null;
  methods?: PlanMethod[]; hide?: Array<keyof HandoverForm>; defaultOpen?: boolean;
  /** Sales orders: a courier's tracking reference belongs to each delivery, not to the plan. */
  trackedPerDelivery?: boolean;
}) {
  const locations = useStockLocations();
  const [more, setMore] = useState(defaultOpen);
  const set = <K extends keyof HandoverForm>(k: K, v: HandoverForm[K]) => onChange({ ...value, [k]: v });
  const m = value.method;
  const collect = m === 'pickup';
  const multiple = value.deliveryScope !== 'full';
  const locs = (locations.data?.data ?? []).filter((l) => l.isActive || l.id === value.locationId || l.id === value.destinationLocationId);
  const locName = (id?: string) => locs.find((l) => l.id === id)?.name ?? null;
  const filled = filledMore(value, hide);

  const locate = () => {
    if (!navigator.geolocation) { toast.error(tx('Location is not available on this device')); return; }
    navigator.geolocation.getCurrentPosition(
      (p) => set('gpsCoordinates', `${p.coords.latitude.toFixed(6)}, ${p.coords.longitude.toFixed(6)}`),
      () => toast.error(tx('Could not read your location')),
      { enableHighAccuracy: true, timeout: 10_000 },
    );
  };

  const LABEL: Partial<Record<keyof HandoverForm, string>> = {
    address: m === 'transfer' ? tx('Destination address') : tx('Delivery address / site'),
    scheduledDate: collect ? tx('Collection date') : tx('Planned date'), deadline: tx('Deadline'),
    contactName: collect ? tx('Collected by') : tx('Contact person'), contactPhone: tx('Contact telephone'),
    courierName: tx('Courier / logistics company'), landmark: tx('Landmark'), gpsCoordinates: tx('GPS coordinates'),
    loadingSite: tx('Loading location'), offloadingSite: tx('Offloading location'), offloadingEquipment: tx('Offloading equipment'),
    locationId: collect ? tx('Collect from (store / warehouse)') : tx('Dispatch warehouse'), destinationLocationId: tx('Destination warehouse'),
  };
  const PLACEHOLDER: Partial<Record<keyof HandoverForm, string>> = {
    address: tx('e.g. Plot 12, Industrial Area, Kampala'), landmark: tx('e.g. Opposite Total petrol station'), gpsCoordinates: '0.3476, 32.5825',
  };
  const DATES: Array<keyof HandoverForm> = ['scheduledDate', 'deadline'];
  const select = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

  const readOnly = (k: keyof HandoverForm) => {
    const v = value[k] as string | undefined;
    if (k === 'locationId') return locName(v) ?? fallbackLocationName;
    if (k === 'destinationLocationId') return locName(v);
    if (k === 'offloadingEquipment') return v === 'yes' ? tx('Required') : v === 'no' ? tx('Not required') : null;
    return v && DATES.includes(k) ? fmtDate(v) : v;
  };
  const control = (k: keyof HandoverForm) => {
    if (k === 'locationId' || k === 'destinationLocationId') {
      return (
        <select className={select} value={value[k] ?? ''} onChange={(e) => set(k, e.target.value)}>
          <option value="">{tx('Select a warehouse')}</option>
          {locs.map((l) => <option key={l.id} value={l.id}>{l.name} ({l.code})</option>)}
        </select>
      );
    }
    if (k === 'offloadingEquipment') {
      return (
        <select className={select} value={value.offloadingEquipment} onChange={(e) => set(k, e.target.value as HandoverForm['offloadingEquipment'])}>
          <option value="">—</option><option value="yes">{tx('Required')}</option><option value="no">{tx('Not required')}</option>
        </select>
      );
    }
    const input = (
      <Input type={DATES.includes(k) ? 'date' : k === 'contactPhone' ? 'tel' : k === 'address' ? 'search' : 'text'} value={(value[k] as string) ?? ''} placeholder={PLACEHOLDER[k]}
        onChange={(e) => set(k, e.target.value as never)} />
    );
    if (k !== 'gpsCoordinates') return input;
    return (
      <div className="flex gap-1.5">{input}
        <Button type="button" variant="outline" size="icon" title={tx('Use my location')} aria-label={tx('Use my location')} onClick={locate}><Crosshair className="h-4 w-4" /></Button>
      </div>
    );
  };
  const field = (k: keyof HandoverForm) => {
    const hidden = hide.includes(k);
    if (hidden && k !== 'locationId') return null;
    return (
      <Labeled key={k} label={LABEL[k] ?? k} className={k === 'address' ? 'sm:col-span-2' : undefined}>
        {locked || hidden ? <p className="py-2 text-sm">{(hidden ? fallbackLocationName : readOnly(k)) || '—'}</p> : control(k)}
      </Labeled>
    );
  };
  const grid = 'grid gap-3 sm:grid-cols-2 lg:grid-cols-5';

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-x-5 gap-y-2">
        <MethodSelect value={PLAN_TO_METHOD[m]} methods={methods.map((pm) => PLAN_TO_METHOD[pm])} disabled={locked} onChange={(dm) => set('method', METHOD_TO_PLAN[dm])} />
        <label className="flex items-center gap-2 text-sm">
          <input type="checkbox" className="h-4 w-4 accent-primary" checked={multiple} disabled={locked} onChange={(e) => set('deliveryScope', e.target.checked ? 'partial' : 'full')} />
          <span>{tx('Allow multiple deliveries')} <span className="text-xs text-muted-foreground">· {multiple ? tx('may be split into several shipments') : tx('one full shipment')}</span></span>
        </label>
      </div>
      <div className={grid}>{PLAN_MAIN[m].map(field)}</div>
      {trackedPerDelivery && m === 'courier' && <p className="text-xs text-muted-foreground">{tx('The tracking reference is entered on each delivery.')}</p>}
      <div>
        <button type="button" className="flex items-center gap-1 text-sm font-medium text-primary hover:underline" onClick={() => setMore((x) => !x)} aria-expanded={more}>
          <ChevronDown className={cn('h-4 w-4 transition-transform', more && 'rotate-180')} />{tx('Location & site details')}
          {!more && filled > 0 && <span className="font-normal text-muted-foreground">· {filled} {tx('filled')}</span>}
        </button>
        {more && <div className={cn(grid, 'mt-2')}>{PLAN_MORE[m].map(field)}</div>}
      </div>
    </div>
  );
}
