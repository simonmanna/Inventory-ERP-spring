/** Site measurements (ADR-S111): jobs, their versions, and the quotations made from them. */
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import type { Paged, Quotation } from '@/features/crm/suite-api';
import type { EditGroup, PiecesSource, RowWarning, RunSide, SheetTotals, SheetUnit } from './measurement-math';

export interface MeasureRow {
  id?: string;
  sideA: number;
  sideB: number;
  pieces: number;
  piecesSource: PiecesSource;
  runSide: RunSide | null;
  label: string | null;
  originalText?: string | null;
  warnings?: RowWarning[];
  acknowledgedAt?: string | null;
  sourceRowId?: string | null;
  measuredByName?: string | null;
}
export interface MeasureGroup { id?: string; name: string; rows: MeasureRow[]; totals: SheetTotals }
/** A row sales asked about, as it was then. */
export interface AskedRow { group: string; row: number; sideA: number; sideB: number; pieces: number; label: string | null }
export interface MeasureVersion {
  id: string; versionNo: number; status: 'draft' | 'submitted'; unit: SheetUnit; originalText: string | null;
  correctionReason: string | null; askedById: string | null; askedByName: string | null; askedRows: AskedRow[]; answer: string | null; submittedAt: string | null; createdAt: string; groups: MeasureGroup[]; totals: SheetTotals;
}
export interface MeasureQuotation { id: string; number: string; status: string; alternativeName: string | null; versionNo: number; live?: boolean }
/** Millimetres, or that the person on site did not know; null when nobody was asked. */
export type Thickness = '20' | '30' | 'unsure';
export const thicknessText = (t: Thickness | null) => (t === null ? '' : t === 'unsure' ? tx('Not sure') : `${t} mm`);
/** The one variant that names this thickness ("20 mm", "Polished / 20mm"), or null when none or several do. */
export function variantOfThickness(variants: Array<{ id: string; name: string }>, t: Thickness | null): string | null {
  if (t === null || t === 'unsure') return null;
  const fits = variants.filter((v) => new RegExp(`(^|[^\\d.,])${t}\\s*mm(?![a-z])`, 'i').test(v.name));
  return fits.length === 1 ? fits[0].id : null;
}
export interface MeasureSheet {
  id: string; number: string; status: 'draft' | 'submitted' | 'cancelled'; revision: number;
  partnerId: string | null; partnerName: string | null; prospectName: string | null; prospectPhone: string | null;
  siteId: string | null; siteName: string | null; siteText: string | null; dealId: string | null; stone: string | null;
  /** The product behind `stone` when it was chosen from the list on site. */
  stoneProductId: string | null; thickness: Thickness | null;
  instructions: string | null; notes: string | null; plannedDate: string | null; cancelReason: string | null;
  createdById: string; createdByName: string | null; technicianId: string | null; technicianName: string | null;
  salespersonId: string | null; salespersonName: string | null; versionNo: number; rowCount: number; pieces: number;
  quoted: boolean; createdAt: string; submittedAt: string | null;
  /** Sales asked something and the technician has not answered yet. */
  sentBack: boolean; firstSubmittedAt: string | null; firstQuotedAt: string | null;
  version?: MeasureVersion;
  photos?: Array<{ id: string; versionId: string; caption: string | null; url: string }>;
  /** Only for sales. */
  quotations?: MeasureQuotation[];
}
export interface ParsedText {
  unit: SheetUnit; unitGuessed: boolean; customerName: string | null; customerPhone: string | null; groups: MeasureGroup[];
  unread: Array<{ line: number; text: string; reason: string }>;
}
export interface Person { id: string; name: string }

export const WARNING_LABEL: Record<RowWarning, string> = {
  unusual_width: tx('Width unlike the other rows'), very_long: tx('Longer than 3.5 m'), very_narrow: tx('Narrower than 5 cm'),
  repeated: tx('Same as a row above'),
};

/** What a list or header shows: draft and submitted say more with the people and quotations beside them. */
export function sheetStage(s: MeasureSheet): { label: string; tone: 'neutral' | 'info' | 'success' | 'warning' | 'danger' } {
  if (s.status === 'cancelled') return { label: tx('Cancelled'), tone: 'neutral' };
  if (s.status === 'submitted') return s.quoted ? { label: tx('Quoted'), tone: 'success' } : { label: tx('To quote'), tone: 'info' };
  if (s.sentBack) return { label: tx('Sent back'), tone: 'warning' };
  if (s.versionNo > 1) return { label: tx('Being corrected'), tone: 'warning' };
  if (!s.technicianId) return { label: tx('Unassigned'), tone: 'danger' };
  return s.rowCount > 0 ? { label: tx('Measuring'), tone: 'warning' } : { label: tx('To measure'), tone: 'warning' };
}

/** From the first time it was submitted to its first quotation; still counting while there is none. */
export function quoteTime(s: MeasureSheet, now = Date.now()): { text: string; waiting: boolean } | null {
  if (!s.firstSubmittedAt || (s.status === 'cancelled' && !s.firstQuotedAt)) return null;
  const minutes = Math.max(0, Math.floor(((s.firstQuotedAt ? Date.parse(s.firstQuotedAt) : now) - Date.parse(s.firstSubmittedAt)) / 60_000));
  const text = minutes < 60 ? tx('{{n}} min', { n: minutes }) : minutes < 48 * 60 ? tx('{{n}} h', { n: Math.floor(minutes / 60) }) : tx('{{n}} days', { n: Math.floor(minutes / 1440) });
  return { text, waiting: !s.firstQuotedAt };
}

let next = 0;
export const newKey = () => `k${(next += 1)}`;

export function toEdit(groups: MeasureGroup[]): EditGroup[] {
  return groups.map((g) => ({
    key: newKey(), id: g.id, name: g.name,
    rows: g.rows.map((r) => ({
      key: newKey(), id: r.id, sideA: String(r.sideA), sideB: String(r.sideB), pieces: String(r.pieces), piecesSource: r.piecesSource,
      runSide: r.runSide ?? null, label: r.label ?? '', originalText: r.originalText ?? null, acknowledged: false,
      acknowledgedAt: r.acknowledgedAt ?? null, sourceRowId: r.sourceRowId ?? null,
    })),
  }));
}

const clean = (p: Record<string, unknown>) => Object.fromEntries(Object.entries(p).filter(([, v]) => v !== undefined && v !== null && v !== ''));
const post = <T>(path: string, body: unknown, headers?: Record<string, string>) =>
  api.post<T>(`/sales/measurements${path}`, body, headers ? { headers } : undefined).then((r) => r.data);

export const measurementApi = {
  create: (body: Record<string, unknown>) => post<MeasureSheet>('', body),
  update: (id: string, body: Record<string, unknown>) => api.put<MeasureSheet>(`/sales/measurements/${id}`, body).then((r) => r.data),
  parse: (text: string, unit?: SheetUnit) => post<ParsedText>('/parse', { text, ...(unit ? { unit } : {}) }),
  act: (id: string, action: 'assign' | 'customer' | 'submit' | 'correct' | 'send-back' | 'discard-correction' | 'cancel', body: Record<string, unknown>) =>
    post<MeasureSheet>(`/${id}/${action}`, body),
  skirting: (id: string, rowIds: string[], width: number) => post<{ unit: SheetUnit; groups: MeasureGroup[] }>(`/${id}/skirting-preview`, { rowIds, width }),
  quote: (id: string, body: Record<string, unknown>, key: string) => post<Quotation>(`/${id}/quotation`, body, { 'Idempotency-Key': key }),
  addPhoto: (id: string, file: File) => {
    const form = new FormData();
    form.append('file', file);
    return api.post<MeasureSheet>(`/sales/measurements/${id}/photos`, form).then((r) => r.data);
  },
  removePhoto: (id: string, photoId: string) => api.delete<MeasureSheet>(`/sales/measurements/${id}/photos/${photoId}`).then((r) => r.data),
};

export function useMeasurements(params: Record<string, string | number | undefined>) {
  return useQuery({
    queryKey: ['measurements', 'list', params],
    queryFn: async () => (await api.get<Paged<MeasureSheet>>('/sales/measurements', { params: clean(params) })).data,
    placeholderData: keepPreviousData,
  });
}

export function useMeasurement(id: string | undefined) {
  return useQuery({
    queryKey: ['measurements', 'sheet', id],
    enabled: !!id,
    // An open sheet is being edited: it is loaded again after a save or on request, never under the user's hands.
    refetchOnWindowFocus: false,
    queryFn: async () => (await api.get<MeasureSheet>(`/sales/measurements/${id}`)).data,
  });
}

export function useMeasurementVersions(id: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['measurements', 'versions', id],
    enabled: !!id && enabled,
    queryFn: async () => (await api.get<MeasureVersion[]>(`/sales/measurements/${id}/versions`)).data,
  });
}

export function useCustomerMatches(id: string | undefined, enabled: boolean) {
  return useQuery({
    queryKey: ['measurements', 'matches', id],
    enabled: !!id && enabled,
    queryFn: async () => (await api.get<Array<{ id: string; code: string | null; name: string; phone: string | null }>>(`/sales/measurements/${id}/customer-matches`)).data,
  });
}

export function useMeasurementPeople(enabled: boolean) {
  return useQuery({
    queryKey: ['measurements', 'people'],
    enabled,
    staleTime: 60_000,
    queryFn: async () => (await api.get<{ technicians: Person[]; salespeople: Person[] }>('/sales/measurements/people')).data,
  });
}

/** A change to a sheet: its answer replaces the open sheet, and the lists load again. */
export function useSheetMutation<A>(fn: (arg: A) => Promise<MeasureSheet>) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: fn,
    onSuccess: (s) => {
      qc.setQueryData(['measurements', 'sheet', s.id], s);
      void qc.invalidateQueries({ queryKey: ['measurements', 'list'] });
      void qc.invalidateQueries({ queryKey: ['measurements', 'versions', s.id] });
    },
  });
}
