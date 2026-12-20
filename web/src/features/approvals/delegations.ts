import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';

/** Delegation of approvals (ADR-S104, APR-8): somebody decides for another person for some days. */

export interface PersonName {
  id: string;
  name: string;
}

export interface Delegation {
  id: string;
  user: PersonName | null;
  delegate: PersonName | null;
  startDate: string;
  endDate: string;
  entityTypes: string[];
  reason: string;
  state: 'scheduled' | 'active' | 'ended';
  createdBy: PersonName | null;
  endedAt: string | null;
  canEnd: boolean;
}

export interface DelegationOptions {
  /** Empty: no document type of this installation can be delegated. */
  entityTypes: string[];
  maxDays: number;
  /** May delegate for other people and sees the whole company. */
  canManage: boolean;
  users: PersonName[];
}

export interface DelegationInput {
  userId?: string;
  delegateId: string;
  startDate: string;
  endDate: string;
  entityTypes: string[];
  reason: string;
}

export function useDelegationOptions(search: string) {
  return useQuery<DelegationOptions>({
    queryKey: ['approvals', 'delegations', 'options', search],
    placeholderData: (previous) => previous,
    queryFn: async () =>
      (await api.get<DelegationOptions>('/approvals/delegations/options', { params: { search: search || undefined } }))
        .data,
  });
}

export function useDelegations(scope: 'mine' | 'all', enabled: boolean) {
  return useQuery<Delegation[]>({
    queryKey: ['approvals', 'delegations', scope],
    enabled,
    queryFn: async () => (await api.get<Delegation[]>('/approvals/delegations', { params: { scope } })).data,
  });
}

export function useCreateDelegation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: DelegationInput) => (await api.post<Delegation>('/approvals/delegations', input)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['approvals'] }),
  });
}

export function useEndDelegation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.post<Delegation>(`/approvals/delegations/${id}/end`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['approvals'] }),
  });
}
