/** Phones of field operators (ADR-S111 step 2): who has one, blocking it, and what a blocked phone still held. */
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import type { Thickness } from './measurements-api';
import { tx } from '@/lib/i18n/tx';

export interface FieldPhone {
  id: string; label: string | null; appVersion: string | null; userId: string; userName: string | null; userActive: boolean | null;
  unsentJobs: number; lastSeenAt: string | null; createdAt: string; revokedAt: string | null; revokeReason: string | null;
  decision: 'recover' | 'wipe' | null; recoveredAt: string | null; wipedAt: string | null; toReview: number;
}
export interface RecoveredJob {
  id: string; deviceId: string; label: string | null; userName: string | null; sheetNumber: string | null; status: 'pending' | 'accepted' | 'dismissed';
  createdAt: string; photos: string[];
  content: {
    prospectName?: string | null; siteText?: string | null; stone?: string | null; thickness?: Thickness | null; notes?: string | null; unit?: string;
    groups?: Array<{ name: string; rows: Array<{ sideA: number; sideB: number; pieces?: number; piecesSource?: string; label?: string | null }> }>;
  };
}

const BASE = '/sales/field-devices';

export function phoneState(p: FieldPhone): { label: string; tone: 'neutral' | 'info' | 'success' | 'warning' | 'danger' } {
  if (p.wipedAt) return { label: tx('Emptied'), tone: 'neutral' };
  if (!p.revokedAt) return { label: tx('In use'), tone: 'success' };
  if (p.decision === 'recover') return { label: tx('Handing in its jobs'), tone: 'info' };
  if (p.decision === 'wipe') return { label: tx('Will be emptied'), tone: 'info' };
  return p.unsentJobs > 0 ? { label: tx('Blocked, decide'), tone: 'danger' } : { label: tx('Blocked'), tone: 'warning' };
}

export function useFieldPhones() {
  return useQuery({ queryKey: ['field-phones', 'list'], queryFn: async () => (await api.get<FieldPhone[]>(BASE)).data });
}

export function useRecoveredJobs() {
  return useQuery({ queryKey: ['field-phones', 'recovered'], queryFn: async () => (await api.get<RecoveredJob[]>(`${BASE}/recovered`)).data });
}

export function usePhoneAction() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ path, body }: { path: string; body?: Record<string, unknown> }) => (await api.post<{ id?: string; number?: string }>(`${BASE}/${path}`, body ?? {})).data,
    onSettled: () => {
      void qc.invalidateQueries({ queryKey: ['field-phones'] });
      void qc.invalidateQueries({ queryKey: ['measurements', 'list'] });
    },
  });
}
