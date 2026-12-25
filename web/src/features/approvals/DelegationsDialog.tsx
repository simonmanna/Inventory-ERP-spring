import { useState } from 'react';
import { CalendarClock, Loader2, UserRoundCheck } from 'lucide-react';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle, DialogTrigger } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { SearchableSelect } from '@/components/ui/searchable-select';
import { Textarea } from '@/components/ui/textarea';
import { entityTypeLabel } from '@/lib/approval-entity-types';
import { dayFromToday, localDay } from '@/lib/dates';
import { wallDate } from '@/lib/format';
import { tx } from '@/lib/i18n/tx';
import { apiMessage, notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import {
  type Delegation,
  type PersonName,
  useCreateDelegation,
  useDelegationOptions,
  useDelegations,
  useEndDelegation,
} from './delegations';

const STATE_LABEL: Record<Delegation['state'], string> = {
  scheduled: tx('Scheduled'),
  active: tx('Active'),
  ended: tx('Ended'),
};

const selectBox = 'h-4 w-4 rounded border-input accent-primary';

/** Picks a colleague by name; the server searches. */
function PersonPicker({ id, value, onPick, placeholder }: {
  id: string;
  value: PersonName | null;
  onPick: (person: PersonName | null) => void;
  placeholder: string;
}) {
  const [search, setSearch] = useState('');
  const options = useDelegationOptions(search);
  const users = options.data?.users ?? [];
  return (
    <div id={id}>
      <SearchableSelect
        value={value?.id ?? ''}
        selectedLabel={value?.name}
        onValueChange={(v) => onPick(users.find((u) => u.id === v) ?? null)}
        options={users.map((u) => ({ value: u.id, label: u.name }))}
        onQueryChange={setSearch}
        loading={options.isFetching}
        placeholder={placeholder}
        searchPlaceholder={tx('Type a name…')}
        clearLabel={tx('Clear')}
      />
    </div>
  );
}

/**
 * "Delegate my approvals": lets a colleague decide for some days, for oneself or (rule administrators) for somebody who
 * is away. Shown only when the installation has document types that can be delegated.
 */
export function DelegationsDialog() {
  const [open, setOpen] = useState(false);
  const options = useDelegationOptions('');
  if (!options.data?.entityTypes.length) return null;
  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button variant="outline" size="sm">
          <UserRoundCheck className="mr-1 h-4 w-4" />
          {tx('Delegate approvals')}
        </Button>
      </DialogTrigger>
      <DialogContent className="max-h-[90vh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{tx('Delegate approvals')}</DialogTitle>
          <DialogDescription>
            {tx('A colleague can decide for you for some days. Both of you can decide; the first decision counts.')}
          </DialogDescription>
        </DialogHeader>
        {open && <DelegationForm entityTypes={options.data.entityTypes} maxDays={options.data.maxDays} canManage={options.data.canManage} />}
        {open && <DelegationList canManage={options.data.canManage} />}
      </DialogContent>
    </Dialog>
  );
}

function DelegationForm({ entityTypes, maxDays, canManage }: { entityTypes: string[]; maxDays: number; canManage: boolean }) {
  const me = useAuthStore((s) => s.user);
  const create = useCreateDelegation();
  const [forOther, setForOther] = useState(false);
  const [person, setPerson] = useState<PersonName | null>(null);
  const [delegate, setDelegate] = useState<PersonName | null>(null);
  const [startDate, setStartDate] = useState(localDay());
  const [endDate, setEndDate] = useState(dayFromToday(6));
  const [types, setTypes] = useState<string[]>(entityTypes);
  const [reason, setReason] = useState('');

  const missing = !delegate || (forOther && !person) || !startDate || !endDate || types.length === 0 || !reason.trim();

  const save = () => {
    if (missing || !delegate) return;
    create.mutate(
      {
        userId: forOther ? person?.id : undefined,
        delegateId: delegate.id,
        startDate,
        endDate,
        entityTypes: types,
        reason: reason.trim(),
      },
      {
        onSuccess: () => {
          notify.success(tx('Delegation saved'));
          setDelegate(null);
          setPerson(null);
          setReason('');
        },
        onError: (err) => notify.error(apiMessage(err, tx('The delegation could not be saved'))),
      },
    );
  };

  return (
    <div className="space-y-4 rounded-lg border p-4">
      {canManage && (
        <label className="flex items-center gap-2 text-sm">
          <input type="checkbox" className={selectBox} checked={forOther} onChange={(e) => setForOther(e.target.checked)} />
          {tx('For somebody else who is away')}
        </label>
      )}
      <div className="grid gap-4 sm:grid-cols-2">
        {forOther && (
          <div className="space-y-1.5">
            <Label htmlFor="delegation-person">{tx('Person who is away')}</Label>
            <PersonPicker id="delegation-person" value={person} onPick={setPerson} placeholder={tx('Choose a person')} />
          </div>
        )}
        <div className="space-y-1.5">
          <Label htmlFor="delegation-delegate">{tx('Delegate')}</Label>
          <PersonPicker id="delegation-delegate" value={delegate} onPick={setDelegate} placeholder={tx('Choose a person')} />
          {delegate && !forOther && delegate.id === me?.id && (
            <p className="text-xs text-destructive">{tx('Choose somebody else as the delegate')}</p>
          )}
        </div>
      </div>
      <div className="grid gap-4 sm:grid-cols-2">
        <div className="space-y-1.5">
          <Label htmlFor="delegation-start">{tx('First day')}</Label>
          <Input id="delegation-start" type="date" min={localDay()} value={startDate} onChange={(e) => setStartDate(e.target.value)} />
        </div>
        <div className="space-y-1.5">
          <Label htmlFor="delegation-end">{tx('Last day')}</Label>
          <Input id="delegation-end" type="date" min={startDate || localDay()} value={endDate} onChange={(e) => setEndDate(e.target.value)} />
          <p className="text-xs text-muted-foreground">{tx('At most {{n}} days. You can renew it.', { n: maxDays })}</p>
        </div>
      </div>
      <fieldset className="space-y-1.5">
        <legend className="text-sm font-medium">{tx('Documents')}</legend>
        <div className="flex flex-wrap gap-x-4 gap-y-2">
          {entityTypes.map((t) => (
            <label key={t} className="flex items-center gap-2 text-sm">
              <input
                type="checkbox"
                className={selectBox}
                checked={types.includes(t)}
                onChange={(e) => setTypes((cur) => (e.target.checked ? [...cur, t] : cur.filter((x) => x !== t)))}
              />
              {entityTypeLabel(t)}
            </label>
          ))}
        </div>
      </fieldset>
      <div className="space-y-1.5">
        <Label htmlFor="delegation-reason">{tx('Reason')}</Label>
        <Textarea id="delegation-reason" rows={2} maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} placeholder={tx('For example: annual leave')} />
      </div>
      <div className="flex justify-end">
        <Button onClick={save} disabled={missing || create.isPending}>
          {create.isPending && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
          {tx('Delegate')}
        </Button>
      </div>
    </div>
  );
}

function DelegationList({ canManage }: { canManage: boolean }) {
  const rows = useDelegations(canManage ? 'all' : 'mine', true);
  const end = useEndDelegation();
  const stop = (d: Delegation) =>
    end.mutate(d.id, {
      onSuccess: () => notify.success(tx('Delegation ended')),
      onError: (err) => notify.error(apiMessage(err, tx('The delegation could not be ended'))),
    });
  if (rows.isError) return <p className="text-sm text-destructive">{tx('The delegations could not be loaded.')}</p>;
  if (!rows.data?.length) {
    return <p className="text-sm text-muted-foreground">{rows.isLoading ? tx('Loading…') : tx('No delegations yet.')}</p>;
  }
  return (
    <ul className="divide-y rounded-lg border">
      {rows.data.map((d) => (
        <li key={d.id} className="flex flex-wrap items-start justify-between gap-3 p-3 text-sm">
          <div className="min-w-0 space-y-0.5">
            <div className="font-medium">
              {tx('{{delegate}} for {{person}}', { delegate: d.delegate?.name ?? '—', person: d.user?.name ?? '—' })}
            </div>
            <div className="flex flex-wrap items-center gap-1 text-muted-foreground">
              <CalendarClock className="h-3.5 w-3.5" />
              {wallDate(d.startDate)} – {wallDate(d.endDate)} · {d.entityTypes.map(entityTypeLabel).join(', ')}
            </div>
            <div className="break-words text-muted-foreground">{d.reason}</div>
          </div>
          <div className="flex items-center gap-2">
            <Badge variant={d.state === 'active' ? 'default' : 'secondary'}>{STATE_LABEL[d.state]}</Badge>
            {d.canEnd && (
              <Button variant="outline" size="sm" disabled={end.isPending} onClick={() => stop(d)}>
                {tx('End now')}
              </Button>
            )}
          </div>
        </li>
      ))}
    </ul>
  );
}
