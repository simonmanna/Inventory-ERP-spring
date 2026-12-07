import { useState } from 'react';
import { Trash2 } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { tx } from '@/lib/i18n/tx';
import { useRoles } from '@/features/staff/api';

export interface RoleDiscountLimit { roleId: string; roleName?: string; maxDiscountPercent: number | string }

/**
 * D1 (V833): the discount above which a sales order needs approval, per role. It replaces the company-wide
 * "Approval above this discount %" for a user holding the role; with several roles the highest limit counts. The
 * limit of the person who last saved the order's lines applies.
 */
export function RoleDiscountLimits({ value, onChange }: { value: RoleDiscountLimit[]; onChange: (v: RoleDiscountLimit[]) => void }) {
  const roles = useRoles();
  const [pick, setPick] = useState('');
  const name = (l: RoleDiscountLimit) => roles.data?.find((r) => r.id === l.roleId)?.name ?? l.roleName ?? l.roleId;
  const free = (roles.data ?? []).filter((r) => !value.some((l) => l.roleId === r.id));
  return (
    <section className="rounded-xl border bg-card p-5 shadow-sm" data-testid="role-discount-limits">
      <h2 className="font-semibold">{tx('Discount limits by role')}</h2>
      <p className="mb-3 mt-1 text-sm text-muted-foreground">
        {tx("Above this discount, a sales order needs approval. A role's limit replaces the company-wide limit for its users; with several roles the highest limit counts. The limit of the person who last saved the order's lines applies.")}
      </p>
      {value.length > 0 && (
        <table className="mb-3 w-full max-w-xl text-sm">
          <thead className="text-left text-muted-foreground"><tr><th className="py-1">{tx('Role')}</th><th className="w-40 py-1">{tx('Max discount %')}</th><th className="w-10" /></tr></thead>
          <tbody>
            {value.map((l, i) => (
              <tr key={l.roleId} className="border-t">
                <td className="py-1.5">{name(l)}</td>
                <td className="py-1.5">
                  <Input type="number" min={0} max={100} step="any" aria-label={`${tx('Max discount %')} ${name(l)}`} value={String(l.maxDiscountPercent)}
                    onChange={(e) => onChange(value.map((x, j) => (j === i ? { ...x, maxDiscountPercent: e.target.value } : x)))} />
                </td>
                <td className="py-1.5 text-right">
                  <button type="button" aria-label={`${tx('Remove')} ${name(l)}`} title={tx('Remove')} className="rounded p-1 text-muted-foreground hover:bg-muted"
                    onClick={() => onChange(value.filter((_, j) => j !== i))}><Trash2 className="h-4 w-4" /></button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {roles.isError ? <p className="text-sm text-muted-foreground">{tx('Roles cannot be listed (needs permission to read roles).')}</p> : (
        <div className="flex max-w-xl items-center gap-2">
          <select aria-label={tx('Role')} className="h-9 flex-1 rounded-md border bg-background px-2 text-sm" value={pick} onChange={(e) => setPick(e.target.value)}>
            <option value="">{tx('Choose a role…')}</option>
            {free.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}
          </select>
          <Button type="button" variant="outline" disabled={!pick} onClick={() => { onChange([...value, { roleId: pick, maxDiscountPercent: 10 }]); setPick(''); }}>{tx('Add role')}</Button>
        </div>
      )}
    </section>
  );
}
