import { useState } from 'react';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { useHrEmployees } from '@/features/hr/api';
import { tx } from '@/lib/i18n/tx';

/** An employee as the HR lists return them. */
interface EmployeeRow {
  id: string;
  employeeCode: string;
  firstName: string;
  lastName?: string | null;
  department?: { name: string } | null;
}

export const employeeName = (e?: { firstName?: string | null; lastName?: string | null } | null) =>
  [e?.firstName, e?.lastName].filter(Boolean).join(' ');

/** How many matches one search shows; typing more narrows it, so no employee is out of reach. */
const MATCHES = 30;

/**
 * Picks one employee by name, code, e-mail or phone. The server searches, so it works for companies of any size.
 * `label` names the current pick when it is not among the matches.
 */
export function EmployeePicker({ id, value, label, onPick, placeholder = tx('Choose an employee'), clearLabel, exclude = [], disabled }: {
  id?: string;
  value: string;
  label?: string | null;
  onPick: (id: string, name: string) => void;
  placeholder?: string;
  clearLabel?: string;
  /** Employees that cannot be chosen, e.g. the person on the form. */
  exclude?: string[];
  disabled?: boolean;
}) {
  const [search, setSearch] = useState('');
  const [open, setOpen] = useState(false);
  const found = useHrEmployees({ search: search.trim() || undefined, isActive: 'true', pageSize: MATCHES }, { enabled: open });
  const rows = ((found.data?.rows ?? []) as EmployeeRow[]).filter((e) => !exclude.includes(e.id));
  return (
    <div id={id}>
      <SearchableSelect
        value={value}
        selectedLabel={label}
        onValueChange={(v) => onPick(v, employeeName(rows.find((e) => e.id === v)))}
        options={rows.map((e) => ({
          value: e.id,
          code: e.employeeCode,
          label: employeeName(e) || e.employeeCode,
          hint: e.department?.name,
        }))}
        onQueryChange={setSearch}
        onOpenChange={setOpen}
        loading={found.isFetching}
        disabled={disabled}
        placeholder={placeholder}
        searchPlaceholder={tx('Type a name or employee code…')}
        clearLabel={clearLabel}
        footer={(found.data?.total ?? 0) > MATCHES ? tx('More people match. Keep typing to narrow the list.') : undefined}
      />
    </div>
  );
}
