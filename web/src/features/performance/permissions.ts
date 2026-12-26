import { PERMISSIONS } from '@erp/shared';
import { tx } from '@/lib/i18n/tx';

const p = PERMISSIONS.performance;

/** The permissions of Performance & Goals in plain words, in the order the server lists them (SEC-1, SEC-9). */
export const PERF_PERMISSIONS: { key: string; name: string; hint: string }[] = [
  { key: p.self, name: tx('Own goals'), hint: tx('See their own scorecard and those of their teams, type their own figures and comment.') },
  { key: p.read, name: tx('See every scorecard'), hint: tx('Open the scorecards, figures and trends of the whole company, without changing anything.') },
  { key: p.manage, name: tx('Manage their own people'), hint: tx('Set targets and evaluate for the people, teams and departments they lead.') },
  { key: p.manageAll, name: tx('Manage everybody'), hint: tx('Set targets and evaluate for everybody, also for the company itself.') },
  { key: p.approve, name: tx('Approve everything'), hint: tx('Decide on every proposal, beside the approver chosen under “Who approves” and also where that approver is missing. Reopen a closed scorecard and cancel a running one.') },
  { key: p.approveOwn, name: tx('Approve their own proposals'), hint: tx('An approver may also decide on what they prepared themselves or answer for, and reopen or cancel a scorecard they answer for. Without this, somebody else has to.') },
  { key: p.configure, name: tx('Performance setup'), hint: tx('Change the KPIs, the approvers, the rating bands, the reasons and the settings, and open this page.') },
];

/** The plain name of a permission of this module, or undefined for any other. */
export const perfPermissionName = (key: string): string | undefined => PERF_PERMISSIONS.find((x) => x.key === key)?.name;
