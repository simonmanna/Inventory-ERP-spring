// KDS — Kitchen Stations admin. Configure the prep stations the KDS routes to.
import React, { useState } from 'react';
import { useAuthStore } from '@/stores/auth.store';
import { PERMISSIONS } from '@erp/shared';
import { ChefHat, Plus, Star, Trash2, Pencil, ArrowUp, ArrowDown, X } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { notify } from '@/lib/notify';
import {
  useKitchenStations, useCreateStation, useUpdateStation, useDeleteStation, useReorderStations,
  type KitchenStationFE,
} from './pos-features-api';
import { tx } from '@/lib/i18n/tx';
import { usePrinters } from './print-jobs-api';

const EMPTY = { name: '', code: '', color: '#6366f1', icon: '', printerId: '' };

const KitchenStationsPage: React.FC = () => {
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canEdit = hasPermission(PERMISSIONS.pos.override);

  const { data: stations = [], isLoading } = useKitchenStations();
  const create = useCreateStation();
  const update = useUpdateStation();
  const del = useDeleteStation();
  const reorder = useReorderStations();
  const { data: printers = [] } = usePrinters();
  const printerName = (id: string | null) => printers.find((p) => p.id === id)?.name;

  const [editing, setEditing] = useState<KitchenStationFE | null>(null);
  const [form, setForm] = useState(EMPTY);
  const [showForm, setShowForm] = useState(false);

  const openNew = () => { setEditing(null); setForm(EMPTY); setShowForm(true); };
  const openEdit = (s: KitchenStationFE) => {
    setEditing(s);
    setForm({ name: s.name, code: s.code, color: s.color ?? '#6366f1', icon: s.icon ?? '', printerId: s.printerId ?? '' });
    setShowForm(true);
  };

  const save = async () => {
    if (!form.name.trim() || (!editing && !form.code.trim())) {
      notify.error(tx('Name and code are required'));
      return;
    }
    try {
      if (editing) {
        await update.mutateAsync({ id: editing.id, name: form.name, color: form.color, icon: form.icon || null, printerId: form.printerId || null });
        notify.success(tx('Station updated'));
      } else {
        await create.mutateAsync({ name: form.name, code: form.code.trim().toLowerCase(), color: form.color, icon: form.icon || undefined, printerId: form.printerId || undefined });
        notify.success(tx('Station created'));
      }
      setShowForm(false);
    } catch (e: any) {
      notify.error(e?.response?.data?.message ?? tx('Save failed'));
    }
  };

  const setDefault = async (s: KitchenStationFE) => {
    try { await update.mutateAsync({ id: s.id, isDefault: true }); notify.success(tx('{{name}} is now the default station', { name: s.name })); }
    catch (e: any) { notify.error(e?.response?.data?.message ?? tx('Failed')); }
  };

  const toggleActive = async (s: KitchenStationFE) => {
    try { await update.mutateAsync({ id: s.id, isActive: !s.isActive }); }
    catch (e: any) { notify.error(e?.response?.data?.message ?? tx('Failed')); }
  };

  const remove = async (s: KitchenStationFE) => {
    if (!window.confirm(tx('Delete station "{{name}}"? Products routed here fall back to the default station.', { name: s.name }))) return;
    try { await del.mutateAsync(s.id); notify.success(tx('Station deleted')); }
    catch (e: any) { notify.error(e?.response?.data?.message ?? tx('Delete failed')); }
  };

  const move = async (idx: number, dir: -1 | 1) => {
    const next = [...stations];
    const j = idx + dir;
    if (j < 0 || j >= next.length) return;
    [next[idx], next[j]] = [next[j], next[idx]];
    await reorder.mutateAsync(next.map((s) => s.id));
  };

  return (
    <div className="max-w-3xl mx-auto p-4 space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-2xl font-extrabold flex items-center gap-2">
          <ChefHat className="h-6 w-6" /> {tx('Kitchen Stations')}
        </h1>
        {canEdit && !showForm && (
          <Button onClick={openNew}><Plus className="h-4 w-4 mr-1" /> {tx('Add Station')}</Button>
        )}
      </div>
      <p className="text-sm text-muted-foreground">
        {tx('Stations are the screens the Kitchen Display routes orders to. Assign each product to a station on its edit page; the station')} <code>code</code> {tx('is the routing key and cannot change once created.')}
      </p>

      {showForm && (
        <Card>
          <CardHeader className="flex flex-row items-center justify-between">
            <CardTitle>{editing ? tx('Edit {{name}}', { name: editing.name }) : tx('New station')}</CardTitle>
            <Button variant="ghost" size="sm" onClick={() => setShowForm(false)}><X className="h-4 w-4" /></Button>
          </CardHeader>
          <CardContent className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="space-y-1.5">
              <Label>{tx('Name')}</Label>
              <Input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder={tx('e.g. Grill')} />
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Code')} {editing && <span className="text-muted-foreground">{tx('(immutable)')}</span>}</Label>
              <Input value={form.code} disabled={!!editing}
                onChange={(e) => setForm({ ...form, code: e.target.value })} placeholder={tx('e.g. grill')} />
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Colour')}</Label>
              <div className="flex items-center gap-2">
                <input type="color" value={form.color} onChange={(e) => setForm({ ...form, color: e.target.value })}
                  className="h-9 w-12 rounded border" />
                <Input value={form.color} onChange={(e) => setForm({ ...form, color: e.target.value })} />
              </div>
            </div>
            <div className="space-y-1.5">
              <Label>{tx('Icon (lucide name, optional)')}</Label>
              <Input value={form.icon} onChange={(e) => setForm({ ...form, icon: e.target.value })} placeholder={tx('e.g. Pizza')} />
            </div>
            <div className="space-y-1.5 sm:col-span-2">
              <Label>{tx('Kitchen ticket printer')}</Label>
              <select className="h-9 w-full rounded border bg-background px-2" value={form.printerId}
                onChange={(e) => setForm({ ...form, printerId: e.target.value })}>
                <option value="">{tx('Default (organisation printer from POS settings)')}</option>
                {printers.filter((p) => p.enabled).map((p) => <option key={p.id} value={p.id}>{p.name}</option>)}
              </select>
            </div>
            <div className="sm:col-span-2 flex justify-end gap-2">
              <Button variant="outline" onClick={() => setShowForm(false)}>{tx('Cancel')}</Button>
              <Button onClick={save} disabled={create.isPending || update.isPending}>{tx('Save')}</Button>
            </div>
          </CardContent>
        </Card>
      )}

      <Card>
        <CardContent className="p-0 divide-y">
          {isLoading && <div className="p-4 text-muted-foreground">{tx('Loading…')}</div>}
          {!isLoading && stations.length === 0 && <div className="p-4 text-muted-foreground">{tx('No stations yet.')}</div>}
          {stations.map((s, idx) => (
            <div key={s.id} className="flex items-center gap-3 p-3">
              <span className="inline-block h-4 w-4 rounded-full border" style={{ background: s.color ?? '#999' }} />
              <div className="flex-1 min-w-0">
                <div className="font-semibold flex items-center gap-2">
                  {s.name}
                  {s.isDefault && <Badge variant="secondary" className="gap-1"><Star className="h-3 w-3" /> {tx('default')}</Badge>}
                  {!s.isActive && <Badge variant="outline" className="text-muted-foreground">{tx('inactive')}</Badge>}
                </div>
                <div className="text-xs text-muted-foreground font-mono">
                  {s.code}{s.printerId && <span className="font-sans"> · {tx('prints to')} {printerName(s.printerId) ?? tx('a removed printer')}</span>}
                </div>
              </div>
              {canEdit && (
                <div className="flex items-center gap-1">
                  <Button variant="ghost" size="icon" onClick={() => move(idx, -1)} disabled={idx === 0}><ArrowUp className="h-4 w-4" /></Button>
                  <Button variant="ghost" size="icon" onClick={() => move(idx, 1)} disabled={idx === stations.length - 1}><ArrowDown className="h-4 w-4" /></Button>
                  {!s.isDefault && <Button variant="ghost" size="sm" onClick={() => setDefault(s)}>{tx('Set default')}</Button>}
                  <Button variant="ghost" size="sm" onClick={() => toggleActive(s)}>{s.isActive ? tx('Disable') : tx('Enable')}</Button>
                  <Button variant="ghost" size="icon" onClick={() => openEdit(s)}><Pencil className="h-4 w-4" /></Button>
                  <Button variant="ghost" size="icon" onClick={() => remove(s)} disabled={s.isDefault}><Trash2 className="h-4 w-4 text-rose-600" /></Button>
                </div>
              )}
            </div>
          ))}
        </CardContent>
      </Card>
    </div>
  );
};

export default KitchenStationsPage;
