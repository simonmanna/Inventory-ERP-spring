import { useState } from 'react';
import { Link, useNavigate } from 'react-router';
import { ArrowLeft } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { AlertDialog, AlertDialogAction, AlertDialogCancel, AlertDialogContent, AlertDialogDescription, AlertDialogFooter, AlertDialogHeader, AlertDialogTitle } from '@/components/ui/alert-dialog';
import { useAuthStore } from '@/stores/auth.store';
import { notify } from '@/lib/notify';
import { formatCurrency } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { usePreviewDepreciation, useRunDepreciation } from '@/features/fixed-asset/api';
import type { DepreciationPreview, DepreciationRunResult } from '@/features/fixed-asset/types';
import { errorText, lastEndedMonth } from './fa-ui';

/**
 * ADR-S103: depreciation of every capitalised asset through a month. The preview writes nothing; a run writes the
 * months due (drafts, or posted when they have ended and "post" is chosen). Each posted month is one journal entry
 * dated at the month's last day (today when that period is closed).
 */
export function DepreciationRunPage() {
  const navigate = useNavigate();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canRun = hasPermission(PERMISSIONS.assetDepreciation.run);
  const [period, setPeriod] = useState(lastEndedMonth());
  const [preview, setPreview] = useState<DepreciationPreview | null>(null);
  const [result, setResult] = useState<DepreciationRunResult | null>(null);
  const [confirm, setConfirm] = useState<'draft' | 'post' | null>(null);
  const previewMut = usePreviewDepreciation();
  const run = useRunDepreciation();

  const doPreview = async () => {
    setResult(null);
    try {
      setPreview(await previewMut.mutateAsync({ period }));
    } catch (e) { notify.error(errorText(e)); }
  };

  const doRun = async (post: boolean) => {
    setConfirm(null);
    try {
      const r = await run.mutateAsync({ period, postEntries: post });
      setResult(r);
      setPreview(null);
      notify.success(post ? tx('Depreciation posted') : tx('Depreciation drafts written'));
    } catch (e) { notify.error(errorText(e)); }
  };

  return (
    <div className="space-y-6">
      <div className="flex items-center gap-4">
        <Button variant="ghost" size="icon" onClick={() => navigate('/fixed-assets')}><ArrowLeft className="h-5 w-5" /></Button>
        <div>
          <h1 className="text-2xl font-bold">{tx('Run Depreciation')}</h1>
          <p className="text-sm text-muted-foreground">
            {tx('Charges every capitalised asset month by month up to the month you pick. Only months that have ended are posted; the month in progress stays a draft.')}
          </p>
        </div>
      </div>

      <Card>
        <CardContent className="pt-6">
          <div className="flex flex-wrap items-end gap-3">
            <div><Label>{tx('Through month')}</Label><Input type="month" value={period} onChange={(e) => { setPeriod(e.target.value); setPreview(null); setResult(null); }} /></div>
            <Button variant="outline" onClick={() => void doPreview()} disabled={!period || previewMut.isPending}>{tx('Preview')}</Button>
            {canRun && (
              <>
                <Button variant="outline" onClick={() => setConfirm('draft')} disabled={!period || run.isPending}>{tx('Write drafts')}</Button>
                <Button onClick={() => setConfirm('post')} disabled={!period || run.isPending}>{tx('Run and post')}</Button>
              </>
            )}
          </div>
          <p className="mt-3 text-xs text-muted-foreground">
            {tx('Each posted month is one journal entry (Dr depreciation expense / Cr accumulated depreciation) dated at the month end, or today when that period is closed. Running the same month again charges nothing twice.')}
          </p>
        </CardContent>
      </Card>

      {preview && <PreviewView preview={preview} />}
      {result && <ResultView result={result} />}

      <AlertDialog open={!!confirm} onOpenChange={(o) => !o && setConfirm(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{confirm === 'post' ? tx('Post depreciation through {{p}}?', { p: period }) : tx('Write depreciation drafts through {{p}}?', { p: period })}</AlertDialogTitle>
            <AlertDialogDescription>
              {confirm === 'post'
                ? tx('Every month due up to {{p}} that has ended is posted to the general ledger. A posted month can only be undone by reversing it.', { p: period })
                : tx('The months due are written as drafts; nothing is posted. Post them from each asset, or run again with posting.')}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction onClick={() => void doRun(confirm === 'post')}>{confirm === 'post' ? tx('Post') : tx('Write drafts')}</AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  );
}

function PreviewView({ preview }: { preview: DepreciationPreview }) {
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
        <Stat title={tx('Due through {{p}}', { p: preview.period })} value={formatCurrency(preview.amount)} />
        <Stat title={tx('Postable now')} value={formatCurrency(preview.postableAmount)} />
        <Stat title={tx('Assets to charge')} value={String(preview.assets.length)} />
        <Stat title={tx('Not on the books')} value={String(preview.registerOnlyAssets)} hint={tx('Register-only assets (no acquisition posted) are not depreciated.')} />
      </div>
      <Card>
        <CardHeader><CardTitle>{tx('Assets')}</CardTitle></CardHeader>
        <CardContent>
          {preview.assets.length === 0 ? (
            <p className="text-muted-foreground">{tx('Nothing is due: every asset is depreciated through this month.')}</p>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead><tr className="border-b text-left text-muted-foreground">
                  <th className="py-2 pr-3">{tx('Asset')}</th><th className="py-2 pr-3">{tx('Method')}</th><th className="py-2 pr-3">{tx('Months')}</th>
                  <th className="py-2 pr-3 text-right">{tx('Amount')}</th><th className="py-2 pr-3 text-right">{tx('Postable')}</th><th className="py-2 text-right">{tx('Book value after')}</th>
                </tr></thead>
                <tbody>
                  {preview.assets.map((a) => {
                    const first = a.months[0];
                    const last = a.months[a.months.length - 1];
                    return (
                      <tr key={a.assetId} className="border-b last:border-0">
                        <td className="py-2 pr-3"><Link className="text-primary hover:underline" to={`/fixed-assets/${a.assetId}`}>{a.assetCode}</Link> · {a.name}</td>
                        <td className="py-2 pr-3">{a.method.replace(/_/g, ' ')}</td>
                        <td className="py-2 pr-3">{first?.period}{last && last !== first ? ` → ${last.period}` : ''} ({a.months.length})</td>
                        <td className="py-2 pr-3 text-right">{formatCurrency(a.amount)}</td>
                        <td className="py-2 pr-3 text-right">{formatCurrency(a.postableAmount)}</td>
                        <td className="py-2 text-right">{last ? formatCurrency(last.bookValue) : '-'}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </CardContent>
      </Card>
      <Skipped rows={preview.skipped} />
    </div>
  );
}

function ResultView({ result }: { result: DepreciationRunResult }) {
  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-4 md:grid-cols-3">
        <Stat title={tx('Posted')} value={formatCurrency(result.postedAmount)} />
        <Stat title={tx('Drafts')} value={formatCurrency(result.draftAmount)} />
        <Stat title={tx('Months written')} value={String(result.entries.length)} />
      </div>
      {result.entries.length > 0 && (
        <Card>
          <CardHeader><CardTitle>{tx('Months written')}</CardTitle></CardHeader>
          <CardContent className="space-y-1 text-sm">
            {result.entries.map((d) => (
              <div key={d.id} className="flex justify-between border-b py-1 last:border-0">
                <span><Link className="text-primary hover:underline" to={`/fixed-assets/${d.assetId}`}>{d.period}</Link>{' '}
                  {d.isPosted ? <Badge className="bg-green-100 text-green-800" variant="outline">{tx('Posted')}</Badge> : <Badge variant="outline">{tx('Draft')}</Badge>}</span>
                <span>{formatCurrency(d.depreciationAmount)}</span>
              </div>
            ))}
          </CardContent>
        </Card>
      )}
      <Skipped rows={result.skipped} />
    </div>
  );
}

function Skipped({ rows }: { rows: Array<{ assetId: string; assetCode?: string; name?: string; reason: string }> }) {
  if (!rows.length) return null;
  return (
    <Card>
      <CardHeader><CardTitle>{tx('Skipped')}</CardTitle></CardHeader>
      <CardContent className="space-y-1 text-sm">
        {rows.map((s) => (
          <div key={s.assetId} className="flex flex-wrap justify-between gap-2 border-b py-1 last:border-0">
            <Link className="text-primary hover:underline" to={`/fixed-assets/${s.assetId}`}>{s.assetCode ?? s.assetId}{s.name ? ` · ${s.name}` : ''}</Link>
            <span className="text-amber-700">{s.reason}</span>
          </div>
        ))}
      </CardContent>
    </Card>
  );
}

function Stat({ title, value, hint }: { title: string; value: string; hint?: string }) {
  return (
    <Card>
      <CardHeader className="pb-2"><CardTitle className="text-sm font-medium">{title}</CardTitle></CardHeader>
      <CardContent><p className="text-2xl font-bold">{value}</p>{hint && <p className="mt-1 text-xs text-muted-foreground">{hint}</p>}</CardContent>
    </Card>
  );
}
