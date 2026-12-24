import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import type { QbKind, QbRow } from './iif';

// ADR-S110: the lists of a QuickBooks Desktop company.

const BASE = '/quickbooks/lists';
/** The server takes at most 500 rows at a time. */
export const QB_CHUNK = 200;

export interface QbTarget { id: string; code: string; name: string; categoryKey: string | null; classification: string | null }
export interface QbCategory { key: string; name: string; classification: string }

export interface QbCheckedRow {
  name: string;
  /** `linked`: done by an earlier import. `job`: stands for its customer. `blocked`: not imported, the notes say why. */
  status: 'new' | 'linked' | 'job' | 'blocked';
  suggestion: QbTarget | null;
  notes: string[];
  // accounts only
  code?: string | null;
  categoryKey?: string;
  classification?: string;
  mustMatch?: boolean;
}

export interface QbCheck { rows: QbCheckedRow[]; targets: QbTarget[]; categories: QbCategory[] }

export interface QbDecision { action: 'create' | 'match' | 'skip'; targetId?: string; code?: string; categoryKey?: string }

export interface QbResult { created: number; matched: number; alreadyDone: number; skipped: number }

export interface QbRun {
  id: string; fileNames: string; createdAt: string; createdBy: string | null;
  accounts: number; customers: number; vendors: number; items: number; created: number;
}

export function chunks<T>(rows: T[], size = QB_CHUNK): T[][] {
  const out: T[][] = [];
  for (let i = 0; i < rows.length; i += size) out.push(rows.slice(i, i + size));
  return out;
}

export async function checkList(kind: QbKind, rows: QbRow[]): Promise<QbCheck> {
  const all: QbCheck = { rows: [], targets: [], categories: [] };
  for (const part of chunks(rows, 500)) {
    const { data } = await api.post<QbCheck>(`${BASE}/check`, { kind, rows: part });
    all.rows.push(...data.rows);
    all.targets = data.targets ?? [];
    all.categories = data.categories ?? [];
  }
  return all;
}

export const startRun = (fileNames: string) => idempotentPost<{ id: string }>(`${BASE}/runs`, { fileNames });

export const sendRows = (runId: string, kind: QbKind, rows: Array<QbRow & QbDecision>) =>
  idempotentPost<QbResult>(`${BASE}/runs/${runId}/rows`, { kind, rows }, { timeout: 300_000 });

export const useQbRuns = () => useQuery({
  queryKey: ['quickbooks-runs'],
  queryFn: async () => (await api.get<QbRun[]>(`${BASE}/runs`)).data,
});
