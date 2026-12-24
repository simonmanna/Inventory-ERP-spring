import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Label } from '@/components/ui/label';
import { describeApiError } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useWritesBlocked } from '@/lib/offline/reachability';
import {
  approveOpeningEntry, correctOpeningEntry, createOpeningEntry, refreshAfterOpeningBalance, type OpeningEntry, type OpeningLineInput, type OpeningMigration,
} from '@/features/opening-balances/api';
import { emptyOpeningForm, openingLines, openKinds, savedText, type OpeningWhose } from '@/features/opening-balances/form';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { OpeningBalanceFields, useMayPostNow, useOpeningDraft, WhoseChoice } from '@/components/accounting/opening-balance-form';
import { useAuthStore } from '@/stores/auth.store';

/**
 * Save an old balance and, when asked, post it at once. A posting that is refused (the cut-off date is not reached, a
 * workflow asks somebody else) leaves the entry waiting for approval: it is saved, and the message says so.
 */
export async function saveOpeningBalance(lines: OpeningLineInput[], postNow: boolean): Promise<{ entry: OpeningEntry; notPosted?: string }> {
  const entry = await createOpeningEntry({ lines });
  return postNow ? postOpeningBalance(entry) : { entry };
}

async function postOpeningBalance(entry: OpeningEntry): Promise<{ entry: OpeningEntry; notPosted?: string }> {
  // with an approval workflow the people of its first stage decide
  if (entry.approvalRequestId) return { entry };
  try {
    return { entry: await approveOpeningEntry(entry) };
  } catch (e) {
    return { entry, notPosted: describeApiError(e, tx('It could not be posted.')) };
  }
}

/** Tell the user what became of the entry. */
export function announceOpeningBalance({ entry, notPosted }: { entry: OpeningEntry; notPosted?: string }): void {
  if (notPosted) notify.warning(savedText(entry), notPosted);
  else notify.success(savedText(entry));
}

/**
 * Enter an old balance of a customer or supplier who exists already or of an account, or correct an entry that is not posted
 * yet. {@code correcting} is the entry as the user saw it when they started: its version tells the server when somebody else
 * changed it meanwhile.
 */
export function OpeningBalanceDialog({ migration, partner, correcting, onClose, onSaved }: {
  migration: OpeningMigration;
  /** Whose balance it is; without one the dialog asks, unless the user may enter only one kind. */
  partner?: { whose: 'customer' | 'supplier'; id: string; name: string };
  correcting?: OpeningEntry;
  onClose: () => void;
  onSaved?: (entry: OpeningEntry) => void;
}) {
  const qc = useQueryClient();
  const [picked, setPicked] = useState<{ id: string; name: string } | undefined>(partner);
  const kinds = openKinds(useAuthStore((s) => s.permissions));
  const only = kinds.length === 1 ? kinds[0] : undefined;
  const [asked, setAsked] = useState<OpeningWhose | undefined>(partner?.whose ?? only);
  const draft = useOpeningDraft({ whose: partner?.whose ?? only, partnerId: picked?.id }, correcting);
  const mayPostNow = useMayPostNow(migration);
  const blocked = useWritesBlocked();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string>();
  const postNow = mayPostNow && draft.postNow && draft.preview?.canPostNow === true;

  const whose = correcting ? draft.form.whose : asked;
  const complete = whose === 'account' || !!picked;
  // another kind of holder is another form: nothing of the old one is carried over
  const pickWhose = (next: OpeningWhose) => {
    if (next === asked) return;
    setAsked(next);
    setPicked(undefined);
    draft.set(emptyOpeningForm('none', next));
  };

  const save = async () => {
    if (!complete || saving) return;
    setSaving(true);
    setError(undefined);
    try {
      const lines = openingLines(draft.form, picked?.id);
      const saved = correcting
        ? await correctOpeningEntry({ id: correcting.id, version: correcting.version, reference: correcting.reference ?? undefined, notes: correcting.notes ?? undefined, lines })
          .then((entry) => (postNow ? postOpeningBalance(entry) : { entry }))
        : await saveOpeningBalance(lines, postNow);
      announceOpeningBalance(saved);
      onSaved?.(saved.entry);
      onClose();
    } catch (e) {
      setError(describeApiError(e, tx('The opening balance could not be saved.')));
    } finally {
      setSaving(false);
      refreshAfterOpeningBalance(qc);
    }
  };

  return (
    <Dialog open onOpenChange={(open) => { if (!open && !saving) onClose(); }}>
      <DialogContent className="max-h-[92vh] w-[calc(100vw-1.5rem)] max-w-3xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{correcting ? tx('Correct {{v1}}', { v1: correcting.number }) : tx('Enter an old balance')}{partner ? ` · ${partner.name}` : ''}</DialogTitle>
          <DialogDescription>{tx('What was open in your old books when you started here. It is never counted as new business.')}</DialogDescription>
        </DialogHeader>
        {!partner && !correcting && !only && <WhoseChoice kinds={kinds} value={asked} onPick={pickWhose} />}
        {!partner && !correcting && (asked === 'customer' || asked === 'supplier') && (
          <div className="space-y-1">
            <Label>{asked === 'customer' ? tx('Customer') : tx('Supplier')}</Label>
            <PartnerPicker key={asked} type={asked} value={picked?.id ?? ''} label={picked?.name ?? null} onPick={(id, name) => setPicked(id ? { id, name } : undefined)}
              {...(asked === 'supplier' ? { placeholder: tx('Select a supplier…'), searchPlaceholder: tx('Search suppliers…') } : {})} />
          </div>
        )}
        {whose && <OpeningBalanceFields draft={draft} migration={migration} choices={['debt', 'advance']} />}
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        <DialogFooter className="gap-2">
          <Button type="button" variant="outline" disabled={saving} onClick={onClose}>{tx('Cancel')}</Button>
          <Button type="button" disabled={!complete || !draft.ready || saving || blocked} title={blocked ? tx('Needs connection') : undefined} onClick={() => void save()}>
            {saving ? tx('Saving…') : postNow ? tx('Save and post') : tx('Save')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
