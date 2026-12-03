import { useEffect, useState } from 'react';
import { useNavigate, useParams } from 'react-router';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { z } from 'zod';
import {
  ChevronRight, ArrowLeft, Save, Calendar, User,
  Package, Repeat,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { Skeleton } from '@/components/ui/skeleton';
import { Textarea } from '@/components/ui/textarea';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { useCreateTask, useUpdateTask, useTask, useTaskAssignees, useTaskBranches } from '@/features/tasks/api';
import { notify } from '@/lib/notify';
import {
  TaskType, TaskPriority, TaskStatus, TaskCategory, TaskArea
} from '@/features/tasks/types';
import { tx } from '@/lib/i18n/tx';

// Simple inline Checkbox component
function Checkbox({ label, checked, onChange }: { label: string; checked: boolean; onChange: (v: boolean) => void }) {
  return (
    <label className="flex items-center gap-2 text-sm cursor-pointer">
      <input type="checkbox" checked={checked} onChange={(e) => onChange(e.target.checked)} className="h-4 w-4 rounded border-gray-300" />
      {label}
    </label>
  );
}

const taskSchema = z.object({
  title: z.string().min(1, tx('Title is required')),
  description: z.string().optional(),
  taskType: z.nativeEnum(TaskType).default(TaskType.ONE_TIME),
  priority: z.nativeEnum(TaskPriority).default(TaskPriority.MEDIUM),
  status: z.nativeEnum(TaskStatus).default(TaskStatus.DRAFT),
  category: z.nativeEnum(TaskCategory).optional().nullable(),
  area: z.nativeEnum(TaskArea).optional().nullable(),
  branchId: z.string().optional().nullable(),
  assignedToId: z.string().optional().nullable(),
  supervisorId: z.string().optional().nullable(),
  dueDate: z.string().optional().nullable(),
  dueTime: z.string().optional().nullable(),
  estimatedMinutes: z.number().optional().nullable(),
  isRecurring: z.boolean().default(false),
  requiresVerification: z.boolean().default(false),
  verificationMethod: z.string().optional().nullable(),
});

type TaskFormData = z.infer<typeof taskSchema>;

const PRIORITY_LABELS: Record<TaskPriority, string> = {
  [TaskPriority.CRITICAL]: tx('Critical'),
  [TaskPriority.HIGH]: tx('High'),
  [TaskPriority.MEDIUM]: tx('Medium'),
  [TaskPriority.LOW]: tx('Low'),
  [TaskPriority.OPTIONAL]: tx('Optional'),
};

const STATUS_LABELS: Record<TaskStatus, string> = {
  [TaskStatus.DRAFT]: tx('Draft'),
  [TaskStatus.PENDING]: tx('Pending'),
  [TaskStatus.ASSIGNED]: tx('Assigned'),
  [TaskStatus.IN_PROGRESS]: tx('In Progress'),
  [TaskStatus.WAITING]: tx('Waiting'),
  [TaskStatus.REVIEW]: tx('Review'),
  [TaskStatus.VERIFIED]: tx('Verified'),
  [TaskStatus.COMPLETED]: tx('Completed'),
  [TaskStatus.CANCELLED]: tx('Cancelled'),
  [TaskStatus.SKIPPED]: tx('Skipped'),
  [TaskStatus.OVERDUE]: tx('Overdue'),
};

const TYPE_LABELS: Record<TaskType, string> = {
  [TaskType.ONE_TIME]: tx('One-Time'),
  [TaskType.RECURRING]: tx('Recurring'),
  [TaskType.SHIFT]: tx('Shift'),
  [TaskType.OPENING]: tx('Opening'),
  [TaskType.CLOSING]: tx('Closing'),
  [TaskType.CLEANING]: tx('Cleaning'),
  [TaskType.MAINTENANCE]: tx('Maintenance'),
  [TaskType.INVENTORY]: tx('Inventory'),
  [TaskType.AUDIT]: tx('Audit'),
  [TaskType.PURCHASE]: tx('Purchase'),
  [TaskType.INCIDENT]: tx('Incident'),
  [TaskType.COMPLIANCE]: tx('Compliance'),
  [TaskType.FOOD_SAFETY]: tx('Food Safety'),
  [TaskType.EQUIPMENT_INSPECTION]: tx('Equipment Inspection'),
  [TaskType.CUSTOM]: tx('Custom'),
};

const CATEGORY_LABELS: Record<TaskCategory, string> = {
  [TaskCategory.OPENING]: tx('Opening'),
  [TaskCategory.CLOSING]: tx('Closing'),
  [TaskCategory.CLEANING]: tx('Cleaning'),
  [TaskCategory.KITCHEN]: tx('Kitchen'),
  [TaskCategory.COFFEE_BAR]: tx('Coffee Bar'),
  [TaskCategory.DINING_AREA]: tx('Dining Area'),
  [TaskCategory.RETAIL_FLOOR]: tx('Retail Floor'),
  [TaskCategory.WAREHOUSE]: tx('Warehouse'),
  [TaskCategory.INVENTORY]: tx('Inventory'),
  [TaskCategory.PURCHASING]: tx('Purchasing'),
  [TaskCategory.ACCOUNTING]: tx('Accounting'),
  [TaskCategory.CASH_MANAGEMENT]: tx('Cash Management'),
  [TaskCategory.SECURITY]: tx('Security'),
  [TaskCategory.MAINTENANCE]: tx('Maintenance'),
  [TaskCategory.EQUIPMENT]: tx('Equipment'),
  [TaskCategory.MARKETING]: tx('Marketing'),
  [TaskCategory.COMPLIANCE]: tx('Compliance'),
  [TaskCategory.AUDIT]: tx('Audit'),
  [TaskCategory.CUSTOMER_SERVICE]: tx('Customer Service'),
  [TaskCategory.CUSTOM]: tx('Custom'),
};

const AREA_LABELS: Record<TaskArea, string> = {
  [TaskArea.KITCHEN]: tx('Kitchen'),
  [TaskArea.COFFEE_STATION]: tx('Coffee Station'),
  [TaskArea.BAR]: tx('Bar'),
  [TaskArea.DINING_AREA]: tx('Dining Area'),
  [TaskArea.RETAIL_FLOOR]: tx('Retail Floor'),
  [TaskArea.WAREHOUSE]: tx('Warehouse'),
  [TaskArea.OFFICE]: tx('Office'),
  [TaskArea.CASHIER]: tx('Cashier'),
  [TaskArea.STORAGE]: tx('Storage'),
  [TaskArea.DELIVERY]: tx('Delivery'),
  [TaskArea.RESTROOM]: tx('Restroom'),
  [TaskArea.PARKING]: tx('Parking'),
  [TaskArea.OTHER]: tx('Other'),
};

const TABS = [
  { id: 'general', label: tx('General'), icon: Package },
  { id: 'scheduling', label: tx('Scheduling'), icon: Calendar },
  { id: 'assignment', label: tx('Assignment'), icon: User },
  { id: 'recurrence', label: tx('Recurrence'), icon: Repeat },
] as const;

export function TaskEditPage() {
  const navigate = useNavigate();
  const { id } = useParams<{ id: string }>();
  const isNew = !id;

  const form = useForm<z.input<typeof taskSchema>, unknown, TaskFormData>({
    resolver: zodResolver(taskSchema),
    defaultValues: {
      title: '',
      description: '',
      taskType: TaskType.ONE_TIME,
      priority: TaskPriority.MEDIUM,
      status: TaskStatus.DRAFT,
      category: null,
      area: null,
      branchId: '',
      assignedToId: '',
      supervisorId: '',
      dueDate: '',
      dueTime: '',
      estimatedMinutes: null,
      isRecurring: false,
      requiresVerification: false,
      verificationMethod: '',
    },
  });

  const [activeTab, setActiveTab] = useState('general');
  const [saving, setSaving] = useState(false);

  const { data: existingTask, isLoading: loadingTask } = useTask(id ?? null);
  const { data: assignees = [], isLoading: loadingAssignees } = useTaskAssignees();
  const { data: branches = [] } = useTaskBranches();
  const createTask = useCreateTask();
  const updateTask = useUpdateTask();

  // Load existing task data
  useEffect(() => {
    if (!isNew && existingTask) {
      form.reset({
        title: existingTask.title,
        description: existingTask.description ?? '',
        taskType: existingTask.taskType,
        priority: existingTask.priority,
        status: existingTask.status,
        category: existingTask.category,
        area: existingTask.area,
        branchId: existingTask.branchId ?? '',
        assignedToId: existingTask.assignedToId ?? '',
        supervisorId: existingTask.supervisorId ?? '',
        dueDate: existingTask.dueDate ? existingTask.dueDate.split('T')[0] : '',
        dueTime: existingTask.dueTime ?? '',
        estimatedMinutes: existingTask.estimatedMinutes,
        isRecurring: existingTask.isRecurring,
        requiresVerification: existingTask.requiresVerification,
        verificationMethod: existingTask.verificationMethod ?? '',
      });
    }
  }, [existingTask, isNew, form]);

  const handleSelectChange = (field: any) => (value: string) => {
    // Convert empty string to null for optional nullable fields
    const finalValue = value === '' ? null : value;
    form.setValue(field, finalValue as any, { shouldValidate: true });
  };

  const onSubmit = form.handleSubmit(async (values) => {
    setSaving(true);
    try {
      // Transform values for API (convert empty strings to null for optional UUID fields)
      const payload = {
        ...values,
        branchId: values.branchId || undefined,
        assignedToId: values.assignedToId || undefined,
        supervisorId: values.supervisorId || undefined,
        category: values.category || undefined,
        area: values.area || undefined,
        dueDate: values.dueDate || undefined,
        dueTime: values.dueTime || undefined,
        verificationMethod: values.verificationMethod || undefined,
      };

      if (isNew) {
        await createTask.mutateAsync(payload);
        notify.success(tx('Task created'));
      } else {
        await updateTask.mutateAsync({ id: id!, ...payload });
        notify.success(tx('Task updated'));
      }
      navigate('/tasks');
    } catch (err: any) {
      notify.error(err?.response?.data?.message ?? tx('Save failed'));
    } finally {
      setSaving(false);
    }
  });

  if (!isNew && loadingTask) {
    return (
      <div className="p-6 space-y-4 min-h-screen">
        <Skeleton className="h-8 w-64" />
        <Skeleton className="h-12 w-full" />
        <Skeleton className="h-96 w-full" />
      </div>
    );
  }

  const title = isNew ? tx('New Task') : existingTask?.title ?? tx('Edit Task');
  const subtitle = isNew
    ? tx('Fill in the details to create a new task.')
    : existingTask?.category ? `Category: ${CATEGORY_LABELS[existingTask.category]}` : tx('Update task details below.');

  const priorityColor: Record<TaskPriority, string> = {
    [TaskPriority.CRITICAL]: 'bg-red-100 text-red-800',
    [TaskPriority.HIGH]: 'bg-orange-100 text-orange-800',
    [TaskPriority.MEDIUM]: 'bg-blue-100 text-blue-800',
    [TaskPriority.LOW]: 'bg-green-100 text-green-800',
    [TaskPriority.OPTIONAL]: 'bg-gray-100 text-gray-800',
  };

  return (
    <div className="flex flex-col h-full">
      {/* Breadcrumb + Header */}
      <div className="px-6 py-4 border-b bg-white shadow-sm">
        <div className="flex items-center gap-1.5 text-xs text-muted-foreground mb-3">
          <button onClick={() => navigate('/tasks')} className="hover:text-primary transition-colors font-medium">
            {tx('Tasks')}
          </button>
          <ChevronRight className="h-3 w-3" />
          <span className="font-semibold">{isNew ? tx('New Task') : existingTask?.title}</span>
        </div>

        <div className="flex items-start justify-between gap-4">
          <div className="flex items-center gap-3">
            <Button variant="ghost" size="icon" onClick={() => navigate('/tasks')} className="h-8 w-8 flex-shrink-0 hover:bg-muted">
              <ArrowLeft className="h-4 w-4" />
            </Button>
            <div className="p-2 bg-primary/10 rounded-lg flex-shrink-0"><Package className="h-5 w-5 text-primary" /></div>
            <div>
              <div className="flex items-center gap-2 flex-wrap">
                <h1 className="text-xl font-bold">{title}</h1>
                {!isNew && existingTask && (
                  <>
                    <code className="text-xs bg-muted px-2 py-0.5 rounded font-mono text-muted-foreground font-semibold">{existingTask.id.slice(0, 8)}</code>
                    <Badge variant={existingTask.isRecurring ? 'default' : 'secondary'} className="text-xs">
                      {existingTask.isRecurring ? tx('Recurring') : tx('One-Time')}
                    </Badge>
                  </>
                )}
              </div>
              <p className="text-sm text-muted-foreground mt-0.5">{subtitle}</p>
            </div>
          </div>

          <div className="flex items-center gap-2 flex-shrink-0">
            <Button variant="outline" size="sm" onClick={() => navigate('/tasks')}>
              {tx('Cancel')}
            </Button>
            <Button size="sm" onClick={onSubmit} disabled={saving}>
              <Save className="h-4 w-4 mr-1.5" />
              {saving ? tx('Saving…') : tx('Save Task')}
            </Button>
          </div>
        </div>
      </div>

      {/* Gradient tab bar */}
      <div className="px-2 py-1 bg-gradient-to-r from-primary to-indigo-600 shadow-lg sticky top-0 z-10 mx-2 mt-1 rounded-xl border border-white/10">
        <Tabs value={activeTab} onValueChange={setActiveTab}>
          <TabsList className="bg-transparent p-0 h-auto gap-2 rounded-none w-full justify-start border-none">
            {TABS.map((tab) => (
              <TabsTrigger key={tab.id} value={tab.id}
                className="relative px-4 py-2 rounded-lg text-sm font-medium text-white/80 hover:bg-white/15 hover:text-white transition-all duration-300 data-[state=active]:bg-white data-[state=active]:text-indigo-600 data-[state=active]:shadow-lg data-[state=active]:font-bold data-[state=active]:scale-105"
              >
                <span className="flex items-center gap-2">
                  <tab.icon className="h-4 w-4" />
                  <span className="hidden sm:inline">{tab.label}</span>
                </span>
              </TabsTrigger>
            ))}
          </TabsList>
        </Tabs>
      </div>

      {/* Tab content */}
      <form onSubmit={onSubmit} className="flex-1 overflow-auto flex flex-col">
        <div className="flex-1 overflow-auto p-6">
          <Tabs value={activeTab} onValueChange={setActiveTab}>
            {/* ── General Tab ── */}
            <TabsContent value="general" className="mt-0 outline-none space-y-6">
              <Card>
                <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
                  <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Basic Information')}</CardTitle>
                </CardHeader>
                <CardContent className="px-5 py-4 space-y-4">
                  <div className="grid grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <Label htmlFor="title" className="text-sm font-medium">{tx('Title *')}</Label>
                      <Input id="title" {...form.register('title')} placeholder={tx('Enter task title')} />
                      {form.formState.errors.title && (
                        <p className="text-sm text-red-500">{form.formState.errors.title.message}</p>
                      )}
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="taskType" className="text-sm font-medium">{tx('Task Type')}</Label>
                      <Select onValueChange={handleSelectChange('taskType')} defaultValue={form.watch('taskType')}>
                        <SelectTrigger>
                          <SelectValue placeholder={tx('Select type')} />
                        </SelectTrigger>
                        <SelectContent>
                          {Object.entries(TYPE_LABELS).map(([value, label]) => (
                            <SelectItem key={value} value={value}>{label}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                  </div>

                  <div className="space-y-1.5">
                    <Label htmlFor="description" className="text-sm font-medium">{tx('Description')}</Label>
                    <Textarea id="description" {...form.register('description')} rows={3} placeholder={tx('Task description (optional)')} />
                  </div>

                  <div className="grid grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <Label htmlFor="priority" className="text-sm font-medium">{tx('Priority')}</Label>
                      <Select onValueChange={handleSelectChange('priority')} defaultValue={form.watch('priority')}>
                        <SelectTrigger>
                          <SelectValue placeholder={tx('Select priority')} />
                        </SelectTrigger>
                        <SelectContent>
                          {Object.entries(PRIORITY_LABELS).map(([value, label]) => (
                            <SelectItem key={value} value={value}>
                              <div className="flex items-center gap-2">
                                <Badge className={priorityColor[value as TaskPriority]} variant="outline">{label}</Badge>
                              </div>
                            </SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="status" className="text-sm font-medium">{tx('Status')}</Label>
                      <Select onValueChange={handleSelectChange('status')} defaultValue={form.watch('status')}>
                        <SelectTrigger>
                          <SelectValue placeholder={tx('Select status')} />
                        </SelectTrigger>
                        <SelectContent>
                          {Object.entries(STATUS_LABELS).map(([value, label]) => (
                            <SelectItem key={value} value={value}>{label}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                  </div>

                  <div className="grid grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <Label htmlFor="category" className="text-sm font-medium">{tx('Category')}</Label>
                      <Select onValueChange={handleSelectChange('category')} defaultValue={(form.watch('category') as string | undefined) ?? ''}>
                        <SelectTrigger>
                          <SelectValue placeholder={tx('Select category')} />
                        </SelectTrigger>
                        <SelectContent>
                          <SelectItem value="">{tx('None')}</SelectItem>
                          {Object.entries(CATEGORY_LABELS).map(([value, label]) => (
                            <SelectItem key={value} value={value}>{label}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="area" className="text-sm font-medium">{tx('Area')}</Label>
                      <Select onValueChange={handleSelectChange('area')} defaultValue={(form.watch('area') as string | undefined) ?? ''}>
                        <SelectTrigger>
                          <SelectValue placeholder={tx('Select area')} />
                        </SelectTrigger>
                        <SelectContent>
                          <SelectItem value="">{tx('None')}</SelectItem>
                          {Object.entries(AREA_LABELS).map(([value, label]) => (
                            <SelectItem key={value} value={value}>{label}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                  </div>
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── Scheduling Tab ── */}
            <TabsContent value="scheduling" className="mt-0 outline-none space-y-6">
              <Card>
                <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
                  <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Due Date & Time')}</CardTitle>
                </CardHeader>
                <CardContent className="px-5 py-4 space-y-4">
                  <div className="grid grid-cols-3 gap-4">
                    <div className="space-y-1.5">
                      <Label htmlFor="dueDate" className="text-sm font-medium">{tx('Due Date')}</Label>
                      <Input id="dueDate" type="date" {...form.register('dueDate')} />
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="dueTime" className="text-sm font-medium">{tx('Due Time')}</Label>
                      <Input id="dueTime" type="time" {...form.register('dueTime')} />
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="estimatedMinutes" className="text-sm font-medium">{tx('Estimated Duration (minutes)')}</Label>
                      <Input id="estimatedMinutes" type="number" min="0" step="5" {...form.register('estimatedMinutes', { valueAsNumber: true })} placeholder="e.g., 30" />
                    </div>
                  </div>
                </CardContent>
              </Card>

              <Card>
                <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
                  <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Verification')}</CardTitle>
                </CardHeader>
                <CardContent className="px-5 py-4 space-y-4">
                  <div className="flex items-center gap-4">
                    <Checkbox
                      label={tx('Requires Verification')}
                      checked={form.watch('requiresVerification') ?? false}
                      onChange={(checked) => form.setValue('requiresVerification', checked, { shouldValidate: true })}
                    />
                  </div>

                  {form.watch('requiresVerification') && (
                    <div className="space-y-1.5 ml-6">
                      <Label htmlFor="verificationMethod" className="text-sm font-medium">{tx('Verification Method')}</Label>
                      <Input id="verificationMethod" {...form.register('verificationMethod')} placeholder={tx('e.g., Photo, Signature, QR Code')} />
                    </div>
                  )}
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── Assignment Tab ── */}
            <TabsContent value="assignment" className="mt-0 outline-none space-y-6">
              <Card>
                <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
                  <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Assignment')}</CardTitle>
                </CardHeader>
                <CardContent className="px-5 py-4 space-y-4">
                  <div className="grid grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <Label htmlFor="assignedToId" className="text-sm font-medium">{tx('Assign To')}</Label>
                      <Select
                        onValueChange={(value) => {
                          handleSelectChange('assignedToId')(value);
                          // Picking an assignee moves a draft/pending task into
                          // the Assigned column so it doesn't linger in To Do.
                          const status = form.getValues('status');
                          if (value && (status === TaskStatus.DRAFT || status === TaskStatus.PENDING)) {
                            form.setValue('status', TaskStatus.ASSIGNED, { shouldValidate: true });
                          }
                        }}
                        defaultValue={form.watch('assignedToId') ?? ''}
                      >
                        <SelectTrigger>
                          <SelectValue placeholder={loadingAssignees ? tx('Loading users…') : tx('Select user')} />
                        </SelectTrigger>
                        <SelectContent>
                          <SelectItem value="">{tx('Unassigned')}</SelectItem>
                          {assignees.map((u) => (
                            <SelectItem key={u.id} value={u.id}>{u.name}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                      {assignees.length > 0 && form.watch('assignedToId') && (
                        <p className="text-xs text-muted-foreground">
                          {assignees.find((u) => u.id === form.watch('assignedToId'))?.email}
                        </p>
                      )}
                    </div>
                    <div className="space-y-1.5">
                      <Label htmlFor="supervisorId" className="text-sm font-medium">{tx('Supervisor')}</Label>
                      <Select onValueChange={handleSelectChange('supervisorId')} defaultValue={form.watch('supervisorId') ?? ''}>
                        <SelectTrigger>
                          <SelectValue placeholder={loadingAssignees ? tx('Loading users…') : tx('Select supervisor')} />
                        </SelectTrigger>
                        <SelectContent>
                          <SelectItem value="">{tx('None')}</SelectItem>
                          {assignees.map((u) => (
                            <SelectItem key={u.id} value={u.id}>{u.name}</SelectItem>
                          ))}
                        </SelectContent>
                      </Select>
                    </div>
                  </div>

                  <div className="space-y-1.5">
                    <Label htmlFor="branchId" className="text-sm font-medium">{tx('Branch')}</Label>
                    <Select onValueChange={handleSelectChange('branchId')} defaultValue={form.watch('branchId') ?? ''}>
                      <SelectTrigger>
                        <SelectValue placeholder={tx('Select branch')} />
                      </SelectTrigger>
                      <SelectContent>
                        <SelectItem value="">{tx('All branches')}</SelectItem>
                        {branches.map((b) => (
                          <SelectItem key={b.id} value={b.id}>{b.name}</SelectItem>
                        ))}
                      </SelectContent>
                    </Select>
                  </div>
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── Recurrence Tab ── */}
            <TabsContent value="recurrence" className="mt-0 outline-none space-y-6">
              <Card>
                <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg">
                  <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">{tx('Recurring Task Settings')}</CardTitle>
                </CardHeader>
                <CardContent className="px-5 py-4 space-y-4">
                  <div className="flex items-center gap-4">
                    <Checkbox
                      label={tx('This is a recurring task')}
                      checked={form.watch('isRecurring') ?? false}
                      onChange={(checked) => form.setValue('isRecurring', checked, { shouldValidate: true })}
                    />
                  </div>

                  {form.watch('isRecurring') && (
                    <div className="space-y-4 ml-6 border-l-2 border-muted pl-4">
                      <div className="grid grid-cols-2 gap-4">
                        <div className="space-y-1.5">
                          <Label htmlFor="taskType" className="text-sm font-medium">{tx('Recurring Task Type')}</Label>
                          <Select onValueChange={handleSelectChange('taskType')} defaultValue={form.watch('taskType')}>
                            <SelectTrigger>
                              <SelectValue placeholder={tx('Select type')} />
                            </SelectTrigger>
                            <SelectContent>
                              <SelectItem value={TaskType.RECURRING}>{tx('Recurring')}</SelectItem>
                              <SelectItem value={TaskType.SHIFT}>{tx('Shift')}</SelectItem>
                              <SelectItem value={TaskType.OPENING}>{tx('Opening')}</SelectItem>
                              <SelectItem value={TaskType.CLOSING}>{tx('Closing')}</SelectItem>
                              <SelectItem value={TaskType.CLEANING}>{tx('Cleaning')}</SelectItem>
                              <SelectItem value={TaskType.MAINTENANCE}>{tx('Maintenance')}</SelectItem>
                              <SelectItem value={TaskType.INVENTORY}>{tx('Inventory')}</SelectItem>
                              <SelectItem value={TaskType.AUDIT}>{tx('Audit')}</SelectItem>
                            </SelectContent>
                          </Select>
                        </div>
                      </div>
                    </div>
                  )}
                </CardContent>
              </Card>
            </TabsContent>
          </Tabs>
        </div>
      </form>
    </div>
  );
}