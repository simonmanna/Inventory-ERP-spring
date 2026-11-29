// ADR-S096 — kitchen / bar / receipt printers and how each one's tickets are delivered. Delivery is per printer,
// not per deployment: an on-premises API can print straight to the LAN printer ("server"); a cloud API hands the job
// to an enrolled POS device on the cafe's network ("relay").
import React, { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { PERMISSIONS } from '@erp/shared';
import { Printer as PrinterIcon, Plus, Pencil, Trash2, X } from 'lucide-react';
import { useAuthStore } from '@/stores/auth.store';
import { api } from '@/lib/api';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { useBranchOptions } from '@/features/finance/api';
import {
  usePrinters, useSavePrinter, useDeletePrinter, usePrintHealth, type PrinterFE, type PrinterInput,
} from './print-jobs-api';

interface DeviceOption { id: string; name: string; branchId: string | null; revokedAt: string | null }

const EMPTY: Required<Omit<PrinterInput, 'enabled'>> & { enabled: boolean } = {
  name: '', kind: 'kitchen', branchId: null, connection: '', deliveryMode: 'server', relayDeviceId: null, enabled: true,
};

const MODE_HELP: Record<string, string> = {
  server: 'The API sends the ticket over the network (host:port, usually port 9100). Use when the API runs on the same network as the printer.',
  relay: 'An enrolled POS device on the printer\'s network pulls the ticket and prints it. Use with a cloud API.',
  browser: 'Attended fallback: the ticket is shown for printing from the browser.',
};

const PrintersPage: React.FC = () => {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canEdit = hasPermission(PERMISSIONS.pos.override);
  const { data: printers = [], isLoading } = usePrinters();
  const { data: health } = usePrintHealth();
  const { data: branches = [] } = useBranchOptions();
  const { data: devices = [] } = useQuery({
    queryKey: ['pos-devices'] as const,
    enabled: canEdit,
    queryFn: async (): Promise<DeviceOption[]> => (await api.get('/sync/devices')).data ?? [],
  });
  const save = useSavePrinter();
  const del = useDeletePrinter();
  const [editing, setEditing] = useState<PrinterFE | null>(null);
  const [form, setForm] = useState(EMPTY);
  const [showForm, setShowForm] = useState(false);

  const openNew = () => { setEditing(null); setForm(EMPTY); setShowForm(true); };
  const openEdit = (p: PrinterFE) => {
    setEditing(p);
    setForm({ name: p.name, kind: p.kind, branchId: p.branchId, connection: p.connection ?? '', deliveryMode: p.deliveryMode,
      relayDeviceId: p.relayDeviceId, enabled: p.enabled });
    setShowForm(true);
  };

  const submit = async () => {
    if (!form.name.trim()) { notify.error(tx('Name is required')); return; }
    if (form.deliveryMode === 'server' && !form.connection?.trim()) {
      notify.error(tx('A server printer needs a connection (host:port)'));
      return;
    }
    try {
      await save.mutateAsync({
        ...(editing ? { id: editing.id } : {}),
        name: form.name.trim(), kind: form.kind, deliveryMode: form.deliveryMode, enabled: form.enabled,
        branchId: form.branchId || null, connection: form.connection?.trim() || null,
        relayDeviceId: form.deliveryMode === 'relay' ? form.relayDeviceId || null : null,
      });
      notify.success(editing ? tx('Printer updated') : tx('Printer added'));
      setShowForm(false);
    } catch (e: any) {
      notify.error(e?.response?.data?.message ?? tx('Save failed'));
    }
  };

  const remove = async (p: PrinterFE) => {
    if (!window.confirm(tx('Delete printer "{{name}}"? Stations routed to it fall back to the default printer.', { name: p.name }))) return;
    try { await del.mutateAsync(p.id); notify.success(tx('Printer deleted')); }
    catch (e: any) { notify.error(e?.response?.data?.message ?? tx('Delete failed')); }
  };

  const activeDevices = devices.filter((d) => !d.revokedAt && (!form.branchId || !d.branchId || d.branchId === form.branchId));
  const branchName = (id: string | null) => branches.find((b: any) => b.id === id)?.name ?? tx('All branches');
  const deviceName = (id: string | null) => (id ? devices.find((d) => d.id === id)?.name ?? id.slice(0, 8) : tx('any device of the branch'));
  const counts = health?.counts ?? {};

  return (
    <div className="max-w-3xl mx-auto p-4 space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-2xl font-extrabold flex items-center gap-2">
          <PrinterIcon className="h-6 w-6" /> {tx('Printers')}
        </h1>
        {canEdit && !showForm && <Button onClick={openNew}><Plus className="h-4 w-4 mr-1" /> {tx('Add Printer')}</Button>}
      </div>
      <p className="text-sm text-muted-foreground">
        {tx('Route a kitchen station to a printer on the Kitchen Stations page. Without any printer the organisation printer from POS settings is used.')}
      </p>

      <div className="flex flex-wrap gap-2 text-sm">
        <Badge variant={counts.failed ? 'destructive' : 'secondary'}>{tx('Failed')}: {counts.failed ?? 0}</Badge>
        <Badge variant={counts.uncertain ? 'destructive' : 'secondary'}>{tx('May have printed')}: {counts.uncertain ?? 0}</Badge>
        <Badge variant="secondary">{tx('Queued')}: {counts.queued ?? 0}</Badge>
        <Badge variant={counts.unroutedLast24h ? 'outline' : 'secondary'}>{tx('Not routed (24 h)')}: {counts.unroutedLast24h ?? 0}</Badge>
      </div>

      {showForm && (
        <Card>
          <CardHeader className="flex flex-row items-center justify-between">
            <CardTitle>{editing ? tx('Edit {{name}}', { name: editing.name }) : tx('New printer')}</CardTitle>
            <Button variant="ghost" size="sm" onClick={() => setShowForm(false)}><X className="h-4 w-4" /></Button>
          </CardHeader>
          <CardContent className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <Label>{tx('Name')}</Label>
              <Input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder={tx('e.g. Grill printer')} />
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Kind')}</Label>
              <select className="h-9 w-full rounded border bg-background px-2" value={form.kind}
                onChange={(e) => setForm({ ...form, kind: e.target.value as PrinterFE['kind'] })}>
                <option value="kitchen">{tx('Kitchen')}</option>
                <option value="bar">{tx('Bar')}</option>
                <option value="receipt">{tx('Receipt')}</option>
              </select>
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Branch')}</Label>
              <select className="h-9 w-full rounded border bg-background px-2" value={form.branchId ?? ''}
                onChange={(e) => setForm({ ...form, branchId: e.target.value || null, relayDeviceId: null })}>
                <option value="">{tx('All branches')}</option>
                {branches.map((b: any) => <option key={b.id} value={b.id}>{b.name}</option>)}
              </select>
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Delivery')}</Label>
              <select className="h-9 w-full rounded border bg-background px-2" value={form.deliveryMode}
                onChange={(e) => setForm({ ...form, deliveryMode: e.target.value as PrinterFE['deliveryMode'] })}>
                <option value="server">{tx('Server (API prints directly)')}</option>
                <option value="relay">{tx('Relay (a POS device prints)')}</option>
                <option value="browser">{tx('Browser (attended fallback)')}</option>
              </select>
            </div>
            <p className="sm:col-span-2 text-xs text-muted-foreground">{tx(MODE_HELP[form.deliveryMode ?? 'server'])}</p>
            <div className="space-y-1.5">
              <Label>{tx('Connection')}</Label>
              <Input value={form.connection ?? ''} onChange={(e) => setForm({ ...form, connection: e.target.value })}
                placeholder="192.168.1.50:9100" />
            </div>
            {form.deliveryMode === 'relay' && (
              <div className="space-y-1.5">
                <Label>{tx('Relay device')}</Label>
                <select className="h-9 w-full rounded border bg-background px-2" value={form.relayDeviceId ?? ''}
                  onChange={(e) => setForm({ ...form, relayDeviceId: e.target.value || null })}>
                  <option value="">{tx('Any device of the branch')}</option>
                  {activeDevices.map((d) => <option key={d.id} value={d.id}>{d.name}</option>)}
                </select>
              </div>
            )}
            <label className="flex items-center gap-2 text-sm sm:col-span-2">
              <input type="checkbox" checked={form.enabled} onChange={(e) => setForm({ ...form, enabled: e.target.checked })} />
              {tx('Enabled')}
            </label>
            <div className="sm:col-span-2 flex justify-end gap-2">
              <Button variant="outline" onClick={() => setShowForm(false)}>{tx('Cancel')}</Button>
              <Button onClick={submit} disabled={save.isPending}>{tx('Save')}</Button>
            </div>
          </CardContent>
        </Card>
      )}

      <Card>
        <CardContent className="p-0 divide-y">
          {isLoading && <div className="p-4 text-muted-foreground">{tx('Loading…')}</div>}
          {!isLoading && printers.length === 0 && <div className="p-4 text-muted-foreground">{tx('No printers yet.')}</div>}
          {printers.map((p) => (
            <div key={p.id} className="flex items-center gap-3 p-3">
              <div className="flex-1 min-w-0">
                <div className="font-semibold flex items-center gap-2 flex-wrap">
                  {p.name}
                  <Badge variant="secondary">{tx(p.kind)}</Badge>
                  <Badge variant="outline">{tx(p.deliveryMode)}</Badge>
                  {!p.enabled && <Badge variant="outline" className="text-muted-foreground">{tx('disabled')}</Badge>}
                </div>
                <div className="text-xs text-muted-foreground">
                  {branchName(p.branchId)}
                  {p.connection && <> · <span className="font-mono">{p.connection}</span></>}
                  {p.deliveryMode === 'relay' && <> · {tx('relay')}: {deviceName(p.relayDeviceId)}</>}
                  {p.lastSeenAt && <> · {tx('last used {{when}}', { when: new Date(p.lastSeenAt).toLocaleString() })}</>}
                </div>
              </div>
              {canEdit && (
                <div className="flex items-center gap-1">
                  <Button variant="ghost" size="icon" onClick={() => openEdit(p)}><Pencil className="h-4 w-4" /></Button>
                  <Button variant="ghost" size="icon" onClick={() => remove(p)}><Trash2 className="h-4 w-4 text-rose-600" /></Button>
                </div>
              )}
            </div>
          ))}
        </CardContent>
      </Card>
    </div>
  );
};

export default PrintersPage;
