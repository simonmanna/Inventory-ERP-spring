import { memo, useMemo, useState } from 'react';
import { PERMISSIONS } from '@erp/shared';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SearchableSelect, type SearchableSelectOption } from '@/components/ui/searchable-select';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import type { QbCheck, QbCheckedRow, QbDecision, QbTarget } from '@/features/quickbooks/api';
import type { QbKind, QbRow } from '@/features/quickbooks/iif';
import { tx } from '@/lib/i18n/tx';

const PAGE = 50;

export const KIND_LABEL: Record<QbKind, string> = {
  account: tx('Accounts'), customer: tx('Customers'), vendor: tx('Suppliers'), item: tx('Items'),
};

/** What a user needs besides the page's own permission to import a list. */
export const KIND_PERMISSION: Record<QbKind, string> = {
  account: PERMISSIONS.account.create, customer: PERMISSIONS.partner.create, vendor: PERMISSIONS.partner.create, item: PERMISSIONS.product.create,
};

const TYPE_LABEL: Record<string, string> = {
  BANK: tx('Bank'), AR: tx('Accounts receivable'), OCASSET: tx('Other current asset'), FIXASSET: tx('Fixed asset'), OASSET: tx('Other asset'),
  AP: tx('Accounts payable'), CCARD: tx('Credit card'), OCLIAB: tx('Other current liability'), LTLIAB: tx('Long-term liability'),
  EQUITY: tx('Equity'), INC: tx('Income'), COGS: tx('Cost of goods sold'), EXP: tx('Expense'), EXINC: tx('Other income'), EXEXP: tx('Other expense'),
  NONPOSTING: tx('Non-posting'), INVENTORY: tx('Inventory part'), PART: tx('Non-inventory part'), SERV: tx('Service'), OTHC: tx('Other charge'),
  ASSEMBLY: tx('Assembly'), GRP: tx('Group'), DISC: tx('Discount'), SUBT: tx('Subtotal'), STAX: tx('Sales tax group'), COMPTAX: tx('Sales tax item'), PMT: tx('Payment'),
};

type Decisions = Record<string, QbDecision | null>;

interface Props {
  kind: QbKind;
  source: Map<string, QbRow>;
  check: QbCheck;
  decisions: Decisions;
  questions: Map<string, string>;
  disabled: boolean;
  onDecide: (name: string, decision: QbDecision) => void;
}

function details(kind: QbKind, row: QbRow | undefined): string {
  if (!row) return '';
  if (kind === 'account') return [row.number, row.description].filter(Boolean).join(' · ');
  if (kind === 'item') return [row.description, row.price && `${tx('Price')} ${row.price}`, row.cost && `${tx('Cost')} ${row.cost}`].filter(Boolean).join(' · ');
  return [row.phone, row.email, row.contact].filter(Boolean).join(' · ');
}

const label = (t: QbTarget) => `${t.code} ${t.name}`;

/** One list of the file, with the decision for each row. */
export function QuickbooksListTable({ kind, source, check, decisions, questions, disabled, onDecide }: Props) {
  const [search, setSearch] = useState('');
  const [only, setOnly] = useState<'all' | 'questions' | 'notes' | 'new'>('all');
  const [page, setPage] = useState(0);

  const shown = useMemo(() => {
    const q = search.trim().toLowerCase();
    return check.rows.filter((r) => (!q || r.name.toLowerCase().includes(q))
      && (only === 'all' || (only === 'questions' ? questions.has(r.name) : only === 'notes' ? r.notes.length > 0 : r.status === 'new')));
  }, [check.rows, search, only, questions]);
  const pages = Math.max(1, Math.ceil(shown.length / PAGE));
  const at = Math.min(page, pages - 1);

  // the accounts a row may be matched to: assets to assets, and receivables only to receivables
  const options = useMemo(() => {
    const out: Record<string, SearchableSelectOption[]> = {};
    for (const t of check.targets) {
      const control = t.categoryKey === 'receivable' || t.categoryKey === 'payable';
      const group = control ? t.categoryKey! : t.classification ?? '';
      (out[group] ??= []).push({ value: t.id, label: t.name, code: t.code });
    }
    return out;
  }, [check.targets]);

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap gap-2">
        <Input className="w-full sm:w-64" value={search} placeholder={tx('Search by name')} aria-label={tx('Search by name')}
          onChange={(e) => { setSearch(e.target.value); setPage(0); }} />
        <Select value={only} onValueChange={(v) => { setOnly(v as typeof only); setPage(0); }}>
          <SelectTrigger className="w-full sm:w-52" aria-label={tx('Show')}><SelectValue /></SelectTrigger>
          <SelectContent>
            <SelectItem value="all">{tx('All rows')}</SelectItem>
            <SelectItem value="questions">{tx('Needs a decision')}</SelectItem>
            <SelectItem value="new">{tx('Not imported yet')}</SelectItem>
            <SelectItem value="notes">{tx('With a note')}</SelectItem>
          </SelectContent>
        </Select>
      </div>
      <div className="overflow-x-auto rounded-md border">
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>{tx('In QuickBooks')}</TableHead>
              <TableHead className="min-w-[26rem]">{tx('In this system')}</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {shown.slice(at * PAGE, (at + 1) * PAGE).map((r) => (
              <Row key={r.name} kind={kind} row={r} source={source.get(r.name)} decision={decisions[r.name] ?? null}
                question={questions.get(r.name)} disabled={disabled} categories={check.categories}
                options={options[r.categoryKey === 'receivable' || r.categoryKey === 'payable' ? r.categoryKey : r.classification ?? ''] ?? NONE}
                onDecide={onDecide} />
            ))}
            {shown.length === 0 && (
              <TableRow><TableCell colSpan={2} className="py-8 text-center text-muted-foreground">{tx('No rows')}</TableCell></TableRow>
            )}
          </TableBody>
        </Table>
      </div>
      {pages > 1 && (
        <div className="flex items-center justify-end gap-2 text-sm">
          <span className="text-muted-foreground">{tx('Page')} {at + 1} / {pages}</span>
          <Button variant="outline" size="sm" disabled={at === 0} onClick={() => setPage(at - 1)}>{tx('Previous')}</Button>
          <Button variant="outline" size="sm" disabled={at >= pages - 1} onClick={() => setPage(at + 1)}>{tx('Next')}</Button>
        </div>
      )}
    </div>
  );
}

const NONE: SearchableSelectOption[] = [];

interface RowProps {
  kind: QbKind; row: QbCheckedRow; source?: QbRow; decision: QbDecision | null; question?: string; disabled: boolean;
  categories: QbCheck['categories']; options: SearchableSelectOption[]; onDecide: Props['onDecide'];
}

const Row = memo(function Row({ kind, row, source, decision, question, disabled, categories, options, onDecide }: RowProps) {
  const type = source?.type?.toUpperCase();
  const info = details(kind, source);
  return (
    <TableRow>
      <TableCell className="align-top">
        <div className="font-medium">{row.name}</div>
        <div className="text-xs text-muted-foreground">{[type && (TYPE_LABEL[type] ?? type), info].filter(Boolean).join(' · ')}</div>
        {source?.inactive && <Badge variant="outline" className="mt-1">{tx('Inactive')}</Badge>}
      </TableCell>
      <TableCell className="align-top">
        {row.status === 'linked' && <Badge variant="outline" className="bg-emerald-100 text-emerald-800">{tx('Already imported')}</Badge>}
        {row.status === 'job' && <span className="text-sm text-muted-foreground">{tx('Job: becomes part of its customer')}</span>}
        {row.status === 'blocked' && <Badge variant="outline" className="bg-slate-100 text-slate-700">{tx('Not imported')}</Badge>}
        {row.status === 'new' && (
          <div className="flex flex-wrap items-center gap-2">
            <Select value={decision?.action ?? ''} disabled={disabled} onValueChange={(v) => {
              if (v === 'create') onDecide(row.name, { action: 'create', code: row.code ?? undefined, categoryKey: row.categoryKey });
              else if (v === 'match') onDecide(row.name, { action: 'match', targetId: row.suggestion?.id });
              else onDecide(row.name, { action: 'skip' });
            }}>
              <SelectTrigger className="w-40" aria-label={`${tx('Decision for')} ${row.name}`}><SelectValue placeholder={tx('Choose')} /></SelectTrigger>
              <SelectContent>
                {!row.mustMatch && <SelectItem value="create">{tx('Create new')}</SelectItem>}
                {(kind === 'account' || row.suggestion) && <SelectItem value="match">{tx('Use existing')}</SelectItem>}
                <SelectItem value="skip">{tx('Leave out')}</SelectItem>
              </SelectContent>
            </Select>
            {decision?.action === 'match' && (kind === 'account'
              ? <SearchableSelect className="w-64" value={decision.targetId ?? ''} options={options} disabled={disabled}
                  placeholder={tx('Choose an account')} onValueChange={(v) => onDecide(row.name, { action: 'match', targetId: v })} />
              : row.suggestion && <span className="text-sm">{label(row.suggestion)}</span>)}
            {decision?.action === 'create' && kind === 'account' && (
              <>
                <Input className="w-28" value={decision.code ?? ''} disabled={disabled} placeholder={tx('Automatic')} maxLength={50}
                  aria-label={`${tx('Account number of')} ${row.name}`}
                  onChange={(e) => onDecide(row.name, { ...decision, code: e.target.value })} />
                <Select value={decision.categoryKey ?? ''} disabled={disabled} onValueChange={(v) => onDecide(row.name, { ...decision, categoryKey: v })}>
                  <SelectTrigger className="w-52" aria-label={`${tx('Category of')} ${row.name}`}><SelectValue /></SelectTrigger>
                  <SelectContent>
                    {categories.filter((c) => c.classification === row.classification && c.key !== 'receivable' && c.key !== 'payable')
                      .map((c) => <SelectItem key={c.key} value={c.key}>{tx(c.name)}</SelectItem>)}
                  </SelectContent>
                </Select>
              </>
            )}
          </div>
        )}
        {question && <p className="mt-1 text-xs text-destructive">{tx(question)}</p>}
        {row.notes.map((n) => <p key={n} className="mt-1 text-xs text-amber-700">{n}</p>)}
      </TableCell>
    </TableRow>
  );
});
