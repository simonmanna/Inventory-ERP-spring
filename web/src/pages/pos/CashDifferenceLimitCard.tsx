import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Button } from '@/components/ui/button';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { CASH_DIFFERENCE_LIMIT_KEY, cashDifferenceLimit } from '@/features/pos/cash-difference-limit';
import { api } from '@/lib/api';
import { apiErrorMessage } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';

const GROUP = ['settings-effective', 'accounting'] as const;

/** From which cash difference a manager must approve the end of a shift. One amount per company, saved on its own. */
export function CashDifferenceLimitCard() {
  const qc = useQueryClient();
  const currency = useAuthStore((s) => s.organization?.currencyCode ?? '');
  const { data } = useQuery<Array<{ key: string; value: unknown }>>({
    queryKey: GROUP,
    queryFn: async () => (await api.get('/settings/effective?group=accounting')).data,
  });
  const saved = data?.find((s) => s.key === CASH_DIFFERENCE_LIMIT_KEY)?.value;
  const [typed, setTyped] = useState(saved == null ? '' : String(saved));
  useEffect(() => { if (saved != null) setTyped(String(saved)); }, [saved]);

  const save = useMutation({
    mutationFn: async (value: number) => { await api.put(`/settings/${CASH_DIFFERENCE_LIMIT_KEY}`, { value }); },
    onSuccess: () => {
      notify.success(tx('Cash difference limit saved'));
      void qc.invalidateQueries({ queryKey: GROUP });
    },
    onError: (e) => notify.error(apiErrorMessage(e, tx('Could not save'))),
  });

  // An older server does not know the setting by name: then there is nothing to show.
  if (saved == null) return null;
  const amount = cashDifferenceLimit(typed);

  return (
    <Card data-testid="cash-difference-limit-card">
      <CardHeader>
        <CardTitle className="text-base">{tx('Cash difference that needs a manager')}</CardTitle>
        <CardDescription>
          {tx('When the counted cash differs from the expected cash by this amount or more, another person must approve the end of the shift with a PIN. The differences of all currencies in the drawer are added together.')}
        </CardDescription>
      </CardHeader>
      <CardContent className="space-y-2">
        <Label htmlFor="cash-difference-limit">{tx('Approval needed from ({{ccy}})', { ccy: currency })}</Label>
        <div className="flex gap-2">
          <Input id="cash-difference-limit" inputMode="decimal" autoComplete="off" className="w-40" value={typed}
            aria-invalid={amount == null} onChange={(e) => setTyped(e.target.value)} />
          <Button disabled={amount == null || amount === Number(saved) || save.isPending}
            onClick={() => { if (amount != null) save.mutate(amount); }}>
            {save.isPending ? tx('Saving...') : tx('Save')}
          </Button>
        </div>
        {amount == null && <p className="text-xs text-destructive">{tx('Enter an amount above 0.')}</p>}
        <p className="text-xs text-muted-foreground">{tx('A smaller difference still needs a reason and waits for review.')}</p>
      </CardContent>
    </Card>
  );
}
