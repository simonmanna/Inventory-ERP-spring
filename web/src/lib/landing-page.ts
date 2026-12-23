import { PERMISSIONS } from '@erp/shared';

/**
 * Where a person starts after signing in. The dashboard has nothing for somebody whose work is the till (its panels
 * need the reports), so a cashier goes to the till; everybody else starts on the dashboard.
 */
export function landingPage(can: (permission: string) => boolean): string {
  const office = [PERMISSIONS.pos.reports, PERMISSIONS.report.accounting, PERMISSIONS.sales.reportRead, PERMISSIONS.setting.update];
  return can(PERMISSIONS.pos.checkout) && !office.some(can) ? '/pos/terminal' : '/';
}
