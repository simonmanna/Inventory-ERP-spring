/**
 * IIP E5 — printable count sheet: the lines of a count session with an empty "Counted" column to fill in by hand. A
 * blind count shows no system quantity (the API hides it from counters). Print from the browser (Ctrl+P / Save as PDF).
 */
import { useEffect } from 'react';
import { useParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { Printer } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';

interface SheetLine {
  id: string; productName: string; parentProductName?: string | null; unit?: string | null;
  batchNumber?: string | null; systemQty: string | null; countedQty: string | null;
}
interface SheetSession {
  id: string; countCode: string; name?: string | null; countType: string; status: string; createdAt?: string;
  location?: { code?: string; name?: string } | null; lines: SheetLine[];
}

export default function CountSheetPrintPage() {
  const { id } = useParams<{ id: string }>();
  const q = useQuery({
    queryKey: ['inventory-count-sheet', id],
    enabled: !!id,
    queryFn: async () => (await api.get<SheetSession>(`/inventory/counts/${id}`)).data,
  });
  const s = q.data;
  const blind = !!s && s.lines.every((l) => l.systemQty === null);
  useEffect(() => {
    document.title = s ? `${tx('Count sheet')} ${s.countCode}` : tx('Count sheet');
  }, [s]);
  if (q.isLoading) return <p className="p-6 text-sm text-muted-foreground">{tx('Loading…')}</p>;
  if (q.isError || !s) return <p role="alert" className="p-6 text-sm text-destructive">{apiErrorMessage(q.error, tx('Could not load the count'))}</p>;
  const lines = [...s.lines].sort((a, b) => a.productName.localeCompare(b.productName));
  return (
    <div className="mx-auto max-w-4xl bg-white p-6 text-black print:p-0">
      <div className="mb-4 flex items-start justify-between gap-4">
        <div>
          <h1 className="text-xl font-bold">{tx('Count sheet')} {s.countCode}</h1>
          <p className="text-sm">{s.name ?? ''}</p>
          <p className="text-sm">{tx('Location')}: {s.location?.name ?? '—'} · {tx('Type')}: {s.countType}{blind ? ` · ${tx('blind count')}` : ''}</p>
          {s.createdAt && <p className="text-xs">{tx('Started')} {dateTime(s.createdAt)}</p>}
        </div>
        <Button className="print:hidden" onClick={() => window.print()}><Printer className="mr-2 h-4 w-4" />{tx('Print')}</Button>
      </div>
      <table className="w-full border-collapse text-sm">
        <thead>
          <tr className="border-b-2 border-black">
            <th className="w-8 py-1 text-left">#</th>
            <th className="py-1 text-left">{tx('Product')}</th>
            <th className="py-1 text-left">{tx('Lot')}</th>
            <th className="py-1 text-left">{tx('Unit')}</th>
            {!blind && <th className="py-1 text-right">{tx('System')}</th>}
            <th className="w-28 py-1 text-right">{tx('Counted')}</th>
            <th className="w-40 py-1 text-left">{tx('Notes')}</th>
          </tr>
        </thead>
        <tbody>
          {lines.map((l, i) => (
            <tr key={l.id} className="border-b border-gray-400 break-inside-avoid">
              <td className="py-2">{i + 1}</td>
              <td className="py-2">{l.productName}</td>
              <td className="py-2 font-mono">{l.batchNumber ?? ''}</td>
              <td className="py-2">{l.unit ?? ''}</td>
              {!blind && <td className="py-2 text-right">{l.systemQty === null ? '' : Number(l.systemQty)}</td>}
              <td className="py-2 text-right">{l.countedQty === null ? '' : Number(l.countedQty)}</td>
              <td className="py-2" />
            </tr>
          ))}
        </tbody>
      </table>
      <div className="mt-8 grid grid-cols-2 gap-8 text-sm">
        <p className="border-t border-black pt-1">{tx('Counted by (name, signature)')}</p>
        <p className="border-t border-black pt-1">{tx('Checked by (name, signature)')}</p>
      </div>
    </div>
  );
}
