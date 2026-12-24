// W5: the tills whose shift is open now, offered on the locked till screen. A device that knows no register (a
// waiter's own tablet, on which no cashier has signed in) joins one and remembers it; a device that remembers a
// register whose shift is closed can move to one that is open.
import React from 'react';
import { Store } from 'lucide-react';
import { tx } from '@/lib/i18n/tx';
import { joinTill, useOpenTills, type OpenTill } from './api';

interface Props {
  /** Shown above the list: differs for staff who may open a shift of their own and staff who may not. */
  label: string;
  /** Leaves out the tills this person could not work on. */
  usable?: (till: OpenTill) => boolean;
}

export const JoinOpenTill: React.FC<Props> = ({ label, usable }) => {
  const { data: open = [] } = useOpenTills();
  const tills = usable ? open.filter(usable) : open;
  if (tills.length === 0) return null;
  return (
    <div className="mt-4 w-full max-w-md" data-testid="join-open-till">
      <div className="pos-lock-sub mb-2">{label}</div>
      <div className="flex flex-col gap-2">
        {tills.map((t) => (
          <button
            key={t.id}
            type="button"
            onClick={() => joinTill(t.cashRegisterId)}
            className="flex items-center gap-3 rounded-lg border border-slate-200 bg-white px-4 py-3 text-left hover:border-emerald-500 hover:bg-emerald-50"
            style={{ minHeight: 48 }}
          >
            <Store className="h-5 w-5 shrink-0 text-emerald-600" />
            <span className="flex-1">
              <span className="block text-sm font-semibold text-slate-900">{t.cashRegister.name || t.cashRegister.code}</span>
              <span className="block text-xs text-slate-500">
                {[t.cashRegister.code, t.cashRegister.branchName, t.cashierName ? tx('opened by {{name}}', { name: t.cashierName }) : null]
                  .filter(Boolean).join(' · ')}
              </span>
            </span>
          </button>
        ))}
      </div>
    </div>
  );
};
