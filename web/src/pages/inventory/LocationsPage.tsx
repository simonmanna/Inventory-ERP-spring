import { useState, useEffect, useCallback } from "react";
import { Link } from "react-router";
import { Loader2, Plus, Edit3, Trash2, ChevronLeft, MapPin } from "lucide-react";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Button } from "@/components/ui/button";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { locationsApi, type InventoryLocation } from "@/lib/api/locations";
import { useBranchOptions } from "@/features/finance/api";
import { tx } from '@/lib/i18n/tx';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { ConfirmDialog } from '@/components/confirm-dialog';
import { apiMessage, notify } from '@/lib/notify';

const LOCATION_TYPES = [
  { value: "warehouse", label: tx('Warehouse') },
  { value: "store", label: tx('Store') },
  { value: "virtual", label: tx('Virtual') },
  { value: "main_kitchen", label: tx('Main Kitchen') },
  { value: "bar", label: tx('Bar') },
  { value: "storage_room", label: tx('Storage Room') },
  { value: "walkin_fridge", label: tx('Walk-in Fridge') },
  { value: "freezer", label: tx('Freezer') },
  { value: "dry_storage", label: tx('Dry Storage') },
  { value: "front_counter", label: tx('Front Counter') },
  { value: "branch", label: tx('Branch') },
];

function LocationDialog({
  location,
  onClose,
  onSaved,
}: {
  location?: InventoryLocation | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const isEdit = !!location;
  const [code, setCode] = useState(location?.code ?? "");
  const [name, setName] = useState(location?.name ?? "");
  const [type, setType] = useState(location?.type ?? "warehouse");
  const [isActive, setIsActive] = useState(location?.isActive ?? true);
  const [branchId, setBranchId] = useState(location?.branchId ?? "");
  const { data: branches = [] } = useBranchOptions();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");

  const save = async () => {
    if (!code.trim()) return setError(tx('Code is required'));
    if (!name.trim()) return setError(tx('Name is required'));
    setSaving(true);
    setError("");
    try {
      if (isEdit) {
        await locationsApi.update(location!.id, {
          code: code.trim(),
          name: name.trim(),
          type,
          isActive,
          branchId: branchId || undefined,
        });
      } else {
        await locationsApi.create({
          code: code.trim(),
          name: name.trim(),
          type,
          branchId: branchId || undefined,
        });
      }
      onSaved();
    } catch (e: any) {
      const msg = e.response?.data?.message;
      setError(Array.isArray(msg) ? msg.join(", ") : msg || e.message);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={onClose}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>
            {isEdit ? tx('Edit "{{name}}"', { name: location?.name }) : tx('New Location')}
          </DialogTitle>
        </DialogHeader>

        <div className="space-y-4">
          {error && (
            <div className="bg-red-50 border border-red-200 text-red-700 text-sm rounded px-3 py-2">
              {error}
            </div>
          )}

          <div>
            <label className="text-xs font-bold uppercase text-gray-500">
              {tx('Code')}
            </label>
            <Input
              value={code}
              onChange={(e) => setCode(e.target.value)}
              placeholder={tx('e.g. WH-MAIN')}
            />
          </div>

          <div>
            <label className="text-xs font-bold uppercase text-gray-500">
              {tx('Name')}
            </label>
            <Input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder={tx('e.g. Main Warehouse')}
            />
          </div>

          <div>
            <label className="text-xs font-bold uppercase text-gray-500">
              {tx('Type')}
            </label>
            <Select value={type} onValueChange={setType}>
              <SelectTrigger>
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {LOCATION_TYPES.map((lt) => (
                  <SelectItem key={lt.value} value={lt.value}>
                    {lt.label}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </div>

          <div>
            <label className="text-xs font-bold uppercase text-gray-500">
              {tx('Branch')}
            </label>
            <select
              aria-label={tx('Branch')}
              className="w-full rounded border bg-background px-3 py-2 text-sm"
              value={branchId}
              onChange={(e) => setBranchId(e.target.value)}
            >
              <option value="">{tx('Not assigned')}</option>
              {branches.map((b) => (
                <option key={b.id} value={b.id}>{b.name}</option>
              ))}
            </select>
          </div>

          {isEdit && (
            <label className="flex items-center justify-between rounded border px-3 py-2 cursor-pointer">
              <div>
                <p className="text-sm font-medium">{tx('Active')}</p>
                <p className="text-[11px] text-slate-500">
                  {tx('Disabled locations are hidden from stock operations.')}
                </p>
              </div>
              <input
                type="checkbox"
                checked={isActive}
                onChange={(e) => setIsActive(e.target.checked)}
                className="h-4 w-4"
              />
            </label>
          )}
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={onClose} disabled={saving}>
            {tx('Cancel')}
          </Button>
          <Button onClick={save} disabled={saving}>
            {saving && <Loader2 className="w-4 h-4 mr-1 animate-spin" />}
            {isEdit ? tx('Save') : tx('Create')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export default function LocationsPage() {
  const [locations, setLocations] = useState<InventoryLocation[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [dialog, setDialog] = useState<{
    open: boolean;
    location?: InventoryLocation | null;
  }>({ open: false });

  const load = useCallback(async () => {
    setLoading(true);
    setError("");
    try {
      const res = await locationsApi.list({ pageSize: 1000, sortBy: 'code', sortOrder: 'asc' });
      setLocations(res.data);
    } catch (e: any) {
      const msg = e.response?.data?.message;
      setError(Array.isArray(msg) ? msg.join(", ") : msg || e.message);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    load();
  }, [load]);

  // IIP D3: write actions follow the route permissions (inventory_location:create / update / delete).
  const has = useAuthStore((s) => s.hasPermission);
  const canCreate = has(PERMISSIONS.inventoryLocation.create);
  const canUpdate = has(PERMISSIONS.inventoryLocation.update);
  const canDelete = has(PERMISSIONS.inventoryLocation.delete);
  const [deleting, setDeleting] = useState<InventoryLocation | null>(null);
  const [deletePending, setDeletePending] = useState(false);

  const remove = async (loc: InventoryLocation) => {
    setDeletePending(true);
    try {
      await locationsApi.delete(loc.id);
      notify.success(tx('Location deleted'));
      setDeleting(null);
      load();
    } catch (e: unknown) {
      notify.error(apiMessage(e, tx('Could not delete the location')));
    } finally {
      setDeletePending(false);
    }
  };

  const toggleActive = async (loc: InventoryLocation) => {
    try {
      await locationsApi.update(loc.id, { isActive: !loc.isActive });
      load();
    } catch (e: unknown) {
      notify.error(apiMessage(e, tx('Could not update the location')));
    }
  };

  const typeLabel = (type: string) =>
    LOCATION_TYPES.find((lt) => lt.value === type)?.label ?? type;

  return (
    <div className="p-2 max-w-[1800px] mx-auto space-y-2">
      <div className="flex items-center justify-between">
        <div>
          <Link
            to="/inventory"
            className="text-sm text-slate-500 hover:text-slate-700 flex items-center gap-1"
          >
            <ChevronLeft className="w-4 h-4" /> {tx('Back to Inventory')}
          </Link>
          <h1 className="text-xl font-bold text-slate-800 mt-1">
            {tx('Inventory Locations')}
          </h1>
          <p className="text-sm text-slate-500">
            {tx('Manage warehouses, stores, and storage locations.')}
          </p>
        </div>
        {canCreate && (
          <Button onClick={() => setDialog({ open: true })}>
            <Plus className="w-4 h-4 mr-1" /> {tx('New Location')}
          </Button>
        )}
      </div>

      {error && (
        <div className="bg-red-50 border border-red-200 text-red-700 text-sm rounded px-3 py-2">
          {error}
        </div>
      )}

      <div className="bg-white rounded-xl border border-slate-200 shadow-sm overflow-hidden">
        {loading ? (
          <div className="p-5 text-center text-slate-400">
            <Loader2 className="w-6 h-6 animate-spin mx-auto" />
          </div>
        ) : (
          <table className="w-full text-sm">
            <thead className="bg-slate-50 text-slate-500 text-xs uppercase">
              <tr>
                <th className="text-left px-4 py-2 font-semibold">{tx('Code')}</th>
                <th className="text-left px-4 py-2 font-semibold">{tx('Name')}</th>
                <th className="text-left px-4 py-2 font-semibold">{tx('Type')}</th>
                <th className="text-center px-4 py-2 font-semibold">{tx('Status')}</th>
                <th className="text-right px-4 py-2 font-semibold">{tx('Actions')}</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {locations.map((loc) => (
                <tr key={loc.id} className={loc.isActive ? "" : "bg-slate-50/60"}>
                  <td className="px-4 py-2.5 font-mono text-xs text-slate-600">
                    {loc.code}
                  </td>
                  <td className="px-4 py-2.5">
                    <span className="font-medium text-slate-800">
                      {loc.name}
                    </span>
                  </td>
                  <td className="px-4 py-2.5 text-slate-600">
                    <span className="inline-flex items-center gap-1">
                      <MapPin className="w-3.5 h-3.5 text-slate-400" />
                      {typeLabel(loc.type)}
                    </span>
                  </td>
                  <td className="px-4 py-2.5 text-center">
                    <button
                      onClick={() => toggleActive(loc)}
                      disabled={!canUpdate}
                      className={`text-xs font-medium px-2 py-0.5 rounded-full disabled:cursor-default ${
                        loc.isActive
                          ? "bg-emerald-50 text-emerald-700"
                          : "bg-slate-100 text-slate-500"
                      }`}
                    >
                      {loc.isActive ? tx('Active') : tx('Disabled')}
                    </button>
                  </td>
                  <td className="px-4 py-2.5 text-right whitespace-nowrap">
                    {canUpdate && (
                      <button
                        onClick={() => setDialog({ open: true, location: loc })}
                        className="p-1.5 text-slate-500 hover:text-[#3c8dbc]"
                        title={tx('Edit')}
                      >
                        <Edit3 className="w-4 h-4" />
                      </button>
                    )}
                    {canDelete && (
                      <button
                        onClick={() => setDeleting(loc)}
                        className="p-1.5 text-slate-500 hover:text-red-600"
                        title={tx('Delete')}
                      >
                        <Trash2 className="w-4 h-4" />
                      </button>
                    )}
                  </td>
                </tr>
              ))}
              {locations.length === 0 && (
                <tr>
                  <td
                    colSpan={5}
                    className="px-4 py-10 text-center text-slate-400"
                  >
                    {tx('No locations yet.')}
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        )}
      </div>

      <ConfirmDialog
        open={deleting !== null}
        title={tx('Delete location')}
        description={deleting ? tx('Delete "{{name}}"? This cannot be undone.', { name: deleting.name }) : undefined}
        confirmLabel={tx('Delete')}
        destructive
        pending={deletePending}
        onConfirm={() => { if (deleting) void remove(deleting); }}
        onOpenChange={(o) => { if (!o) setDeleting(null); }}
      />

      {dialog.open && (
        <LocationDialog
          location={dialog.location}
          onClose={() => setDialog({ open: false })}
          onSaved={() => {
            setDialog({ open: false });
            load();
          }}
        />
      )}
    </div>
  );
}
