import { useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router';
import { useQueryClient } from '@tanstack/react-query';
import { TriangleAlert } from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { OpeningBalanceFields, useMayPostNow, useOpeningDraft } from '@/components/accounting/opening-balance-form';
import { Button } from '@/components/ui/button';
import { previewOpeningBalance, refreshAfterOpeningBalance, useOpeningMigration } from '@/features/opening-balances/api';
import { formWords, missingIn, openingLines, openKinds } from '@/features/opening-balances/form';
import { describeApiError } from '@/lib/api-error';
import { tx } from '@/lib/i18n/tx';
import { announceOpeningBalance, saveOpeningBalance } from '@/pages/accounting/opening-balance-dialog';
import { useAuthStore } from '@/stores/auth.store';
import { FormSection } from './profile-forms';

/**
 * The opening balance on the form of a new customer or supplier (ADR-S108). The balance needs somebody who exists, so the
 * form saves in two steps: {@link check} asks the server about the balance before anything is saved, {@link save} enters it
 * right after they are there. Fails that, the customer or supplier stays and only the balance is tried again.
 */
export interface OpeningBalanceStep {
  /** Something is filled in that has to be saved with them. */
  wanted: boolean;
  /** The server would accept what is filled in now. */
  ready: boolean;
  busy: boolean;
  /** What is wrong with it, or nothing. */
  check: () => Promise<string | undefined>;
  /** Why it could not be saved, or nothing. */
  save: (partnerId: string) => Promise<string | undefined>;
  /** The section on the form; nothing while the company does not move old balances, or this user may not enter them. */
  section: ReactNode;
}

/** @param partner what the form says about them, and their {@code id} as soon as they are saved */
export function useOpeningBalanceStep(on: boolean, partner: {
  whose: 'customer' | 'supplier'; id?: string; name: string; receivableAccountId: string | null; payableAccountId: string | null;
}): OpeningBalanceStep {
  const qc = useQueryClient();
  const permissions = useAuthStore((s) => s.permissions);
  const may = on && permissions.includes(PERMISSIONS.openingBalance.create) && openKinds(permissions).includes(partner.whose);
  const { data: migration } = useOpeningMigration(may);
  const newPartner = {
    name: partner.name.trim() || undefined,
    ...(partner.whose === 'customer' ? { receivableAccountId: partner.receivableAccountId ?? undefined } : { payableAccountId: partner.payableAccountId ?? undefined }),
  };
  const words = formWords(partner.whose);
  const draft = useOpeningDraft({ whose: partner.whose, ...(partner.id ? { partnerId: partner.id } : { newPartner }) });
  const mayPostNow = useMayPostNow(migration);
  const [busy, setBusy] = useState(false);
  /** Whether the cut-off date is reached, from the last {@link check}: the answer shown on the form may be on its way still. */
  const reached = useRef(false);
  const open = may && migration?.enabled === true && migration.status === 'open';

  const during = async (work: () => Promise<string | undefined>) => {
    setBusy(true);
    try {
      return await work();
    } finally {
      setBusy(false);
    }
  };
  const check = () => during(async () => {
    const missing = missingIn(draft.form);
    if (missing) return missing;
    try {
      const answer = await previewOpeningBalance({ lines: openingLines(draft.form), newPartner });
      reached.current = answer.canPostNow;
      return answer.valid ? undefined : answer.problems[0]?.message;
    } catch (e) {
      return describeApiError(e, tx('The opening balance could not be checked.'));
    }
  });
  const save = (partnerId: string) => during(async () => {
    try {
      announceOpeningBalance(await saveOpeningBalance(openingLines(draft.form, partnerId), mayPostNow && draft.postNow && reached.current));
      return undefined;
    } catch (e) {
      return describeApiError(e, tx('The opening balance could not be saved.'));
    } finally {
      refreshAfterOpeningBalance(qc);
    }
  });

  let section: ReactNode = null;
  if (open) {
    section = (
      <FormSection title={tx('Opening balance')}>
        <p className="pb-3 text-sm text-muted-foreground">{words.ask}</p>
        <OpeningBalanceFields draft={draft} migration={migration} />
      </FormSection>
    );
  } else if (may && migration?.enabled && !migration.cutOffDate && permissions.includes(PERMISSIONS.openingBalance.close)) {
    section = (
      <FormSection title={tx('Opening balance')}>
        <p className="text-sm text-muted-foreground">
          {words.noCutOff}{' '}
          <Link className="font-medium text-primary hover:underline" to="/opening-balances">{tx('Opening Balances')}</Link>
        </p>
      </FormSection>
    );
  }
  return { wanted: open && draft.form.kind !== 'none', ready: open && draft.ready, busy, check, save, section };
}

/** Shown in place of the form when the customer or supplier is saved and the balance is not: nothing else can be changed or saved twice. */
export function OpeningBalanceRetry({ name, error, step, onRetry, onLeave }: {
  name: string; error: string; step: OpeningBalanceStep; onRetry: () => void; onLeave: () => void;
}) {
  return (
    <div className="space-y-5 rounded-xl border bg-card p-5">
      <div role="alert" className="flex items-start gap-3 rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-sm dark:border-amber-800 dark:bg-amber-950/40">
        <TriangleAlert className="mt-0.5 h-4 w-4 shrink-0 text-amber-600" aria-hidden />
        <div>
          <p className="font-medium">{tx('{{v1}} is saved. The opening balance is not.', { v1: name })}</p>
          <p>{error}</p>
        </div>
      </div>
      {step.section}
      <div className="flex flex-wrap justify-end gap-2">
        <Button type="button" variant="outline" disabled={step.busy} onClick={onLeave}>{tx('Continue without it')}</Button>
        <Button type="button" disabled={step.busy || !step.ready} onClick={onRetry}>{step.busy ? tx('Saving...') : tx('Try again')}</Button>
      </div>
    </div>
  );
}
