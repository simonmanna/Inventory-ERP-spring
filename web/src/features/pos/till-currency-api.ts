/**
 * Till currencies (ADR-S106): the reads and writes of the tills and of their set-up screens.
 *
 * The till's own read (`useTillCurrencies`) keeps working offline on a registered device: a queued sale keeps the rate
 * row the till showed, and the server lists it for review when another rate was in force.
 */
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';
import type { MultiCurrencySettings } from './api';
import { offlineRead } from './offline-reads';
import type { TillCurrencies, TillCurrency } from './till-currency';

/** What the till may take and give: `GET /pos/till-currencies`. With a shift it also says what each drawer holds. */
export function useTillCurrencies(cashRegisterId?: string | null, cashSessionId?: string | null, enabled = true, every?: number) {
  const org = useAuthStore((s) => s.organization?.id);
  return useQuery({
    queryKey: ['pos-till-currencies', org, cashRegisterId ?? null, cashSessionId ?? null],
    enabled,
    networkMode: 'always', // offlineRead serves the last good answer (ADR-S083 O2)
    // The answer for a shift also says what each drawer holds, so it is kept apart from the answer without one.
    queryFn: () => offlineRead(`pos-till-currencies:${cashRegisterId ?? ''}${cashSessionId ? ':shift' : ''}`, async () => (await api.get<TillCurrencies>(
      '/pos/till-currencies', { params: { cashRegisterId: cashRegisterId || undefined, cashSessionId: cashSessionId || undefined } },
    )).data),
    // With a shift the answer says what each drawer holds, and every sale changes that: it is read again each time a
    // screen asks. Without a shift it is rates and notes, which change a few times a day.
    staleTime: cashSessionId ? 0 : 30_000,
    refetchInterval: (query) => (every && query.state.data?.enabled ? every : false),
  });
}

/**
 * Keeps the rates of an open till fresh between two payments. A sale without a connection is made at the rates the till
 * read last: without this at those of the payment window before, and on a new shift at yesterday's.
 */
export function useFreshTillRates(cashRegisterId?: string | null, cashSessionId?: string | null) {
  useTillCurrencies(cashRegisterId, cashSessionId, !!cashSessionId, 5 * 60_000);
}

export interface TillCurrencySetupRow extends TillCurrency {
  id: string;
  isActive: boolean;
  sortOrder: number;
  pendingRates: number;
  drawerAccounts: number;
  ready: boolean;
}

export interface TillCurrencySetup {
  enabled: boolean;
  baseCurrency: TillCurrency;
  requireRateApproval: boolean;
  /** A new rate that differs by more percent from the one in force has to be confirmed (absent on an older server). */
  largeChangePct?: number | string;
  /** A new till rate is the exchange rate of the whole system as well (absent on an older server). */
  applyToBooks?: boolean;
  currencies: TillCurrencySetupRow[];
}

/** The set-up screen's view: every till currency, active or not. */
export function useTillCurrencySetup(enabled = true) {
  return useQuery({
    queryKey: ['pos-till-currency-setup'],
    enabled,
    // Rates are entered and approved by other people: read again each time it is shown, and while a rate waits.
    staleTime: 0,
    refetchInterval: (q) => (q.state.data?.currencies.some((c) => c.pendingRates > 0) ? 10_000 : false),
    queryFn: async () => (await api.get<TillCurrencySetup>('/pos/till-currencies/setup')).data,
  });
}

/**
 * The till currencies on offer with their rates, for whoever may read rates. None without that right and in a company
 * whose tills take no other currency: such a company sees nothing of this feature.
 */
export function useOfferedTillRates(): { setup?: TillCurrencySetup; offered: TillCurrencySetupRow[] } {
  const allowed = useAuthStore((s) => s.hasPermission(PERMISSIONS.pos.read) && s.hasPermission(PERMISSIONS.currency.read));
  const { data: setup } = useTillCurrencySetup(allowed);
  return { setup, offered: allowed && setup?.enabled ? setup.currencies.filter((c) => c.isActive) : [] };
}

function refreshSetup(qc: ReturnType<typeof useQueryClient>) {
  qc.invalidateQueries({ queryKey: ['pos-till-currency-setup'] });
  qc.invalidateQueries({ queryKey: ['pos-till-currencies'] });
  qc.invalidateQueries({ queryKey: ['pos-till-rates'] });
}

/** Add a currency to the tills, or change how it is used. A field left out keeps its value. */
export function useSaveTillCurrency() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ code, ...body }: {
      code: string; isActive?: boolean; sortOrder?: number; rateMode?: 'single' | 'buy_sell'; allowChange?: boolean;
    }) => (await api.put(`/pos/till-currencies/${encodeURIComponent(code)}`, body)).data,
    onSuccess: () => refreshSetup(qc),
  });
}

export interface TillRateHistoryRow {
  id: string;
  currencyCode: string;
  side: 'buy' | 'sell';
  rate: number | string;
  previousRate: number | string | null;
  effectiveAt: string;
  inForceSince: string | null;
  status: 'pending' | 'approved' | 'rejected' | string;
  /** Of an approved rate: one per currency is active, the one entered last; `planned` starts later. */
  use?: 'active' | 'inactive' | 'planned' | null;
  reason: string | null;
  enteredBy: string | null;
  enteredByName: string | null;
  enteredAt: string | null;
  approvedBy: string | null;
  approvedByName: string | null;
  approvedAt: string | null;
}

/** Every till rate ever entered, newest first; a rate is never overwritten. */
export function useTillRateHistory(currencyCode?: string, enabled = true, limit = 60) {
  return useQuery({
    queryKey: ['pos-till-rates', currencyCode ?? null, limit],
    enabled,
    staleTime: 0,
    queryFn: async () => (await api.get<TillRateHistoryRow[]>('/pos/till-rates/history', {
      params: { currencyCode: currencyCode || undefined, limit },
    })).data,
  });
}

/**
 * Enter a new till rate. `sellRate` is left out by a currency that uses one rate for both directions. A rate far from the
 * one in force is refused (`largeRateChanges`) until it is sent again with `confirmLargeChange`.
 */
export function useEnterTillRate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: {
      currencyCode: string; buyRate: number; sellRate?: number; reason: string; confirmLargeChange?: boolean;
    }) => (await api.post('/pos/till-rates', body)).data,
    onSuccess: () => {
      refreshSetup(qc);
      qc.invalidateQueries({ queryKey: ['currency-rates'] });
    },
  });
}

/** Approve or reject a rate that waits for a second person (the person who entered it cannot). */
export function useDecideTillRate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, approve }: { id: string; approve: boolean }) =>
      (await api.post(`/currencies/rates/${id}/${approve ? 'approve' : 'reject'}`)).data,
    onSuccess: () => {
      refreshSetup(qc);
      qc.invalidateQueries({ queryKey: ['currency-rates'] });
    },
  });
}

/** Whether a till rate waits for a second person, and from which change on it has to be confirmed (left out: as it is). */
export function useSaveTillRatePolicy() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: { requireApproval: boolean; largeChangePct?: number; applyToBooks?: boolean }) => (await api.put('/pos/till-rates/policy', body)).data,
    onSuccess: () => {
      refreshSetup(qc);
      qc.invalidateQueries({ queryKey: ['currency-rates'] });
    },
  });
}

export interface DenominationRow {
  faceValue: number | string;
  kind: 'note' | 'coin' | null;
  isActive: boolean;
}

/** The notes and coins of a currency; `starter` says the company has not saved its own list yet. */
export function useDenominations(code?: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-denominations', code ?? null],
    enabled: enabled && !!code,
    queryFn: async () => (await api.get<{ currencyCode: string; decimals: number; starter: boolean; denominations: DenominationRow[] }>(
      `/pos/denominations/${encodeURIComponent(code!)}`)).data,
  });
}

export function useSaveDenominations() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ code, denominations }: { code: string; denominations: Array<{ faceValue: number; kind?: 'note' | 'coin'; isActive?: boolean }> }) =>
      (await api.put(`/pos/denominations/${encodeURIComponent(code)}`, { denominations })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-denominations'] });
      refreshSetup(qc);
    },
  });
}

export interface TillDrawerRow {
  id: string;
  cashRegisterId: string;
  registerCode: string;
  registerName: string;
  currencyCode: string;
  accountId: string;
  accountCode: string;
  accountName: string;
}

/** The account that holds a register's cash of each till currency. */
export function useTillDrawers(cashRegisterId?: string, enabled = true) {
  return useQuery({
    queryKey: ['pos-till-drawers', cashRegisterId ?? null],
    enabled,
    queryFn: async () => (await api.get<TillDrawerRow[]>('/pos/till-currencies/drawers', {
      params: { cashRegisterId: cashRegisterId || undefined },
    })).data,
  });
}

export function useSetTillDrawer() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ code, cashRegisterId, accountId }: { code: string; cashRegisterId: string; accountId: string }) =>
      (await api.put(`/pos/till-currencies/${encodeURIComponent(code)}/drawers/${cashRegisterId}`, { accountId })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['pos-till-drawers'] });
      refreshSetup(qc);
    },
  });
}

export type RefundPolicy = 'base_original' | 'tender_original' | 'tender_current';

/** Save part of `multiCurrency` of the POS settings: the refund rules, or when a rate gets old. The rest stays as it is. */
export function useSaveMultiCurrency() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: MultiCurrencySettings) => (await api.patch('/pos/settings', { multiCurrency: body })).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-settings'] }),
  });
}
