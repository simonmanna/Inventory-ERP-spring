// ADR-S096 — kitchen print jobs and printers. Every hook tolerates an API that predates the print-job routes
// (404 → treated as "no print problems"), so the web keeps working against an older backend (C5).
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';

export type PrintJobStatus =
  | 'queued' | 'printing' | 'printed' | 'failed' | 'uncertain' | 'superseded' | 'unrouted';

export interface PrintJobFE {
  id: string;
  orderId: string | null;
  stationCode: string | null;
  printerId: string | null;
  printerName?: string | null;
  deliveryMode: 'server' | 'relay' | 'browser' | 'none';
  kind: 'kot' | 'kot_cancel';
  kotNumber: number | null;
  status: PrintJobStatus;
  attempts: number;
  maxAttempts: number;
  lastError: string | null;
  copyOf: string | null;
  copyNumber: number | null;
  createdAt: string;
  payload?: string;
  /** Health only: queued for a printer that was removed or disabled, or whose relay device was revoked. */
  undeliverable?: boolean;
}

export interface PrinterFE {
  id: string;
  name: string;
  kind: 'kitchen' | 'bar' | 'receipt';
  branchId: string | null;
  connection: string | null;
  deliveryMode: 'server' | 'relay' | 'browser';
  relayDeviceId: string | null;
  enabled: boolean;
  lastSeenAt: string | null;
}

export interface PrintHealthFE {
  status: 'ok' | 'attention';
  counts: Record<string, number>;
  attention: PrintJobFE[];
  printers: PrinterFE[];
}

const EMPTY_HEALTH: PrintHealthFE = { status: 'ok', counts: {}, attention: [], printers: [] };

const is404 = (e: any) => e?.response?.status === 404;

/** Print jobs that need a person; polled every 15 s while a terminal or KDS is open. */
export function usePrintHealth(enabled = true) {
  return useQuery({
    queryKey: ['pos-print-health'],
    enabled,
    refetchInterval: 15_000,
    retry: false,
    queryFn: async (): Promise<PrintHealthFE> => {
      try {
        return (await api.get<PrintHealthFE>('/pos/print-jobs/health')).data ?? EMPTY_HEALTH;
      } catch (e) {
        if (is404(e)) return EMPTY_HEALTH;
        throw e;
      }
    },
  });
}

export function useOrderPrintJobs(orderId: string | null | undefined) {
  return useQuery({
    queryKey: ['pos-print-jobs', orderId],
    enabled: !!orderId,
    retry: false,
    queryFn: async (): Promise<PrintJobFE[]> => {
      try {
        return (await api.get<PrintJobFE[]>('/pos/print-jobs', { params: { orderId } })).data ?? [];
      } catch (e) {
        if (is404(e)) return [];
        throw e;
      }
    },
  });
}

function useJobAction<TBody = void>(path: (id: string) => string, body?: (b: TBody) => unknown) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (args: { id: string } & (TBody extends void ? object : { body: TBody })) =>
      (await api.post<PrintJobFE>(path(args.id), body ? body((args as any).body) : {})).data,
    onSettled: () => {
      qc.invalidateQueries({ queryKey: ['pos-print-health'] });
      qc.invalidateQueries({ queryKey: ['pos-print-jobs'] });
    },
  });
}

/** Failed job → send the same job again (no duplicate ticket). */
export const useRetryPrintJob = () => useJobAction((id) => `/pos/print-jobs/${id}/retry`);
/** Uncertain job → a person saw it printed. */
export const useConfirmPrintJob = () => useJobAction((id) => `/pos/print-jobs/${id}/confirm-printed`);
/** Uncertain / failed job → print a labelled COPY (pos:override, audited). */
export const useReprintPrintJob = () =>
  useJobAction<{ reason: string }>((id) => `/pos/print-jobs/${id}/reprint`, (b) => b);

export function usePrinters() {
  return useQuery({
    queryKey: ['pos-printers'],
    retry: false,
    queryFn: async (): Promise<PrinterFE[]> => {
      try {
        return (await api.get<PrinterFE[]>('/pos/printers')).data ?? [];
      } catch (e) {
        if (is404(e)) return [];
        throw e;
      }
    },
  });
}

export type PrinterInput = Partial<Omit<PrinterFE, 'id' | 'lastSeenAt'>>;

export function useSavePrinter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, ...body }: PrinterInput & { id?: string }) =>
      id ? (await api.patch<PrinterFE>(`/pos/printers/${id}`, body)).data
        : (await api.post<PrinterFE>('/pos/printers', body)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-printers'] }),
  });
}

export function useDeletePrinter() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/pos/printers/${id}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['pos-printers'] }),
  });
}

/**
 * A kitchen ticket the kitchen printer has printed, or keeps in its queue. Null where no kitchen printer took it: then
 * this computer prints it. Printed by both, the kitchen would cook it twice.
 */
export function kitchenPrinterHas(result: any): 'printed' | 'waiting' | null {
  const status: string | undefined = result?.printStatus;
  if (status ? status === 'unrouted' : result?.backend === 'console') return null;
  return status === 'queued' || status === 'failed' || result?.ok === false ? 'waiting' : 'printed';
}

/** One line for a KOT print result: what the cashier should know, or null when it printed. */
export function describeKotResult(result: any): { level: 'error' | 'warning'; text: string } | null {
  const status: string | undefined = result?.printStatus;
  if (status === 'queued') {
    return { level: 'warning', text: result?.message || 'Kitchen ticket queued, not printed yet — it retries automatically' };
  }
  if (status === 'failed') {
    return { level: 'error', text: result?.message || 'Kitchen ticket failed to print' };
  }
  if (status === 'unrouted') {
    return { level: 'warning', text: 'No kitchen printer is set up — the ticket was not printed' };
  }
  if (!status && result?.ok === false && result?.message) {
    return { level: 'error', text: result.message };
  }
  return null;
}
