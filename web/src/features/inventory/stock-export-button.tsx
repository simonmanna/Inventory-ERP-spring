/** IIP E5 — a small "Export CSV" button; the export itself lives in stock-export.ts. */
import { useState } from 'react';
import { Download, Loader2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';

export function ExportCsvButton({ onExport, label }: { onExport: () => Promise<void> | void; label?: string }) {
  const [busy, setBusy] = useState(false);
  return (
    <Button variant="outline" size="sm" disabled={busy} onClick={async () => {
      setBusy(true);
      try {
        await onExport();
      } catch {
        notify.error(tx('Export failed'));
      } finally {
        setBusy(false);
      }
    }}>
      {busy ? <Loader2 className="mr-2 h-3 w-3 animate-spin" /> : <Download className="mr-2 h-3 w-3" />}
      {label ?? tx('Export CSV')}
    </Button>
  );
}
