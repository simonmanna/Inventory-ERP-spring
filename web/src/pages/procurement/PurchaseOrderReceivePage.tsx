import { useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useParams, useNavigate } from 'react-router';
import { ArrowLeft, Save } from 'lucide-react';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Skeleton } from '@/components/ui/skeleton';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { api } from '@/lib/api';
import { notifyApiError } from '@/lib/api-error';
import { idempotentPost } from '@/lib/idempotent-request';
import { notify } from '@/lib/notify';
import { roundQty, subtractQty } from '@/lib/quantity';
import { tx } from '@/lib/i18n/tx';
import { useUomCode } from '@/features/uom/api';
import { locationOption, useStockLocations } from '@/features/inventory/locations';
import { payPageAfterReceipt } from '@/features/procurement/api';

interface PO {
  id: string; orderNumber: string; status: string;
  totalAmount: number; currencyCode: string; paymentType: string;
  lines: Array<{
    id: string; description: string; quantity: number;
    unitPrice: number; receivedQuantity: number;
    productId?: string;
    unitOfMeasureId?: string | null;
    variantId?: string | null;
    variant?: { id: string; name: string; sku?: string | null } | null;
  }>;
}

export function PurchaseOrderReceivePage() {
  const uomCode = useUomCode();
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [warehouseId, setWarehouseId] = useState<string>('');
  const [notes, setNotes] = useState('');

  const po = useQuery<PO>({
    queryKey: ['purchase-order', id],
    queryFn: async () => (await api.get<PO>(`/procurement/purchase-orders/${id}`)).data,
    enabled: !!id,
  });

  // Every warehouse: the default page held only the 25 newest locations.
  const warehouses = useStockLocations({ type: 'warehouse' });

  const [receivedQtys, setReceivedQtys] = useState<Record<string, number>>({});

  const receiveMut = useMutation({
    mutationFn: async () =>
      idempotentPost(`/procurement/purchase-orders/${id}/receive`, {
        warehouseId,
        notes,
        lines: po.data?.lines
          .filter((l) => (receivedQtys[l.id] ?? 0) > 0)
          .map((l) => ({
            purchaseOrderLineId: l.id,
            productId: l.productId,
            description: l.description,
            quantity: roundQty(receivedQtys[l.id] ?? l.quantity),
            // No unitCost: this page has no cost field, and the server values a PO receipt at the PO line's price.
            // ADR-S058: the PO line's own variant (the server uses it in any case).
            variantId: l.variantId || undefined,
          })) ?? [],
      }),
    onSuccess: async (res: any) => {
      if (res?.approvalRequired) {
        notify.success(tx('Receipt {{v1}} saved as a draft — awaiting goods-receipt approval before stock is posted', { v1: res.grn?.receiptNumber ?? '' }));
      } else {
        notify.success(tx('Stock received successfully'));
      }
      qc.invalidateQueries({ queryKey: ['purchase-order', id] });
      qc.invalidateQueries({ queryKey: ['purchase-orders'] });
      const payPage = res?.approvalRequired ? null : await payPageAfterReceipt(id);
      // Replaces this page: going back from the payment must not lead to a receipt that is already recorded.
      if (payPage) navigate(payPage, { replace: true });
      else navigate(`/procurement/purchase-orders/${id}`);
    },
    onError: (e: unknown) => notifyApiError(e, tx('Failed')),
  });

  if (po.isLoading) return <Skeleton className="h-96 w-full" />;
  if (po.error || !po.data) return <Card><CardContent className="p-8 text-center text-destructive">{tx('Not found')}</CardContent></Card>;

  const data = po.data;
  if (data.status !== 'active' && data.status !== 'partially_received') {
    return (
      <Card><CardContent className="p-8 text-center">
        {tx('This PO is')} {data.status}{tx('. Only active or partially received orders can be received.')}
        <div className="mt-4"><Button onClick={() => navigate(-1)}>{tx('Go back')}</Button></div>
      </CardContent></Card>
    );
  }

  const autoFillAll = () => {
    const all: Record<string, number> = {};
    data.lines.forEach((l) => {
      // Exact to 6 decimals: 10.3 − 10.1 must be 0.2, not 0.20000000000000107 (refused as over-receiving).
      const remaining = subtractQty(l.quantity, l.receivedQuantity);
      if (remaining > 0) all[l.id] = remaining;
    });
    setReceivedQtys(all);
  };

  return (
    <div className="space-y-4">
      <div className="flex items-center gap-3">
        <Button variant="ghost" size="icon" onClick={() => navigate(-1)}>
          <ArrowLeft className="h-5 w-5" />
        </Button>
        <div>
          <h1 className="text-2xl font-semibold">{tx('Receive Stock')}</h1>
          <p className="text-sm text-muted-foreground">{data.orderNumber}</p>
        </div>
      </div>

      <Card>
        <CardHeader><CardTitle>{tx('Warehouse & notes')}</CardTitle></CardHeader>
        <CardContent className="grid gap-3 md:grid-cols-2">
          <div>
            <label className="text-sm font-medium">{tx('Warehouse')}</label>
            <SearchableSelect
              className="mt-1"
              value={warehouseId}
              onValueChange={setWarehouseId}
              options={(warehouses.openLocations ?? []).map(locationOption)}
              footer={warehouses.footer}
              placeholder={tx('Select…')}
              searchPlaceholder={tx('Search warehouses…')}
            />
          </div>
          <div>
            <label className="text-sm font-medium">{tx('Notes')}</label>
            <Input
              className="mt-1"
              value={notes}
              onChange={(e) => setNotes(e.target.value)}
              placeholder={tx('Optional')}
            />
          </div>
        </CardContent>
      </Card>

      <Card>
        <CardHeader>
          <div className="flex items-center justify-between">
            <CardTitle>{tx('Items to receive')}</CardTitle>
            <Button size="sm" variant="outline" onClick={autoFillAll}>
              {tx('Receive all remaining')}
            </Button>
          </div>
        </CardHeader>
        <CardContent>
          <table className="w-full text-sm">
            <thead>
              <tr className="border-b bg-muted/50">
                <th className="px-3 py-2 text-left">{tx('Item')}</th>
                <th className="px-3 py-2 text-right">{tx('Ordered')}</th>
                <th className="px-3 py-2 text-right">{tx('Received')}</th>
                <th className="px-3 py-2 text-right">{tx('Remaining')}</th>
                <th className="px-3 py-2 text-right">{tx('Receiving')}</th>
              </tr>
            </thead>
            <tbody>
              {data.lines.map((l) => {
                const ordered = Number(l.quantity);
                const received = Number(l.receivedQuantity);
                const remaining = subtractQty(l.quantity, l.receivedQuantity);
                return (
                  <tr key={l.id} className="border-b hover:bg-muted/30">
                    <td className="px-3 py-2 font-medium">
                      {l.description}
                      {uomCode(l.unitOfMeasureId) && (
                        <span className="ml-1 text-xs text-muted-foreground">({uomCode(l.unitOfMeasureId)})</span>
                      )}
                      {l.variant?.name && <span className="block text-xs text-muted-foreground">{l.variant.name}</span>}
                    </td>
                    <td className="px-3 py-2 text-right font-mono">{ordered}</td>
                    <td className="px-3 py-2 text-right font-mono">{received}</td>
                    <td className="px-3 py-2 text-right font-mono">{remaining}</td>
                    <td className="px-3 py-2 text-right">
                      <Input
                        type="number"
                        min={0}
                        max={remaining}
                        step="0.01"
                        className="w-24 ml-auto text-right font-mono"
                        value={receivedQtys[l.id] ?? 0}
                        onChange={(e) =>
                          setReceivedQtys((prev) => ({
                            ...prev,
                            [l.id]: Number(e.target.value),
                          }))
                        }
                      />
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>

          <div className="mt-4 flex items-center justify-between rounded-lg border p-3 bg-green-50">
            <div>
              <p className="text-sm font-medium">
                {data.paymentType === 'cash'
                  ? tx('This purchase is paid on receipt. It stays unpaid until the payment is recorded.')
                  : tx('This purchase is paid later. Receiving the goods creates a supplier payable.')}
              </p>
            </div>
          </div>
        </CardContent>
      </Card>

      <div className="flex justify-end gap-2">
        <Button variant="outline" onClick={() => navigate(-1)}>{tx('Cancel')}</Button>
        <Button
          onClick={() => receiveMut.mutate()}
          disabled={!warehouseId || !Object.values(receivedQtys).some((v) => v > 0) || receiveMut.isPending}
        >
          <Save className="mr-2 h-4 w-4" />
          {receiveMut.isPending ? tx('Receiving…') : tx('Receive Stock')}
        </Button>
      </div>
    </div>
  );
}
