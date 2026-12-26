import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { PERMISSIONS, type PaginatedResult } from '@erp/shared';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';

export interface Uom {
  id: string;
  code: string;
  name: string;
  symbol: string | null;
  categoryId: string | null;
  category: string;
  factor: string;
  roundingPrecision: string;
  uomType: string;
  isBase: boolean;
  isActive: boolean;
}

export interface UomCategory {
  id: string;
  name: string;
  referenceUomId: string | null;
  isActive: boolean;
}

export interface UomInput {
  code: string;
  name: string;
  symbol?: string;
  categoryId?: string;
  factor?: number;
  roundingPrecision?: number;
  uomType?: string;
  isBase?: boolean;
  isActive?: boolean;
}

export interface UomCategoryInput {
  name: string;
  referenceUomId?: string;
  isActive?: boolean;
}

/** Asked only by those who may read them: an order or a bill shows its lines without the unit to everybody else. */
export function useUoms() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.uom.read));
  return useQuery({
    queryKey: ['uoms'],
    enabled: canRead,
    queryFn: async () => (await api.get<PaginatedResult<Uom>>('/uoms', { params: { pageSize: 500 } })).data?.data ?? [],
  });
}

/** Asked only by those who may read them: a stock-keeper sees the units without their groups. */
export function useUomCategories() {
  const canRead = useAuthStore((s) => s.hasPermission(PERMISSIONS.uomCategory.read));
  return useQuery({
    queryKey: ['uom-categories'],
    enabled: canRead,
    queryFn: async () =>
      (await api.get<PaginatedResult<UomCategory>>('/uom-categories', { params: { pageSize: 200 } })).data?.data ?? [],
  });
}

export function useSaveUom() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, data }: { id?: string; data: UomInput | Partial<UomInput> }) =>
      id ? (await api.patch<Uom>(`/uoms/${id}`, data)).data : (await api.post<Uom>('/uoms', data)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['uoms'] }),
  });
}

export function useSaveUomCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, data }: { id?: string; data: UomCategoryInput | Partial<UomCategoryInput> }) =>
      id
        ? (await api.patch<UomCategory>(`/uom-categories/${id}`, data)).data
        : (await api.post<UomCategory>('/uom-categories', data)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['uom-categories'] }),
  });
}

export function useDeleteUom() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/uoms/${id}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['uoms'] }),
  });
}

export function useDeleteUomCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/uom-categories/${id}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['uom-categories'] }),
  });
}

/** Unit code lookup for line displays ("24 BOX"); empty string when unknown or no unit. */
export function useUomCode(): (id?: string | null) => string {
  const { data = [] } = useUoms();
  return (id) => (id ? data.find((u) => u.id === id)?.code ?? '' : '');
}
