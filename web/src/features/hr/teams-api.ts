import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { api } from '@/lib/api';
import { useAuthStore } from '@/stores/auth.store';

/** Organisation teams and the attendance check list (ADR-S104, docs/spec/performance.md sections 3 and 7). */

export interface EmployeeName {
  id: string;
  employeeCode: string;
  name: string;
  department?: string | null;
}

export interface HrTeamRow {
  id: string;
  code: string;
  name: string;
  description: string | null;
  isActive: boolean;
  /** Set: the team follows this sales team and is changed on the Sales Teams screen. */
  salesTeamId: string | null;
  department: { id: string; name: string; inherited: boolean } | null;
  leader: EmployeeName | null;
  memberCount: number;
}

export interface HrTeamMember {
  id: string;
  employee: EmployeeName;
  startDate: string | null;
  endDate: string | null;
  current: boolean;
  leader: boolean;
}

export interface HrTeamDetail extends HrTeamRow {
  members: HrTeamMember[];
  /** Logins of the sales team without an employee record: they do not count. */
  withoutEmployee: string[];
}

export interface HrTeamForm {
  code?: string;
  name: string;
  description?: string;
  departmentId?: string;
  leaderId?: string;
  isActive: boolean;
}

export interface Paged<T> {
  data: T[];
  meta: { page: number; pageSize: number; total: number; totalPages: number };
}

const TEAMS = ['hr', 'teams'] as const;

export function useHrTeams(params: { search?: string; departmentId?: string; isActive?: boolean; page?: number; pageSize?: number } = {}) {
  return useQuery<Paged<HrTeamRow>>({
    queryKey: [...TEAMS, params],
    placeholderData: (previous) => previous,
    queryFn: async () => (await api.get<Paged<HrTeamRow>>('/hr/teams', { params })).data,
  });
}

export function useHrTeam(id: string | null) {
  return useQuery<HrTeamDetail>({
    queryKey: [...TEAMS, 'one', id],
    enabled: !!id,
    queryFn: async () => (await api.get<HrTeamDetail>(`/hr/teams/${id}`)).data,
  });
}

/** Every write answers with the whole team, so the open dialog shows the new state at once. */
function useTeamWrite<V>(send: (v: V) => Promise<HrTeamDetail>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: send,
    onSuccess: (team) => {
      qc.setQueryData([...TEAMS, 'one', team.id], team);
      return qc.invalidateQueries({ queryKey: TEAMS });
    },
  });
}

export const useSaveHrTeam = () =>
  useTeamWrite(async ({ id, form }: { id?: string; form: HrTeamForm }) =>
    (id ? await api.put<HrTeamDetail>(`/hr/teams/${id}`, form) : await api.post<HrTeamDetail>('/hr/teams', form)).data);

export const useAddHrTeamMembers = () =>
  useTeamWrite(async ({ id, employeeIds, startDate }: { id: string; employeeIds: string[]; startDate: string | null }) =>
    (await api.post<HrTeamDetail>(`/hr/teams/${id}/members`, { employeeIds, startDate })).data);

export const useChangeHrTeamMember = () =>
  useTeamWrite(async ({ id, memberId, startDate, endDate }: { id: string; memberId: string; startDate: string | null; endDate: string | null }) =>
    (await api.put<HrTeamDetail>(`/hr/teams/${id}/members/${memberId}`, { startDate, endDate })).data);

export const useRemoveHrTeamMember = () =>
  useTeamWrite(async ({ id, memberId }: { id: string; memberId: string }) =>
    (await api.delete<HrTeamDetail>(`/hr/teams/${id}/members/${memberId}`)).data);

export function useDeleteHrTeam() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => (await api.delete(`/hr/teams/${id}`)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: TEAMS }),
  });
}

/** Branches for a form; empty for people who may not read them. */
export function useBranchOptions() {
  const allowed = useAuthStore((s) => s.hasPermission(PERMISSIONS.branch.read));
  return useQuery<{ id: string; code: string; name: string }[]>({
    queryKey: ['header-options', 'branches'],
    enabled: allowed,
    staleTime: 5 * 60_000,
    queryFn: async () => (await api.get<{ data: { id: string; code: string; name: string }[] }>('/branches', { params: { pageSize: 200 } })).data.data,
  });
}

// ---- attendance as a performance figure ----

export interface AttendanceFigures {
  workingDays: number;
  leave: number;
  off: number;
  suspended: number;
  expected: number;
  present: number;
  absent: number;
  noRecord: number;
  leftOut: number;
  late: number;
  judged: number;
  notJudged: number;
  extra: number;
  leaveWithoutRequest: number;
  hasRecords: boolean;
  /** Percent; null means there is nothing to calculate from. */
  attendance: number | null;
  lateness: number | null;
}

export interface AttendanceRules {
  confirmed: boolean;
  noRecordIsAbsence: boolean;
  shiftsUsed: boolean;
  confirmedAt: string | null;
  confirmedBy: string | null;
}

export interface AttendanceCheck {
  from: string;
  to: string;
  /** The last completed day that counts; null while none is completed. */
  lastDay: string | null;
  rules: AttendanceRules & { applied: { noRecordIsAbsence: boolean; shiftsUsed: boolean } };
  data: (AttendanceFigures & { employee: EmployeeName })[];
  totals: AttendanceFigures;
  people: number;
  withoutRecords: number;
}

export type DayKind = 'present' | 'absent' | 'no_record' | 'left_out' | 'leave' | 'day_off' | 'holiday' | 'off' | 'suspended' | 'not_employed';

export interface AttendanceDays {
  employee: EmployeeName;
  from: string;
  to: string;
  lastDay: string | null;
  totals: AttendanceFigures;
  days: {
    date: string;
    kind: DayKind;
    late: boolean;
    judged: boolean;
    extra: boolean;
    leaveWithoutRequest: boolean;
    status: string | null;
  }[];
}

export interface AttendanceCheckQuery {
  from: string;
  to: string;
  departmentId?: string;
  teamId?: string;
  search?: string;
  noRecordIsAbsence?: boolean;
}

const CHECK = ['hr', 'attendance', 'performance'] as const;

export function useAttendanceCheck(params: AttendanceCheckQuery) {
  return useQuery<AttendanceCheck>({
    queryKey: [...CHECK, params],
    enabled: !!params.from && !!params.to,
    placeholderData: (previous) => previous,
    queryFn: async () => (await api.get<AttendanceCheck>('/hr/attendance/performance-summary', { params })).data,
  });
}

export function useAttendanceDays(employeeId: string | null, params: { from: string; to: string; noRecordIsAbsence?: boolean }) {
  return useQuery<AttendanceDays>({
    queryKey: [...CHECK, 'days', employeeId, params],
    enabled: !!employeeId,
    queryFn: async () => (await api.get<AttendanceDays>(`/hr/attendance/performance-summary/${employeeId}`, { params })).data,
  });
}

export function useConfirmAttendanceRules() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (rules: { noRecordIsAbsence: boolean; shiftsUsed: boolean }) =>
      (await api.put<AttendanceRules>('/hr/attendance/performance-rules', rules)).data,
    onSuccess: () => qc.invalidateQueries({ queryKey: CHECK }),
  });
}
