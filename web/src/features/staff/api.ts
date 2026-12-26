import { useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { api, ownPermissions } from '@/lib/api';
import { notify } from '@/lib/notify';
import type {
  CreateRoleInput,
  CreateUserInput,
  PermissionCatalog,
  ResetPasswordInput,
  Role,
  UpdateRoleInput,
  UpdateUserInput,
  UserList,
  UserSummary,
} from './types';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';

/** A role or a login changed: the list, what Performance setup says about who may do what, and the caller's own rights. */
async function accessChanged(qc: QueryClient, list: 'roles' | 'users') {
  qc.invalidateQueries({ queryKey: ['staff', list] });
  qc.invalidateQueries({ queryKey: ['performance'] });
  const own = await ownPermissions();
  if (own) useAuthStore.getState().setPermissions(own);
}

// ============================================================================
// Permission catalog
// ============================================================================

export function usePermissionCatalog() {
  return useQuery({
    queryKey: ['staff', 'permissions'],
    queryFn: async () => (await api.get<PermissionCatalog>('/auth/permissions')).data,
    staleTime: 5 * 60_000,
  });
}

// ============================================================================
// Roles
// ============================================================================

export function useRoles(enabled = true) {
  return useQuery({
    queryKey: ['staff', 'roles'],
    enabled,
    queryFn: async () => (await api.get<Role[]>('/roles')).data,
  });
}

export function useRole(id: string | undefined) {
  return useQuery({
    queryKey: ['staff', 'roles', id],
    enabled: !!id,
    queryFn: async () => (await api.get<Role>(`/roles/${id}`)).data,
  });
}

export function useCreateRole() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: CreateRoleInput) =>
      (await api.post<Role>('/roles', input)).data,
    onSuccess: () => {
      void accessChanged(qc, 'roles');
      notify.success(tx('Role created'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to create role'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateRole() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, input }: { id: string; input: UpdateRoleInput }) =>
      (await api.patch<Role>(`/roles/${id}`, input)).data,
    onSuccess: () => {
      void accessChanged(qc, 'roles');
      notify.success(tx('Role updated'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to update role'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteRole() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/roles/${id}`),
    onSuccess: () => {
      void accessChanged(qc, 'roles');
      notify.success(tx('Role deleted'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to delete role'), e?.response?.data?.message ?? e.message),
  });
}

// ============================================================================
// Users
// ============================================================================

export interface UserListParams {
  page: number;
  pageSize: number;
  search?: string;
  /** true: linked to an HR employee; false: logins HR has not adopted yet. */
  linked?: boolean;
}

export function useUsers(params: UserListParams) {
  return useQuery({
    queryKey: ['staff', 'users', params],
    queryFn: async () => (await api.get<UserList>('/users', { params })).data,
  });
}

export function useUser(id: string | undefined) {
  return useQuery({
    queryKey: ['staff', 'users', id],
    enabled: !!id,
    queryFn: async () => (await api.get<UserSummary>(`/users/${id}`)).data,
  });
}

export function useCreateUser() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (input: CreateUserInput) =>
      (await api.post<UserSummary>('/users', input)).data,
    onSuccess: () => {
      void accessChanged(qc, 'users');
      notify.success(tx('User created'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to create user'), e?.response?.data?.message ?? e.message),
  });
}

export function useUpdateUser() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, input }: { id: string; input: UpdateUserInput }) =>
      (await api.patch<UserSummary>(`/users/${id}`, input)).data,
    onSuccess: () => {
      void accessChanged(qc, 'users');
      notify.success(tx('User updated'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to update user'), e?.response?.data?.message ?? e.message),
  });
}

export function useDeleteUser() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => api.delete(`/users/${id}`),
    onSuccess: () => {
      void accessChanged(qc, 'users');
      notify.success(tx('User deleted'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to delete user'), e?.response?.data?.message ?? e.message),
  });
}

export function useResetUserPassword() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, input }: { id: string; input: ResetPasswordInput }) =>
      api.post(`/users/${id}/reset-password`, input),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['staff', 'users'] });
      notify.success(tx('Password reset — all sessions revoked'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to reset password'), e?.response?.data?.message ?? e.message),
  });
}

/** Manager sets or resets someone's POS PIN. Also refreshes HR's access view. */
export function useSetUserPin() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, pin }: { id: string; pin: string }) =>
      (await api.post<UserSummary>(`/users/${id}/pin`, { pin })).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['staff', 'users'] });
      qc.invalidateQueries({ queryKey: ['hr-access'] });
    },
  });
}

export function useClearUserPin() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete<UserSummary>(`/users/${id}/pin`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['staff', 'users'] });
      qc.invalidateQueries({ queryKey: ['hr-access'] });
    },
  });
}

export function useUnlockUser() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.post<UserSummary>(`/users/${id}/unlock`)).data,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['staff', 'users'] });
      notify.success(tx('Account unlocked'));
    },
    onError: (e: any) =>
      notify.error(tx('Failed to unlock account'), e?.response?.data?.message ?? e.message),
  });
}
