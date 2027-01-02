import { useQuery } from '@tanstack/react-query';
import { CloudOff, Cloud } from 'lucide-react';
import { api } from '@/lib/api';
import { dateTime } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { cn } from '@/lib/utils';
import { isBehind, type ServerMode } from './server-mode';

/** Above every page of a read-only online copy: how old the figures are, and that changes are made at the shop. */
export function CopyBanner() {
  const { data } = useQuery({
    queryKey: ['server-mode'],
    queryFn: async () => (await api.get<ServerMode>('/server/mode')).data,
    staleTime: 30_000,
    refetchInterval: (q) => (q.state.data?.readOnly ? 60_000 : 10 * 60_000),
    retry: false,
  });
  if (!data?.readOnly) return null;
  const behind = isBehind(data);
  const Icon = behind ? CloudOff : Cloud;
  return (
    <div
      role={behind ? 'alert' : 'status'}
      className={cn(
        'flex flex-wrap items-center gap-x-3 gap-y-1 border-b px-4 py-2 text-sm',
        behind
          ? 'border-amber-500/30 bg-amber-500/10 text-amber-900 dark:text-amber-200'
          : 'border-border bg-muted text-muted-foreground',
      )}
    >
      <Icon className="h-4 w-4 shrink-0" aria-hidden />
      <span className="min-w-0 flex-1">
        {data.dataAsOf
          ? tx('Online copy. Data as of {date}.').replace('{date}', dateTime(data.dataAsOf))
          : tx('Online copy. It has not received any data yet.')}{' '}
        {behind
          ? tx('The shop is not connected. Changes are possible again when it is back.')
          : tx('Nothing can be changed here.')}
      </span>
    </div>
  );
}
