import { api } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import type { CrmLookups, Opportunity } from '@/features/crm/suite-api';
import { localDay, localDayOf } from '@/lib/dates';

/**
 * Download rows as a CSV file. A cell typed by a user that starts with = + - @ would run as a formula in a
 * spreadsheet, so it is prefixed with an apostrophe (numbers stay numbers).
 */
export function downloadCsv(filename: string, lines: Array<Array<string | number | null | undefined>>) {
  const cell = (c: string) => (/^[=+\-@\t\r]/.test(c) && Number.isNaN(Number(c)) ? `'${c}` : c);
  const csv = lines.map((l) => l.map((c) => `"${cell(String(c ?? '')).replace(/"/g, '""')}"`).join(',')).join('\n');
  const url = URL.createObjectURL(new Blob(['﻿' + csv], { type: 'text/csv;charset=utf-8' }));
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}

const MAX_ROWS = 5000;

/** Every lead or opportunity matching the current filters (all pages, up to 5,000), as a CSV download. */
export async function exportDeals(path: '/crm/leads' | '/crm/opportunities', filters: Record<string, string | number | undefined>, lk: CrmLookups | undefined) {
  const rows: Opportunity[] = [];
  for (let page = 1; rows.length < MAX_ROWS; page++) {
    const params = Object.fromEntries(Object.entries({ ...filters, page, pageSize: 200 }).filter(([, v]) => v !== undefined && String(v) !== ''));
    const res = (await api.get<{ data: Opportunity[]; meta: { totalPages: number } }>(path, { params })).data;
    rows.push(...res.data);
    if (page >= res.meta.totalPages || res.data.length === 0) break;
  }
  const name = (list: Array<{ id: string; name: string }> | undefined, id: string | null) => (id ? list?.find((x) => x.id === id)?.name ?? '' : '');
  const lead = path === '/crm/leads';
  const head = [tx('Name'), tx('Customer'), tx('Company'), tx('Contact'), tx('Email'), tx('Phone'), tx('City'), tx('Country'),
    tx('Stage'), tx('Status'), tx('Amount'), tx('Currency'), tx('Probability %'), tx('Expected close'), tx('Salesperson'),
    tx('Team'), tx('Source'), tx('Campaign'), tx('Tags'), tx('Priority'), tx('Created')];
  const body = rows.slice(0, MAX_ROWS).map((d) => [d.name, d.partnerName, d.companyName, d.contactName, d.email, d.phone, d.city, d.country,
    d.stageName, d.status, d.amount, d.currencyCode, d.probability, d.expectedClose?.slice(0, 10), d.ownerName,
    name(lk?.teams, d.teamId), name(lk?.sources, d.sourceId), name(lk?.campaigns, d.campaignId ?? null), d.tagIds.map((t) => name(lk?.tags, t)).filter(Boolean).join('; '),
    d.priority, localDayOf(d.createdAt)]);
  downloadCsv(`crm-${lead ? 'leads' : 'opportunities'}-${localDay()}.csv`, [head, ...body]);
  return rows.length;
}

/** RFC 4180-style CSV parse (quotes, escaped quotes, newlines in quotes); comma or semicolon, picked from line 1. */
export function parseCsv(text: string): string[][] {
  const src = text.replace(/^﻿/, '');
  const firstLine = src.split(/\r?\n/, 1)[0] ?? '';
  const sep = (firstLine.match(/;/g)?.length ?? 0) > (firstLine.match(/,/g)?.length ?? 0) ? ';' : ',';
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = '';
  let quoted = false;
  for (let i = 0; i < src.length; i++) {
    const c = src[i];
    if (quoted) {
      if (c === '"' && src[i + 1] === '"') { cell += '"'; i++; }
      else if (c === '"') quoted = false;
      else cell += c;
    } else if (c === '"') quoted = true;
    else if (c === sep) { row.push(cell); cell = ''; }
    else if (c === '\n' || c === '\r') {
      if (c === '\r' && src[i + 1] === '\n') i++;
      row.push(cell); cell = '';
      if (row.some((x) => x.trim() !== '')) rows.push(row);
      row = [];
    } else cell += c;
  }
  row.push(cell);
  if (row.some((x) => x.trim() !== '')) rows.push(row);
  return rows;
}
