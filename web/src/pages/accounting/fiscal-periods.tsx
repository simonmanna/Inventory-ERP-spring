import { useState } from 'react';
import { ChevronRight, Plus, Lock, Unlock, RotateCcw } from 'lucide-react';
import { useNavigate } from 'react-router-dom';
import { format } from 'date-fns';
import { PERMISSIONS } from '@erp/shared';
import { useAuthStore } from '@/stores/auth.store';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Skeleton } from '@/components/ui/skeleton';
import {
  useFiscalPeriods,
  useCreateFiscalPeriod,
  useClosePeriod,
  useReopenPeriod,
  useLockPeriod,
  type FiscalPeriod,
} from '@/features/accounting/api';
import { wallDay } from '@/lib/format';
import { cn } from '@/lib/utils';
import { tx } from '@/lib/i18n/tx';
import { PeriodControlsCard } from './period-controls-card';

const STATUS_BADGE: Record<FiscalPeriod['status'], { label: string; className: string }> = {
  open: { label: tx('Open'), className: 'bg-emerald-100 text-emerald-700 hover:bg-emerald-100' },
  closed: { label: tx('Closed'), className: 'bg-amber-100 text-amber-700 hover:bg-amber-100' },
  locked: { label: tx('Locked'), className: 'bg-slate-100 text-slate-600 hover:bg-slate-100' },
};

function FiscalPeriodsPage() {
  const navigate = useNavigate();
  // Same permissions the backend enforces (FiscalPeriodController / PeriodCloseController).
  const has = useAuthStore((s) => s.hasPermission);
  const canCreate = has(PERMISSIONS.fiscalPeriod.create);
  // Wave C (C5): closing and locking have their own permissions
  const canClose = has(PERMISSIONS.fiscalPeriod.close);
  const canLock = has(PERMISSIONS.fiscalPeriod.lock);
  const canReopen = has(PERMISSIONS.fiscalPeriod.reopen);
  const [page, setPage] = useState(1);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [startDate, setStartDate] = useState('');
  const [endDate, setEndDate] = useState('');

  const { data, isLoading } = useFiscalPeriods({ page });
  const createMutation = useCreateFiscalPeriod();
  const closeMutation = useClosePeriod();
  const reopenMutation = useReopenPeriod();
  const lockMutation = useLockPeriod();

  const periods = data?.data ?? [];
  const meta = data?.meta;

  function handleCreate() {
    if (!name || !startDate || !endDate) return;
    createMutation.mutate(
      { name, startDate, endDate },
      {
        onSuccess: () => {
          setCreateOpen(false);
          setName('');
          setStartDate('');
          setEndDate('');
        },
      },
    );
  }

  function handleClose(id: string) {
    closeMutation.mutate(id);
  }

  function handleReopen(id: string) {
    reopenMutation.mutate(id);
  }

  function handleLock(id: string) {
    lockMutation.mutate(id);
  }

  return (
    <div className="space-y-4">
      {/* Breadcrumb */}
      <nav className="flex items-center gap-1.5 text-[11px] text-muted-foreground py-1">
        <button
          onClick={() => navigate('/accounts')}
          className="hover:text-foreground transition-colors"
        >
          {tx('Accounting')}
        </button>
        <ChevronRight className="h-3 w-3" />
        <span className="text-foreground font-medium truncate max-w-[300px]">{tx('Fiscal Periods')}</span>
      </nav>

      {/* Header */}
      <div className="flex items-center justify-between">
        <div className="border-l-4 border-[#3b82f6] pl-4 space-y-1">
          <h1 className="text-3xl font-bold tracking-tight text-gray-900">{tx('Fiscal Periods')}</h1>
          <p className="text-sm text-gray-500">
            {tx('Manage accounting periods — open, close, and lock periods to control posting windows.')}
          </p>
        </div>
        {canCreate && (
          <Button onClick={() => setCreateOpen(true)} className="gap-1.5">
            <Plus className="h-4 w-4" /> {tx('Create Period')}
          </Button>
        )}
      </div>

      {/* Books lock date, required periods, next year's periods, furthest date ahead (finance audit B1) */}
      <PeriodControlsCard />

      {/* Table */}
      <Card>
        <CardHeader className="pb-2 pt-4 px-5 bg-muted/30 border-b rounded-t-lg flex-row items-center justify-between">
          <CardTitle className="text-xs font-bold text-muted-foreground uppercase tracking-wider">
            {tx('Periods')}
          </CardTitle>
          {!isLoading && meta && (
            <span className="text-[10px] text-muted-foreground">
              {meta.total} {tx('period')}{meta.total !== 1 ? 's' : ''}
            </span>
          )}
        </CardHeader>
        <CardContent className="p-0">
          <Table>
            <TableHeader>
              <TableRow className="bg-muted/30">
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">
                  {tx('Name')}
                </TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">
                  {tx('Start Date')}
                </TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">
                  {tx('End Date')}
                </TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase">
                  {tx('Status')}
                </TableHead>
                <TableHead className="text-[10px] font-bold text-muted-foreground uppercase text-right">
                  {tx('Actions')}
                </TableHead>
              </TableRow>
            </TableHeader>
            <TableBody>
              {isLoading ? (
                Array.from({ length: 8 }).map((_, i) => (
                  <TableRow key={`s-${i}`}>
                    {Array.from({ length: 5 }).map((_, j) => (
                      <TableCell key={j}>
                        <Skeleton className="h-4 w-full" />
                      </TableCell>
                    ))}
                  </TableRow>
                ))
              ) : periods.length === 0 ? (
                <TableRow>
                  <TableCell
                    colSpan={5}
                    className="text-center py-12 text-muted-foreground"
                  >
                    <div className="flex flex-col items-center gap-1">
                      <Lock className="h-8 w-8 opacity-30" />
                      <p className="font-medium text-sm">{tx('No fiscal periods found')}</p>
                      <p className="text-xs">
                        {tx('Create your first accounting period to get started.')}
                      </p>
                    </div>
                  </TableCell>
                </TableRow>
              ) : (
                periods.map((p) => {
                  const badge = STATUS_BADGE[p.status];
                  return (
                    <TableRow key={p.id} className="hover:bg-muted/20">
                      <TableCell className="text-xs font-medium">{p.name}</TableCell>
                      <TableCell className="text-xs text-muted-foreground whitespace-nowrap">
                        {format(wallDay(p.startDate), 'MMM d, yyyy')}
                      </TableCell>
                      <TableCell className="text-xs text-muted-foreground whitespace-nowrap">
                        {format(wallDay(p.endDate), 'MMM d, yyyy')}
                      </TableCell>
                      <TableCell>
                        <Badge className={cn('text-[10px] font-semibold px-2 py-0.5', badge.className)}>
                          {badge.label}
                        </Badge>
                      </TableCell>
                      <TableCell className="text-right">
                        <div className="flex justify-end gap-1">
                          <Button
                            variant="outline"
                            size="sm"
                            className="h-7 text-[10px]"
                            onClick={() => navigate(`/fiscal-periods/${p.id}/checklist`)}
                          >
                            {tx('Checklist')}
                          </Button>
                          {p.status === 'open' && canClose && (
                            <Button
                              variant="outline"
                              size="sm"
                              className="h-7 text-[10px] gap-1 border-amber-300 text-amber-700 hover:bg-amber-50"
                              onClick={() => handleClose(p.id)}
                              disabled={closeMutation.isPending}
                            >
                              <Lock className="h-3 w-3" /> {tx('Close')}
                            </Button>
                          )}
                          {p.status === 'closed' && (
                            <>
                              {canReopen && (
                              <Button
                                variant="outline"
                                size="sm"
                                className="h-7 text-[10px] gap-1 border-emerald-300 text-emerald-700 hover:bg-emerald-50"
                                onClick={() => handleReopen(p.id)}
                                disabled={reopenMutation.isPending}
                              >
                                <RotateCcw className="h-3 w-3" /> {tx('Reopen')}
                              </Button>
                              )}
                              {canLock && (
                              <Button
                                variant="outline"
                                size="sm"
                                className="h-7 text-[10px] gap-1 border-slate-300 text-slate-600 hover:bg-slate-50"
                                onClick={() => handleLock(p.id)}
                                disabled={lockMutation.isPending}
                              >
                                <Unlock className="h-3 w-3" /> {tx('Lock')}
                              </Button>
                              )}
                            </>
                          )}
                          {p.status === 'locked' && (
                            <span className="text-[10px] text-muted-foreground italic px-2">
                              {tx('No actions')}
                            </span>
                          )}
                        </div>
                      </TableCell>
                    </TableRow>
                  );
                })
              )}
            </TableBody>
          </Table>
        </CardContent>
      </Card>

      {/* Pagination */}
      {meta && meta.totalPages > 1 && (
        <div className="flex items-center justify-between text-sm text-muted-foreground">
          <span>{meta.total} {tx('total periods')}</span>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => p - 1)}
            >
              {tx('Previous')}
            </Button>
            <span className="text-xs font-medium">
              {tx('Page')} {meta.page} {tx('of')} {meta.totalPages}
            </span>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= meta.totalPages}
              onClick={() => setPage((p) => p + 1)}
            >
              {tx('Next')}
            </Button>
          </div>
        </div>
      )}

      {/* Create Period Dialog */}
      <Dialog open={createOpen} onOpenChange={setCreateOpen}>
        <DialogContent className="max-w-md">
          <DialogHeader>
            <DialogTitle>{tx('Create Fiscal Period')}</DialogTitle>
            <DialogDescription>
              {tx('Define a new accounting period. Once created, transactions can be posted within the date range.')}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-4 py-2">
            <div className="space-y-2">
              <Label htmlFor="name">{tx('Period Name')}</Label>
              <Input
                id="name"
                placeholder={tx('e.g. Q1 2026, January 2026')}
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </div>
            <div className="grid grid-cols-2 gap-4">
              <div className="space-y-2">
                <Label htmlFor="startDate">{tx('Start Date')}</Label>
                <Input
                  id="startDate"
                  type="date"
                  value={startDate}
                  onChange={(e) => setStartDate(e.target.value)}
                />
              </div>
              <div className="space-y-2">
                <Label htmlFor="endDate">{tx('End Date')}</Label>
                <Input
                  id="endDate"
                  type="date"
                  value={endDate}
                  onChange={(e) => setEndDate(e.target.value)}
                />
              </div>
            </div>
          </div>
          <DialogFooter>
            <Button
              variant="outline"
              onClick={() => {
                setCreateOpen(false);
                setName('');
                setStartDate('');
                setEndDate('');
              }}
            >
              {tx('Cancel')}
            </Button>
            <Button
              onClick={handleCreate}
              disabled={!name || !startDate || !endDate || createMutation.isPending}
            >
              {createMutation.isPending ? tx('Creating…') : tx('Create Period')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

export default FiscalPeriodsPage;
