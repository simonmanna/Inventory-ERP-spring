/**
 * ADR-S083 O2 — POS reads that keep working offline on a registered device.
 *
 * Online the REST answer is used (and, on a registered device, kept as the read's last good answer). When the request
 * gets no answer, the read is served from the pulled scopes when the server's shape can be rebuilt from them (menu,
 * payment methods), else from that last good answer. A refusal (any HTTP status) is never masked.
 */
import type { SyncEngine } from '@/lib/offline/engine';
import { localDay } from '@/lib/dates';
import type { CustomerCredit, PriceList } from '@/features/sales-field/offline-sales';
import { orgCur } from './currency';
import { menuFromRows, variantsFromRows } from './offline-shapes';
import { posEngine } from './pos-sync';
import { syncedCustomerLists, syncedTillLists, type AutomaticLists, type SyncedLists, type TillPriceList } from './till-price-lists';

export async function offlineRead<T>(key: string, fetch: () => Promise<T>,
    fromScopes?: (engine: SyncEngine) => Promise<T | undefined>): Promise<T> {
  try {
    const value = await fetch();
    void posEngine().then((e) => e?.store.setMeta({ [`lastGood:${key}`]: value })).catch(() => undefined);
    return value;
  } catch (e) {
    if ((e as { response?: unknown })?.response) throw e;
    const engine = await posEngine();
    if (!engine) throw e;
    const scoped = fromScopes ? await fromScopes(engine) : undefined;
    if (scoped !== undefined) return scoped;
    const last = await engine.store.getMeta<T>(`lastGood:${key}`);
    if (last !== undefined) return last;
    throw e;
  }
}

export async function menuFromScopes<T>(engine: SyncEngine): Promise<T | undefined> {
  return menuFromRows(await engine.store.getRows('menuItems'), await engine.store.getRows('menuCategories')) as T | undefined;
}

export async function variantsFromScopes<T>(engine: SyncEngine, productId: string): Promise<T | undefined> {
  return variantsFromRows(await engine.store.getRows('productVariants'), productId) as T | undefined;
}

const syncedLists = async (engine: SyncEngine): Promise<SyncedLists> =>
  ({ priceLists: await engine.store.getRows<PriceList>('priceLists'), currency: orgCur(), today: localDay() });

/** A till: its register, and the branch where the shift says so. One opened without a connection names the register only. */
export interface TillPlace {
  registerId?: string;
  branchId?: string | null;
}

/** ADR-S113: the price lists the till offers at its branch, as far as it has synced them. */
export async function tillListsFromScopes(engine: SyncEngine, { registerId, branchId }: TillPlace): Promise<TillPriceList[] | undefined> {
  const register = branchId === undefined && registerId
    ? await engine.store.getRow<{ branchId?: string | null }>('cashRegisters', registerId) : undefined;
  return syncedTillLists(await syncedLists(engine), branchId ?? register?.branchId);
}

/** ADR-S113: the price lists a customer has without anybody choosing one, as far as the till has synced them. */
export async function customerListsFromScopes(engine: SyncEngine, partnerId: string): Promise<AutomaticLists | undefined> {
  return syncedCustomerLists(await syncedLists(engine), await engine.store.getRow<CustomerCredit>('customerCredit', partnerId));
}

export async function paymentMethodsFromScopes<T>(engine: SyncEngine): Promise<T | undefined> {
  const rows = await engine.store.getRows('paymentMethods');
  return rows.length ? ([...rows].sort((a, b) => Number(a.sortOrder ?? 0) - Number(b.sortOrder ?? 0)) as T) : undefined;
}
