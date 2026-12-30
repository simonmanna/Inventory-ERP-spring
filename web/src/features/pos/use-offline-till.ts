import { useEffect, useState } from 'react';
import type { SyncEngine } from '@/lib/offline/engine';
import { unitsByProduct, type CustomerCredit, type PriceList } from '@/features/sales-field/offline-sales';
import type { OfflineTillData } from './offline-quote';
import { posEngine } from './pos-sync';

type Row = Record<string, unknown>;

async function read(engine: SyncEngine): Promise<OfflineTillData> {
  const st = engine.store;
  const [products, variants, units, priceLists, credit, ops] = await Promise.all([
    st.getRows<Row>('products'), st.getRows<Row>('productVariants'), st.getRows<Row>('uomConversions'),
    st.getRows<PriceList>('priceLists'), st.getRows<CustomerCredit>('customerCredit'), st.listOps(),
  ]);
  return {
    products: new Map(products.map((p) => [String(p.id), p])),
    variantPrices: new Map(variants.filter((v) => !v.deletedAt && v.price != null).map((v) => [String(v.id), Number(v.price)])),
    unitFactors: new Map(units.map((u) => [`${u.productId}:${u.uomId}`, Number(u.factor)])),
    units: unitsByProduct(units),
    priceLists, credit: new Map(credit.map((c) => [c.id, c])), ops,
  };
}

/**
 * The prices and credit this till has synced, read again after every sync and every sale kept on the device.
 * `null`: this browser is no registered device; `undefined`: not read yet.
 */
export function useOfflineTill(): OfflineTillData | null | undefined {
  const [data, setData] = useState<OfflineTillData | null | undefined>(undefined);
  useEffect(() => {
    let alive = true;
    let stop: (() => void) | undefined;
    void posEngine().then((engine) => {
      if (!alive) return;
      if (!engine) { setData(null); return; }
      let seen: string | undefined;
      stop = engine.subscribe((s) => {
        const now = `${s.lastSyncAt}:${s.pending}:${s.inFlight}:${s.rejected}`;
        if (now === seen) return;
        seen = now;
        void read(engine).then((d) => { if (alive && seen === now) setData(d); }).catch(() => { if (alive) setData((d) => d ?? null); });
      });
    }).catch(() => { if (alive) setData(null); }); // a browser without its local store still sells, at the cart's prices
    return () => { alive = false; stop?.(); };
  }, []);
  return data;
}
