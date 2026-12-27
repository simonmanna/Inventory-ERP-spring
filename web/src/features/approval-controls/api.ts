import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';

export interface Option {
  id: string;
  name: string;
}

/** Branch choices for a condition; empty when the viewer cannot read branches. */
export function useBranchChoices() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.branch.read));
  return useQuery<Option[]>({
    queryKey: ['approval-controls', 'branches'],
    enabled: canRead,
    retry: false,
    queryFn: async () => (await api.get('/branches', { params: { pageSize: 200 } })).data.data ?? [],
  });
}

/** Department choices; empty when HR is off or the viewer cannot read it. */
export function useDepartmentChoices() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.hr.read));
  return useQuery<Option[]>({
    queryKey: ['approval-controls', 'departments'],
    enabled: canRead,
    retry: false,
    // unlike the branches, the HR lists come as `rows`
    queryFn: async () => (await api.get('/hr/departments', { params: { take: 200 } })).data.rows ?? [],
  });
}

/** Which budgets a document would touch and how far it takes them. */
export interface BudgetCheck {
  budgetId: string;
  name: string;
  controlMode: 'warn' | 'block';
  projected: number | string;
  amount: number | string;
  percent: number | string;
  exceeded: boolean;
  warning: boolean;
}

/** A write under controlled configuration answers this instead of the row. */
export function isHeldForApproval(body: unknown): boolean {
  return !!(body as { pendingApproval?: boolean } | null)?.pendingApproval;
}
