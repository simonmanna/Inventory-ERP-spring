import { useState } from 'react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import { Edit, Plus, Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import {
  Select,
  SelectTrigger,
  SelectValue,
  SelectContent,
  SelectItem,
} from '@/components/ui/select';
import {
  Dialog,
  DialogContent,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogDescription,
} from '@/components/ui/dialog';
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from '@/components/ui/alert-dialog';
import {
  Tabs,
  TabsList,
  TabsTrigger,
} from '@/components/ui/tabs';
import { DataTable, type Column } from '@/components/data-table';
import {
  useCostCenters,
  useCreateCostCenter,
  useUpdateCostCenter,
  useDeleteCostCenter,
  type CostCenter,
} from '@/features/accounting/api';
import { tx } from '@/lib/i18n/tx';

type TabValue = 'all' | 'cost' | 'profit';

const TAB_OPTIONS: { value: TabValue; label: string }[] = [
  { value: 'all', label: tx('All') },
  { value: 'cost', label: tx('Cost Centers') },
  { value: 'profit', label: tx('Profit Centers') },
];

const TYPE_LABELS: Record<string, string> = {
  cost: tx('Cost'),
  profit: tx('Profit'),
};

const formSchema = z.object({
  code: z.string().min(1, tx('Code is required')),
  name: z.string().min(1, tx('Name is required')),
  type: z.enum(['cost', 'profit'], { error: (iss) => (iss.input === undefined ? 'Type is required' : undefined) }),
  parentId: z.string().optional(),
  category: z.enum(['department', 'branch', 'project', 'warehouse', 'shipment', 'vehicle', 'other']).optional(),
  description: z.string().optional(),
  validFrom: z.string().optional(),
  validTo: z.string().optional(),
  isActive: z.boolean().optional(),
});

const CATEGORY_LABELS: Record<string, string> = {
  department: tx('Department'),
  branch: tx('Branch'),
  project: tx('Project'),
  warehouse: tx('Warehouse'),
  shipment: tx('Shipment'),
  vehicle: tx('Vehicle'),
  other: tx('Other'),
};

const EMPTY_FORM = { code: '', name: '', type: 'cost' as const, parentId: '', category: 'department' as const, description: '', validFrom: '', validTo: '', isActive: true };

type FormValues = z.infer<typeof formSchema>;

function CostCentersPage() {
  const [tab, setTab] = useState<TabValue>('all');
  const [page, setPage] = useState(1);
  const [dialogOpen, setDialogOpen] = useState(false);
  const [editing, setEditing] = useState<CostCenter | null>(null);
  const [deleting, setDeleting] = useState<CostCenter | null>(null);

  const typeParam = tab === 'all' ? undefined : tab;
  const { data, isLoading } = useCostCenters({ page, type: typeParam });
  const { data: everything } = useCostCenters({ page: 1 });
  const allCenters = everything?.data ?? [];
  const createCenter = useCreateCostCenter();
  const updateCenter = useUpdateCostCenter();
  const deleteCenter = useDeleteCostCenter();

  const isEdit = !!editing;

  const form = useForm<z.input<typeof formSchema>, unknown, FormValues>({
    resolver: zodResolver(formSchema),
    defaultValues: EMPTY_FORM,
  });

  function handleOpenCreate() {
    setEditing(null);
    form.reset(EMPTY_FORM);
    setDialogOpen(true);
  }

  function handleOpenEdit(center: CostCenter) {
    setEditing(center);
    form.reset({
      code: center.code,
      name: center.name,
      type: center.type as 'cost' | 'profit',
      parentId: center.parentId ?? '',
      category: (center.category ?? 'department') as FormValues['category'],
      description: center.description ?? '',
      validFrom: center.validFrom ? String(center.validFrom).slice(0, 10) : '',
      validTo: center.validTo ? String(center.validTo).slice(0, 10) : '',
      isActive: center.isActive,
    });
    setDialogOpen(true);
  }

  function handleTabChange(value: string) {
    setTab(value as TabValue);
    setPage(1);
  }

  async function onSubmit(values: FormValues) {
    const body = {
      ...values,
      parentId: values.parentId || null,
      description: values.description || null,
      validFrom: values.validFrom || null,
      validTo: values.validTo || null,
    };
    try {
      if (isEdit && editing) {
        await updateCenter.mutateAsync({ id: editing.id, ...body } as any);
      } else {
        await createCenter.mutateAsync(body as any);
      }
      setDialogOpen(false);
    } catch {
      /* toast handled in mutation */
    }
  }

  async function handleConfirmDelete() {
    if (!deleting) return;
    try {
      await deleteCenter.mutateAsync(deleting.id);
    } catch {
      /* toast handled in mutation */
    }
    setDeleting(null);
  }

  const isPending = createCenter.isPending || updateCenter.isPending;
  const centers = data?.data ?? [];
  const meta = data?.meta;

  const columns: Column<CostCenter>[] = [
    {
      key: 'code',
      header: tx('Code'),
      render: (c) => <span className="font-mono text-sm font-medium">{c.code}</span>,
    },
    {
      key: 'name',
      header: tx('Name'),
      render: (c) => (
        <span>
          {c.name}
          {c.parentId && <span className="ml-2 text-xs text-muted-foreground">↳ {allCenters.find((p) => p.id === c.parentId)?.code ?? ''}</span>}
        </span>
      ),
    },
    {
      key: 'category',
      header: tx('Category'),
      render: (c) => <Badge variant="outline">{CATEGORY_LABELS[c.category ?? 'department'] ?? c.category}</Badge>,
    },
    {
      key: 'type',
      header: tx('Type'),
      render: (c) => (
        <Badge variant={c.type === 'profit' ? 'default' : 'secondary'}>
          {TYPE_LABELS[c.type] ?? c.type}
        </Badge>
      ),
    },
    {
      key: 'isActive',
      header: tx('Status'),
      render: (c) => (
        c.isActive
          ? <Badge variant="default" className="bg-emerald-100 text-emerald-700 border-emerald-200 hover:bg-emerald-100">{tx('Active')}</Badge>
          : <Badge variant="secondary" className="bg-slate-100 text-slate-500 border-slate-200">{tx('Inactive')}</Badge>
      ),
    },
    {
      key: 'actions',
      header: '',
      className: 'text-right',
      render: (c) => (
        <div className="flex justify-end gap-1">
          <Button
            variant="ghost"
            size="icon"
            className="h-8 w-8"
            onClick={() => handleOpenEdit(c)}
          >
            <Edit className="h-4 w-4" />
          </Button>
          <Button
            variant="ghost"
            size="icon"
            className="h-8 w-8 text-destructive hover:text-destructive"
            onClick={() => setDeleting(c)}
          >
            <Trash2 className="h-4 w-4" />
          </Button>
        </div>
      ),
    },
  ];

  return (
    <div className="space-y-4">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div className="border-l-4 border-[#3b82f6] pl-4 space-y-1">
          <h1 className="text-3xl font-bold tracking-tight text-gray-900">
            {tx('Cost & Profit Centers')}
          </h1>
          <p className="text-sm text-gray-500">
            {tx('Manage cost and profit centers used to track performance by department or business unit.')}
          </p>
        </div>
        <Button onClick={handleOpenCreate} className="gap-1.5">
          <Plus className="h-4 w-4" /> {tx('Create Center')}
        </Button>
      </div>

      {/* Tabs */}
      <Tabs value={tab} onValueChange={handleTabChange}>
        <TabsList>
          {TAB_OPTIONS.map((opt) => (
            <TabsTrigger key={opt.value} value={opt.value}>
              {opt.label}
            </TabsTrigger>
          ))}
        </TabsList>
      </Tabs>

      {/* Table */}
      <DataTable
        columns={columns}
        data={centers}
        loading={isLoading}
        getRowId={(c) => c.id}
        emptyMessage={tx('No cost or profit centers found.')}
      />

      {/* Pagination */}
      {meta && (
        <div className="flex items-center justify-between rounded-lg border border-gray-200 bg-white p-4 shadow-sm">
          <div className="text-sm text-gray-600">
            {tx('Showing')}{' '}
            <span className="font-medium text-gray-800">
              {(page - 1) * meta.pageSize + 1}
            </span>{' '}
            {tx('to')}{' '}
            <span className="font-medium text-gray-800">
              {Math.min(page * meta.pageSize, meta.total)}
            </span>{' '}
            {tx('of')}{' '}
            <span className="font-medium text-gray-800">{meta.total}</span> {tx('centers')}
          </div>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1 || isLoading}
              onClick={() => setPage((p) => p - 1)}
              className="border-gray-300"
            >
              {tx('Previous')}
            </Button>
            <span className="text-sm text-gray-600">
              {tx('Page')} {page} {tx('of')} {meta.totalPages}
            </span>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= meta.totalPages || isLoading}
              onClick={() => setPage((p) => p + 1)}
              className="border-gray-300"
            >
              {tx('Next')}
            </Button>
          </div>
        </div>
      )}

      {/* Create / Edit Dialog */}
      <Dialog open={dialogOpen} onOpenChange={setDialogOpen}>
        <DialogContent className="max-w-md">
          <DialogHeader>
            <DialogTitle>{isEdit ? tx('Edit Center') : tx('Create Center')}</DialogTitle>
            <DialogDescription>
              {isEdit
                ? tx('Update the code, name, or type of this cost/profit center.')
                : tx('Add a new cost or profit center to track performance.')}
            </DialogDescription>
          </DialogHeader>
          <form onSubmit={form.handleSubmit(onSubmit)} className="space-y-4">
            <div className="space-y-2">
              <Label htmlFor="code">{tx('Code')}</Label>
              <Input id="code" placeholder={tx('e.g. CC-001')} {...form.register('code')} />
              {form.formState.errors.code && (
                <p className="text-sm text-destructive">{form.formState.errors.code.message}</p>
              )}
            </div>
            <div className="space-y-2">
              <Label htmlFor="name">{tx('Name')}</Label>
              <Input id="name" placeholder={tx('e.g. Kitchen Operations')} {...form.register('name')} />
              {form.formState.errors.name && (
                <p className="text-sm text-destructive">{form.formState.errors.name.message}</p>
              )}
            </div>
            <div className="space-y-2">
              <Label htmlFor="type">{tx('Type')}</Label>
              <Select
                value={form.watch('type')}
                onValueChange={(v) => form.setValue('type', v as 'cost' | 'profit', { shouldValidate: true })}
              >
                <SelectTrigger id="type">
                  <SelectValue placeholder={tx('Select type')} />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="cost">{tx('Cost Center')}</SelectItem>
                  <SelectItem value="profit">{tx('Profit Center')}</SelectItem>
                </SelectContent>
              </Select>
              {form.formState.errors.type && (
                <p className="text-sm text-destructive">{form.formState.errors.type.message}</p>
              )}
            </div>
            <div className="grid grid-cols-2 gap-3">
              <div className="space-y-2">
                <Label htmlFor="parentId">{tx('Parent')}</Label>
                <select id="parentId" className="w-full rounded-md border p-2 text-sm" {...form.register('parentId')}>
                  <option value="">{tx('None (top level)')}</option>
                  {allCenters.filter((c) => c.id !== editing?.id).map((c) => <option key={c.id} value={c.id}>{c.code} · {c.name}</option>)}
                </select>
              </div>
              <div className="space-y-2">
                <Label htmlFor="category">{tx('Category')}</Label>
                <select id="category" className="w-full rounded-md border p-2 text-sm" {...form.register('category')}>
                  {Object.entries(CATEGORY_LABELS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
                </select>
              </div>
              <div className="space-y-2">
                <Label htmlFor="validFrom">{tx('Valid from')}</Label>
                <Input id="validFrom" type="date" {...form.register('validFrom')} />
              </div>
              <div className="space-y-2">
                <Label htmlFor="validTo">{tx('Valid to')}</Label>
                <Input id="validTo" type="date" {...form.register('validTo')} />
              </div>
            </div>
            <div className="space-y-2">
              <Label htmlFor="description">{tx('Description')}</Label>
              <Input id="description" {...form.register('description')} />
            </div>
            {isEdit && (
              <label className="flex items-center gap-2 text-sm">
                <input type="checkbox" {...form.register('isActive')} /> {tx('Active (inactive centres are refused on new postings)')}
              </label>
            )}
            <DialogFooter>
              <Button type="button" variant="outline" onClick={() => setDialogOpen(false)}>
                {tx('Cancel')}
              </Button>
              <Button type="submit" disabled={isPending}>
                {isPending ? tx('Saving…') : isEdit ? tx('Save changes') : tx('Create center')}
              </Button>
            </DialogFooter>
          </form>
        </DialogContent>
      </Dialog>

      {/* Delete Confirmation */}
      <AlertDialog open={!!deleting} onOpenChange={(open) => !open && setDeleting(null)}>
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>{tx('Delete Center')}</AlertDialogTitle>
            <AlertDialogDescription>
              {tx('Are you sure you want to delete')}{' '}
              <span className="font-medium">{deleting?.code} — {deleting?.name}</span>{tx('? This action cannot be undone.')}
            </AlertDialogDescription>
          </AlertDialogHeader>
          <AlertDialogFooter>
            <AlertDialogCancel>{tx('Cancel')}</AlertDialogCancel>
            <AlertDialogAction
              onClick={handleConfirmDelete}
              disabled={deleteCenter.isPending}
              className="bg-destructive text-destructive-foreground hover:bg-destructive/90"
            >
              {deleteCenter.isPending ? tx('Deleting…') : tx('Delete')}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </div>
  );
}

export default CostCentersPage;
export { CostCentersPage };
