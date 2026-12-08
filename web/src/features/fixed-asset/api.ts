import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { PaginatedResult } from '@erp/shared';
import { api } from '@/lib/api';
import { idempotentPost } from '@/lib/idempotent-request';
import type {
  Asset, AssetCategory, AssetAcquisition, AssetAssignment, AssetTransfer, AssetDepreciation, AssetUsage, AssetMaintenance, AssetWarranty,
  AssetDisposal, AssetBook, AssetRevaluation, AssetRepair, AssetInspection, AssetInsurance, AssetCheckInOut, DepreciationPreview,
  DepreciationRunResult, AssetImportRow, AssetImportPreview, AssetImportBatch,
} from './types';

/** Everything cached about assets: one asset's tabs, the register, the dashboard. */
function invalidateAssets(qc: ReturnType<typeof useQueryClient>) {
  qc.invalidateQueries({ queryKey: ['fixed-asset'] });
  qc.invalidateQueries({ queryKey: ['fixed-assets'] });
  qc.invalidateQueries({ queryKey: ['fixed-assets-dashboard'] });
}

// ---- Categories ----
export function useAssetCategories(params?: { page?: number; pageSize?: number }) {
  return useQuery({
    queryKey: ['asset-categories', params],
    queryFn: async () => (await api.get<PaginatedResult<AssetCategory>>('/asset-categories', { params })).data,
  });
}

export function useAllAssetCategories() {
  return useQuery({
    queryKey: ['asset-categories', 'all'],
    queryFn: async () => (await api.get<AssetCategory[]>('/asset-categories/all')).data,
  });
}

export function useCreateAssetCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: Partial<AssetCategory>) => (await api.post<AssetCategory>('/asset-categories', input)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['asset-categories'] }),
  });
}

export function useUpdateAssetCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, data }: { id: string; data: Partial<AssetCategory> }) =>
      (await api.patch<AssetCategory>(`/asset-categories/${id}`, data)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['asset-categories'] }),
  });
}

export function useDeleteAssetCategory() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/asset-categories/${id}`),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['asset-categories'] }),
  });
}

// ---- Assets ----
export function useAssets(params: Record<string, any>) {
  return useQuery({
    queryKey: ['fixed-assets', params],
    queryFn: async () => (await api.get<PaginatedResult<Asset>>('/fixed-assets', { params })).data,
  });
}

export function useAsset(id: string) {
  return useQuery({
    queryKey: ['fixed-asset', id],
    queryFn: async () => (await api.get<Asset & { category: AssetCategory | null; acquisition: AssetAcquisition | null; assignments: AssetAssignment[]; transfers: AssetTransfer[]; depreciations: AssetDepreciation[]; maintenanceLogs: AssetMaintenance[]; warranties: AssetWarranty[]; disposals: AssetDisposal[]; book: AssetBook }>(`/fixed-assets/${id}`)).data,
    enabled: !!id,
  });
}

export function useCreateAsset() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: Record<string, any>) => (await api.post<Asset>('/fixed-assets', input)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: ['fixed-assets'] }),
  });
}

export function useUpdateAsset() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, data }: { id: string; data: Record<string, any> }) =>
      (await api.patch<Asset>(`/fixed-assets/${id}`, data)).data,
    onSuccess: () => { qc.invalidateQueries({ queryKey: ['fixed-assets'] }); qc.invalidateQueries({ queryKey: ['fixed-asset'] }); },
  });
}

export function useDeleteAsset() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/fixed-assets/${id}`),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['fixed-assets'] }),
  });
}

export function useSearchAssets(q: string) {
  return useQuery({
    queryKey: ['fixed-assets', 'search', q],
    queryFn: async () => (await api.get<Asset[]>('/fixed-assets/search', { params: { q } })).data,
    enabled: q.length > 1,
  });
}

export function useAssetDashboard() {
  return useQuery({
    queryKey: ['fixed-assets', 'dashboard'],
    queryFn: async () => (await api.get<any>('/fixed-assets/dashboard')).data,
  });
}

// ---- Dashboard ----
export function useAssetDashboardSummary() {
  return useQuery({
    queryKey: ['fixed-assets-dashboard', 'summary'],
    queryFn: async () => (await api.get<any>('/fixed-assets-dashboard/summary')).data,
  });
}

export function useAssetDashboardUpcoming() {
  return useQuery({
    queryKey: ['fixed-assets-dashboard', 'upcoming'],
    queryFn: async () => (await api.get<any>('/fixed-assets-dashboard/upcoming')).data,
  });
}

export function useAssetReports(type: string) {
  return useQuery({
    queryKey: ['fixed-assets-dashboard', 'reports', type],
    queryFn: async () => (await api.get<any>(`/fixed-assets-dashboard/reports/${type}`)).data,
  });
}

// ---- Acquisition ----
export function useAssetAcquisition(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'acquisition'],
    queryFn: async () => (await api.get<AssetAcquisition>(`/fixed-assets/${assetId}/acquisition`)).data,
    enabled: !!assetId,
  });
}

/** Capitalises the asset (Dr cost / Cr clearing) unless `costAlreadyPosted`: a money route, one key per attempt. */
export function useUpsertAcquisition() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      idempotentPost(`/fixed-assets/${assetId}/acquisition`, data),
    onSuccess: () => invalidateAssets(qc),
  });
}

// ---- Assignments ----
export function useAssetAssignments(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'assignments'],
    queryFn: async () => (await api.get<AssetAssignment[]>(`/fixed-assets/${assetId}/assignments`)).data,
    enabled: !!assetId,
  });
}

export function useCreateAssignment() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      (await api.post(`/fixed-assets/${assetId}/assignments`, data)).data,
    onSuccess: (_, { assetId }) => qc.invalidateQueries({ queryKey: ['fixed-asset', assetId] }),
  });
}

// ---- Transfers ----
export function useAssetTransfers(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'transfers'],
    queryFn: async () => (await api.get<AssetTransfer[]>(`/fixed-assets/${assetId}/transfers`)).data,
    enabled: !!assetId,
  });
}

export function useCreateTransfer() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      (await api.post(`/fixed-assets/${assetId}/transfers`, data)).data,
    onSuccess: (_, { assetId }) => qc.invalidateQueries({ queryKey: ['fixed-asset', assetId] }),
  });
}

// ---- Depreciation ----
export function useAssetDepreciation(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'depreciation'],
    queryFn: async () => (await api.get<AssetDepreciation[]>(`/fixed-assets/${assetId}/depreciation`)).data,
    enabled: !!assetId,
  });
}

/** Units used per month (units-of-production depreciation). */
export function useAssetUsage(assetId: string, enabled = true) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'usage'],
    queryFn: async () => (await api.get<AssetUsage[]>(`/fixed-assets/${assetId}/depreciation/usage`)).data,
    enabled: !!assetId && enabled,
  });
}

export function useRecordAssetUsage() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: { period: string; units: number; notes?: string } }) =>
      (await api.post<AssetUsage>(`/fixed-assets/${assetId}/depreciation/usage`, data)).data,
    onSuccess: (_, { assetId }) => qc.invalidateQueries({ queryKey: ['fixed-asset', assetId, 'usage'] }),
  });
}

/** ADR-S103: what a run through `period` (YYYY-MM) would charge, month by month; writes nothing. */
export function usePreviewDepreciation() {
  return useMutation({
    mutationFn: async (data: { period: string; assetId?: string }) =>
      (await api.post<DepreciationPreview>('/fixed-assets/depreciation/preview', data)).data,
  });
}

/** ADR-S103: depreciates every capitalised asset (or one) through `period`; `postEntries` posts the ended months. */
export function useRunDepreciation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (data: { period: string; postEntries?: boolean; assetId?: string }) =>
      idempotentPost<DepreciationRunResult>('/fixed-assets/depreciation/run', data),
    onSuccess: () => invalidateAssets(qc),
  });
}

/** Posts one draft month to the GL (months are posted in order). */
export function usePostDepreciation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, id }: { assetId: string; id: string }) =>
      idempotentPost<AssetDepreciation>(`/fixed-assets/${assetId}/depreciation/${id}/post`),
    onSuccess: () => invalidateAssets(qc),
  });
}

/** Reverses the latest posted month (its journal entry and ledger row); later drafts are dropped. */
export function useReverseDepreciation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, id }: { assetId: string; id: string }) =>
      idempotentPost(`/fixed-assets/${assetId}/depreciation/${id}/reverse`),
    onSuccess: () => invalidateAssets(qc),
  });
}

// ---- Maintenance ----
export function useAssetMaintenance(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'maintenance'],
    queryFn: async () => (await api.get<AssetMaintenance[]>(`/fixed-assets/${assetId}/maintenance`)).data,
    enabled: !!assetId,
  });
}

export function useCreateMaintenance() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      (await api.post(`/fixed-assets/${assetId}/maintenance`, data)).data,
    onSuccess: () => invalidateAssets(qc),
  });
}

/** Start, complete or cancel a maintenance job (the asset's status follows). */
export function useUpdateMaintenance() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, id, data }: { assetId: string; id: string; data: Record<string, any> }) =>
      (await api.patch(`/fixed-assets/${assetId}/maintenance/${id}`, data)).data,
    onSuccess: () => invalidateAssets(qc),
  });
}

// ---- Warranty ----
export function useAssetWarranties(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'warranties'],
    queryFn: async () => (await api.get<AssetWarranty[]>(`/fixed-assets/${assetId}/warranties`)).data,
    enabled: !!assetId,
  });
}

export function useCreateWarranty() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      (await api.post(`/fixed-assets/${assetId}/warranties`, data)).data,
    onSuccess: (_, { assetId }) => qc.invalidateQueries({ queryKey: ['fixed-asset', assetId] }),
  });
}

// ---- Disposal ----
export function useAssetDisposal(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'disposal'],
    queryFn: async () => (await api.get<AssetDisposal>(`/fixed-assets/${assetId}/disposal`)).data,
    enabled: !!assetId,
  });
}

/** Derecognises the asset (D3: proceeds to a bank / cash account, or a draft invoice to the buyer). */
export function useCreateDisposal() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: Record<string, any> }) =>
      idempotentPost<AssetDisposal>(`/fixed-assets/${assetId}/disposal`, data),
    onSuccess: () => invalidateAssets(qc),
  });
}

/** Undoes the disposal: reverses its journal entry, cancels its draft invoice and puts the asset back. */
export function useReverseDisposal() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId }: { assetId: string }) => idempotentPost(`/fixed-assets/${assetId}/disposal/reverse`),
    onSuccess: () => invalidateAssets(qc),
  });
}

// ---- Revaluation (D4: elimination method) ----
export function useAssetRevaluations(assetId: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, 'revaluations'],
    queryFn: async () => (await api.get<AssetRevaluation[]>(`/fixed-assets/${assetId}/revaluations`)).data,
    enabled: !!assetId,
  });
}

export function useCreateRevaluation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, data }: { assetId: string; data: { newValue: number; revaluationDate?: string; reason?: string; notes?: string } }) =>
      idempotentPost<AssetRevaluation>(`/fixed-assets/${assetId}/revaluations`, data),
    onSuccess: () => invalidateAssets(qc),
  });
}

export function useReverseRevaluation() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, id }: { assetId: string; id: string }) =>
      idempotentPost(`/fixed-assets/${assetId}/revaluations/${id}/reverse`),
    onSuccess: () => invalidateAssets(qc),
  });
}

// ---- Operational records: repairs, inspections, insurance, check-out ----
function useRecords<T>(assetId: string, path: string) {
  return useQuery({
    queryKey: ['fixed-asset', assetId, path],
    queryFn: async () => (await api.get<T[]>(`/fixed-assets/${assetId}/${path}`)).data,
    enabled: !!assetId,
  });
}

function useRecordWrite(method: 'post' | 'patch') {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ assetId, path, data }: { assetId: string; path: string; data?: Record<string, any> }) =>
      (await api.request({ method, url: `/fixed-assets/${assetId}/${path}`, data: data ?? {} })).data,
    onSuccess: () => invalidateAssets(qc),
  });
}

export const useAssetRepairs = (assetId: string) => useRecords<AssetRepair>(assetId, 'repairs');
export const useAssetInspections = (assetId: string) => useRecords<AssetInspection>(assetId, 'inspections');
export const useAssetInsurance = (assetId: string) => useRecords<AssetInsurance>(assetId, 'insurance');
export const useAssetCheckInOuts = (assetId: string) => useRecords<AssetCheckInOut>(assetId, 'checkinout');
/** `POST /fixed-assets/:assetId/<path>` (repairs, inspections, insurance, checkinout). */
export const useCreateAssetRecord = () => useRecordWrite('post');
/** `PATCH /fixed-assets/:assetId/<path>` (repairs/:id, insurance/:id, checkinout/:id/checkin, assignments/:id/return). */
export const useUpdateAssetRecord = () => useRecordWrite('patch');

// ---- Go-live import (opening balances) ----
export interface AssetImportInput {
  openingDate: string;
  depreciatedThrough?: string;
  costAlreadyPosted?: boolean;
  rows: AssetImportRow[];
}

export function usePreviewAssetImport() {
  return useMutation({
    mutationFn: async (data: AssetImportInput) => (await api.post<AssetImportPreview>('/fixed-assets/import/preview', data)).data,
  });
}

export function useImportAssets() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (data: AssetImportInput & { previewToken: string; approve: boolean }) =>
      idempotentPost('/fixed-assets/import', data),
    onSuccess: () => { invalidateAssets(qc); qc.invalidateQueries({ queryKey: ['fixed-assets-import'] }); },
  });
}

export function useAssetImports() {
  return useQuery({
    queryKey: ['fixed-assets-import', 'batches'],
    queryFn: async () => (await api.get<AssetImportBatch[]>('/fixed-assets/import/batches')).data,
  });
}

export function useReverseAssetImport() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => idempotentPost(`/fixed-assets/import/batches/${encodeURIComponent(id)}/reverse`),
    onSuccess: () => { invalidateAssets(qc); qc.invalidateQueries({ queryKey: ['fixed-assets-import'] }); },
  });
}


