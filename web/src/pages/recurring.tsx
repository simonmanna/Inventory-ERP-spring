import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { Pause, Play, StopCircle, Plus } from 'lucide-react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { Badge } from '@/components/ui/badge';
import { api } from '@/lib/api';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { dateTime } from '@/lib/format';

interface Recurring {
  id: string;
  name: string;
  documentType: string;
  frequency: string;
  status: 'active' | 'paused' | 'ended';
  nextRunAt: string;
  lastRunAt: string | null;
}

export function RecurringPage() {
  const qc = useQueryClient();
  const list = useQuery<Recurring[]>({
    queryKey: ['recurring'],
    queryFn: async () => (await api.get<Recurring[]>('/recurring')).data,
  });
  const act = useMutation({
    mutationFn: async (vars: { id: string; op: 'pause' | 'resume' | 'end' }) => {
      await api.patch(`/recurring/${vars.id}/${vars.op}`);
    },
    onSuccess: () => {
      notify.success(tx('Updated'));
      qc.invalidateQueries({ queryKey: ['recurring'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-2xl font-semibold">{tx('Recurring Documents')}</h1>
        <Button>
          <Plus className="mr-2 h-4 w-4" />{tx('New Recurring')}
        </Button>
      </div>
      {list.isLoading && <Skeleton className="h-32 w-full" />}
      {list.data && list.data.length === 0 && (
        <Card>
          <CardContent className="p-8 text-center text-sm text-muted-foreground">
            {tx('No recurring templates yet')}
          </CardContent>
        </Card>
      )}
      <div className="grid gap-3 md:grid-cols-2 lg:grid-cols-3">
        {list.data?.map((r) => (
          <Card key={r.id}>
            <CardHeader>
              <div className="flex items-start justify-between">
                <div>
                  <CardTitle className="text-base">{r.name}</CardTitle>
                  <CardDescription className="capitalize">
                    {r.documentType.replace('_', ' ')} · {r.frequency}
                  </CardDescription>
                </div>
                <Badge variant={r.status === 'active' ? 'default' : r.status === 'paused' ? 'secondary' : 'outline'}>
                  {r.status}
                </Badge>
              </div>
            </CardHeader>
            <CardContent className="space-y-3 text-sm">
              <div>
                <div className="text-xs text-muted-foreground">{tx('Next run')}</div>
                <div>{dateTime(r.nextRunAt)}</div>
              </div>
              {r.lastRunAt && (
                <div>
                  <div className="text-xs text-muted-foreground">{tx('Last run')}</div>
                  <div>{dateTime(r.lastRunAt)}</div>
                </div>
              )}
              <div className="flex gap-2 border-t pt-3">
                {r.status === 'active' && (
                  <Button size="sm" variant="outline" onClick={() => act.mutate({ id: r.id, op: 'pause' })}>
                    <Pause className="mr-1 h-3 w-3" />{tx('Pause')}
                  </Button>
                )}
                {r.status === 'paused' && (
                  <Button size="sm" variant="outline" onClick={() => act.mutate({ id: r.id, op: 'resume' })}>
                    <Play className="mr-1 h-3 w-3" />{tx('Resume')}
                  </Button>
                )}
                {r.status !== 'ended' && (
                  <Button size="sm" variant="outline" onClick={() => act.mutate({ id: r.id, op: 'end' })}>
                    <StopCircle className="mr-1 h-3 w-3" />{tx('End')}
                  </Button>
                )}
              </div>
            </CardContent>
          </Card>
        ))}
      </div>
    </div>
  );
}
