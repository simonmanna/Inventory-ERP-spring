import { useEffect } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '@/stores/auth.store';
import { openTicketStream } from '@/features/pos/realtime';

export function usePosTablesStream() {
  const qc = useQueryClient();

  useEffect(() => {
    if (!useAuthStore.getState().accessToken) return;

    // ADR-S097: a one-time ticket per (re)connect instead of the access token in the URL; each connect starts with a
    // fresh snapshot, so a reconnect resyncs on its own. Falls back to the legacy query token on an older API.
    const handle = openTicketStream('/pos/tables/stream', {}, {
      onMessage: (msg: any) => {
        try {
          if (msg.type === 'snapshot' && Array.isArray(msg.tables)) {
            // A bare prefix match on ['pos-tables'] would ALSO overwrite the
            // zone catalog (['pos-tables','zones']) with the tables array —
            // rendering table names ("Table 1", "Bar Counter") on the Zones
            // page until the 30s zone refetch restored them. Target only actual
            // table-list queries: key[0]='pos-tables' and key[1] is the filter
            // object (useTables) — never a string ('zones' | 'stats' | 'detail').
            qc.setQueriesData(
              {
                predicate: (q) =>
                  q.queryKey[0] === 'pos-tables' &&
                  typeof q.queryKey[1] === 'object' &&
                  q.queryKey[1] !== null,
              },
              msg.tables,
            );
            qc.setQueryData(['pos-tables', 'stats'], msg.stats);
          }
        } catch {
          // malformed event — ignore
        }
      },
    });

    return () => handle.close();
  }, [qc]);
}
