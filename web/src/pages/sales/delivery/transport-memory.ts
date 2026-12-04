/**
 * Transport details remembered from earlier deliveries, so a truck that comes back does not have to be typed again:
 * pick its registration and the driver, phone, vehicle type and transport company fill in.
 */

export interface TransportDetails {
  vehiclePlate: string; driverName: string; driverPhone: string; vehicleType: string; transportCompany: string;
}

interface DeliveryLike {
  vehiclePlate?: string | null; driverName?: string | null; driverPhone?: string | null; vehicleType?: string | null;
  transportCompany?: string | null; createdAt?: string | null; status?: string | null; stage?: string | null;
}

const clean = (v: string | null | undefined) => (v ?? '').trim();

/** Registration as compared: case, spaces and dashes ignored ("ubh 123d" = "UBH-123D"). */
export const plateKey = (plate: string | null | undefined) => clean(plate).toUpperCase().replace(/[\s-]+/g, '');

const details = (d: DeliveryLike): TransportDetails => ({
  vehiclePlate: clean(d.vehiclePlate), driverName: clean(d.driverName), driverPhone: clean(d.driverPhone),
  vehicleType: clean(d.vehicleType), transportCompany: clean(d.transportCompany),
});

const newestFirst = <T extends DeliveryLike>(rows: T[]) =>
  [...rows].sort((a, b) => String(b.createdAt ?? '').localeCompare(String(a.createdAt ?? '')));

/** One entry per vehicle (newest details win), newest first; cancelled deliveries and blank plates are skipped. */
export function knownVehicles(rows: DeliveryLike[] | undefined, max = 50): TransportDetails[] {
  const seen = new Set<string>();
  const out: TransportDetails[] = [];
  for (const d of newestFirst(rows ?? [])) {
    const key = plateKey(d.vehiclePlate);
    if (!key || seen.has(key) || d.stage === 'cancelled' || d.status === 'cancelled') continue;
    seen.add(key);
    out.push(details(d));
    if (out.length >= max) break;
  }
  return out;
}

/** The transport of the newest (not cancelled) delivery that names a vehicle or driver, or null. */
export function lastTransport(rows: DeliveryLike[] | undefined): TransportDetails | null {
  const d = newestFirst(rows ?? []).find((x) => x.stage !== 'cancelled' && x.status !== 'cancelled'
    && (clean(x.vehiclePlate) || clean(x.driverName)));
  return d ? details(d) : null;
}

/** Unique non-blank values of one field, in first-seen order (for input suggestions). */
export function distinct(rows: TransportDetails[], key: keyof TransportDetails): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const r of rows) {
    const v = r[key];
    const k = v.toLowerCase();
    if (v && !seen.has(k)) { seen.add(k); out.push(v); }
  }
  return out;
}

/**
 * Fills the empty transport fields of {@code form} from {@code from}; a field the user already typed is kept unless
 * {@code overwrite}. Returns only the fields that change.
 */
export function fillTransport(form: TransportDetails, from: TransportDetails, overwrite = false): Partial<TransportDetails> {
  const out: Partial<TransportDetails> = {};
  (Object.keys(from) as Array<keyof TransportDetails>).forEach((k) => {
    if (from[k] && (overwrite || !clean(form[k])) && form[k] !== from[k]) out[k] = from[k];
  });
  return out;
}
