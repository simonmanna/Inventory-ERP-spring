import { PERMISSIONS } from '@erp/shared';

/** Who may open which page; the server decides again what is on it. */

const p = PERMISSIONS.performance;

export const PERF_ANY = [p.self, p.read, p.manage, p.manageAll];
export const PERF_OVERVIEW = [p.read, p.manage, p.manageAll];
export const PERF_MANAGE = [p.manage, p.manageAll];
/** Approvers compare periods too before they decide. */
export const PERF_TRENDS = [...PERF_ANY, p.approve];
