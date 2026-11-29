import { PERMISSIONS } from '@erp/shared';
import { Input } from '@/components/ui/input';
import { useCashAccounts } from '@/features/accounting/api';
import { tenderAccountsFor } from '@/features/invoicing/tender-accounts';
import { useBaseCurrency } from '@/features/sales/deposits';
import { tx } from '@/lib/i18n/tx';
import { Field } from '@/pages/crm/crm-ui';
import { useAuthStore } from '@/stores/auth.store';

const selectCls = 'h-9 w-full rounded-md border bg-background px-2 text-sm';

/**
 * Receipt details of a customer deposit (owner request 2026-11-29): the account a functional-currency deposit lands in
 * (a foreign one picks its account in `DepositCurrencyFields`) and proof files attached once the deposit is saved.
 * Each part shows only to a user who may use it; without the picker the server's account mapping for the method applies.
 */
export function DepositReceiptFields({ method, foreign, accountId, onAccount, files, onFiles }: {
  method: string; foreign: boolean; accountId: string; onAccount: (id: string) => void; files: File[]; onFiles: (f: File[]) => void;
}) {
  const has = useAuthStore((s) => s.hasPermission);
  const canPick = has(PERMISSIONS.account.read) && !foreign;
  const canAttach = has(PERMISSIONS.dms.documentWrite);
  const { data: accounts = [] } = useCashAccounts(canPick);
  const base = useBaseCurrency();
  const choices = canPick ? tenderAccountsFor(method, accounts, base) : [];
  return (
    <>
      {choices.length > 0 && (
        <Field label={tx('Received into')}>
          <select className={selectCls} value={accountId} onChange={(e) => onAccount(e.target.value)}>
            <option value="">{tx('Default account for this method')}</option>
            {choices.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}
          </select>
        </Field>
      )}
      {canAttach && (
        <Field label={tx('Attach proof (optional)')}>
          <Input type="file" multiple onChange={(e) => onFiles(Array.from(e.target.files ?? []))} />
          {files.length > 0 && <p className="text-xs text-muted-foreground">{files.map((f) => f.name).join(', ')}</p>}
        </Field>
      )}
    </>
  );
}

