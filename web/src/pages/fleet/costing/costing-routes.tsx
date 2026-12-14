import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';
import { lazyPage as lazy } from '@/lib/lazy-page';

const FleetReportsPage = lazy(() => import('./FleetReportsPage').then((m) => ({ default: m.FleetReportsPage })));
const FreightBillsPage = lazy(() => import('./FreightBillsPage').then((m) => ({ default: m.FreightBillsPage })));
const FreightBillDetailPage = lazy(() => import('./FreightBillDetailPage').then((m) => ({ default: m.FreightBillDetailPage })));
const RemindersPage = lazy(() => import('./RemindersPage').then((m) => ({ default: m.RemindersPage })));

/** Fleet 1.9 — reports, transporter freight bills, reminders. */
export const costingRoutes = (
  <>
    <Route path="/fleet/reports" element={<RequirePermission permission={PERMISSIONS.fleet.report}><FleetReportsPage /></RequirePermission>} />
    <Route path="/fleet/freight-bills" element={<RequirePermission permission={PERMISSIONS.fleetFreight.read}><FreightBillsPage /></RequirePermission>} />
    <Route path="/fleet/freight-bills/:id" element={<RequirePermission permission={PERMISSIONS.fleetFreight.read}><FreightBillDetailPage /></RequirePermission>} />
    <Route path="/fleet/reminders" element={<RequirePermission permission={PERMISSIONS.fleet.report}><RemindersPage /></RequirePermission>} />
  </>
);
