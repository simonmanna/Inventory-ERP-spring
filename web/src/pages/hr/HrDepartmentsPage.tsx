import { useMemo, useState } from 'react';
import { Plus, Building2 } from 'lucide-react';
import { useHrDepartments, useCreateHrDepartment, useUpdateHrDepartment, useDeleteHrDepartment } from '@/features/hr/api';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { EmployeePicker, employeeName } from '@/features/hr/EmployeePicker';
import { apiMessage, notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';

export function HrDepartmentsPage() {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<any>(null);
  const [form, setForm] = useState<any>({});
  const { data } = useHrDepartments({ search: search || undefined });
  const create = useCreateHrDepartment();
  const update = useUpdateHrDepartment();
  const remove = useDeleteHrDepartment();

  const rows = useMemo(() => data?.rows ?? [], [data]);

  const openCreate = () => { setEditing(null); setForm({ isActive: true }); setOpen(true); };
  const openEdit = (d: any) => { setEditing(d); setForm({ code: d.code, name: d.name, description: d.description ?? '', managerId: d.managerId ?? '', managerName: employeeName(d.manager), isActive: d.isActive }); setOpen(true); };
  const submit = async () => {
    const { managerName: _shown, ...fields } = form;
    const payload = { ...fields, managerId: form.managerId || null, description: form.description || null };
    try {
      if (editing) await update.mutateAsync({ id: editing.id, dto: payload });
      else await create.mutateAsync(payload);
      setOpen(false);
    } catch (err) {
      notify.error(apiMessage(err, tx('The department could not be saved')));
    }
  };

  return (
    <div className="space-y-4 p-6">
      <div className="flex items-center justify-between">
        <div>
          <h1 className="text-xl font-semibold">{tx('Departments')}</h1>
          <p className="text-sm text-muted-foreground">{tx('Org structure — every employee and position hangs off a department.')}</p>
        </div>
        <Button onClick={openCreate}><Plus className="h-4 w-4" /> {tx('New department')}</Button>
      </div>

      <div className="flex items-center gap-2">
        <input value={search} onChange={(e) => setSearch(e.target.value)} placeholder={tx('Search name or code…')}
          className="w-64 rounded-md border bg-card px-3 py-2 text-sm" />
      </div>

      <Card>
        <CardHeader className="bg-muted/30 border-b rounded-t-lg">
          <CardTitle className="text-sm">{rows.length} {tx('departments')}</CardTitle>
        </CardHeader>
        <CardContent className="p-0">
          <div className="divide-y">
            {rows.length === 0 && <p className="p-6 text-sm text-muted-foreground">{tx('No departments yet.')}</p>}
            {rows.map((d: any) => (
              <div key={d.id} className="flex items-center justify-between px-4 py-3 hover:bg-muted/40">
                <div className="flex items-center gap-3">
                  <Building2 className="h-4 w-4 text-muted-foreground" />
                  <div>
                    <p className="text-sm font-medium">{d.code} · {d.name}</p>
                    <p className="text-xs text-muted-foreground">
                      {d.manager ? tx('Manager: {{firstName}}{{v2}}', { firstName: d.manager.firstName, v2: d.manager.lastName ? ' ' + d.manager.lastName : '' }) : tx('No manager')}
                      {' · '}{d._count?.employees ?? 0} {tx('employees ·')} {d._count?.positions ?? 0} {tx('positions')}
                    </p>
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  {!d.isActive && <Badge variant="outline" className="bg-muted text-muted-foreground">{tx('Inactive')}</Badge>}
                  <button onClick={() => openEdit(d)} className="rounded-md border px-2 py-1 text-xs hover:bg-muted/60">{tx('Edit')}</button>
                  <button onClick={() => { if (confirm(tx('Delete department {{name}}?', { name: d.name }))) remove.mutate(d.id); }}
                    className="rounded-md border px-2 py-1 text-xs text-rose-600 hover:bg-rose-50">{tx('Delete')}</button>
                </div>
              </div>
            ))}
          </div>
        </CardContent>
      </Card>

      <Dialog open={open} onOpenChange={setOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{editing ? tx('Edit department') : tx('New department')}</DialogTitle></DialogHeader>
          <div className="grid gap-3">
            <div className="grid grid-cols-2 gap-3">
              <div>
                <Label>{tx('Code *')}</Label>
                <Input value={form.code ?? ''} onChange={(e) => setForm({ ...form, code: e.target.value })} placeholder={tx('DEPT-001')} />
              </div>
              <div>
                <Label>{tx('Name *')}</Label>
                <Input value={form.name ?? ''} onChange={(e) => setForm({ ...form, name: e.target.value })} />
              </div>
            </div>
            <div>
              <Label>{tx('Description')}</Label>
              <Input value={form.description ?? ''} onChange={(e) => setForm({ ...form, description: e.target.value })} />
            </div>
            <div>
              <Label htmlFor="department-manager">{tx('Manager')}</Label>
              <EmployeePicker
                id="department-manager"
                value={form.managerId ?? ''}
                label={form.managerName}
                clearLabel={tx('None')}
                placeholder={tx('None')}
                onPick={(id, name) => setForm({ ...form, managerId: id, managerName: name })}
              />
            </div>
            <Button onClick={submit} disabled={!form.code || !form.name || create.isPending || update.isPending}>
              {editing ? tx('Save changes') : tx('Create department')}
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
