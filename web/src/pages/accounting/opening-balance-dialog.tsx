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
import { openingLines, savedText } from '@/features/opening-balances/form';
import { PartnerPicker } from '@/pages/crm/crm-dialogs';
import { OpeningBalanceFields, useMayPostNow, useOpeningDraft } from '@/components/accounting/opening-balance-form';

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
 * Enter an old balance of a customer who exists already, or correct an entry that is not posted yet. {@code correcting} is
 * the entry as the user saw it when they started: its version tells the server when somebody else changed it meanwhile.
 */
export function OpeningBalanceDialog({ migration, customer, correcting, onClose, onSaved }: {
  migration: OpeningMigration;
  /** Whose balance it is; without one the dialog asks. */
  customer?: { id: string; name: string };
  correcting?: OpeningEntry;
  onClose: () => void;
  onSaved?: (entry: OpeningEntry) => void;
}) {
  const qc = useQueryClient();
  const [picked, setPicked] = useState<{ id: string; name: string } | undefined>(customer);
  const draft = useOpeningDraft({ partnerId: picked?.id }, correcting);
  const mayPostNow = useMayPostNow(migration);
  const blocked = useWritesBlocked();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string>();
  const postNow = mayPostNow && draft.postNow && draft.preview?.canPostNow === true;

  const save = async () => {
    if (!picked || saving) return;
    setSaving(true);
    setError(undefined);
    try {
      const lines = openingLines(draft.form, picked.id);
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
          <DialogTitle>{correcting ? tx('Correct {{v1}}', { v1: correcting.number }) : tx('Enter an old balance')}{customer ? ` · ${customer.name}` : ''}</DialogTitle>
          <DialogDescription>{tx('What was open in your old books when you started here. It is never counted as a new sale.')}</DialogDescription>
        </DialogHeader>
        {!customer && (
          <div className="space-y-1">
            <Label>{tx('Customer')}</Label>
            <PartnerPicker type="customer" value={picked?.id ?? ''} label={picked?.name ?? null} onPick={(id, name) => setPicked(id ? { id, name } : undefined)} />
          </div>
        )}
        <OpeningBalanceFields draft={draft} migration={migration} choices={['debt', 'advance']} />
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        <DialogFooter className="gap-2">
          <Button type="button" variant="outline" disabled={saving} onClick={onClose}>{tx('Cancel')}</Button>
          <Button type="button" disabled={!picked || !draft.ready || saving || blocked} title={blocked ? tx('Needs connection') : undefined} onClick={() => void save()}>
            {saving ? tx('Saving…') : postNow ? tx('Save and post') : tx('Save')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
