import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';
import { lazyPage as lazy } from '@/lib/lazy-page';

const WeighbridgeQueuePage = lazy(() => import('./WeighbridgeQueuePage').then((m) => ({ default: m.WeighbridgeQueuePage })));
const TicketEntryPage = lazy(() => import('./TicketEntryPage').then((m) => ({ default: m.TicketEntryPage })));
const TicketDetailPage = lazy(() => import('./TicketDetailPage').then((m) => ({ default: m.TicketDetailPage })));
const WeighbridgeExceptionsPage = lazy(() => import('./WeighbridgeExceptionsPage').then((m) => ({ default: m.WeighbridgeExceptionsPage })));
const StoredTaresPage = lazy(() => import('./StoredTaresPage').then((m) => ({ default: m.StoredTaresPage })));
const WeighbridgeSettingsPage = lazy(() => import('./WeighbridgeSettingsPage').then((m) => ({ default: m.WeighbridgeSettingsPage })));
const WeighbridgeReportPage = lazy(() => import('./WeighbridgeReportPage').then((m) => ({ default: m.WeighbridgeReportPage })));

/** Fleet 1.4 — weighbridge screens (static segments before `:id`). */
export const weighbridgeRoutes = (
  <>
    <Route path="/fleet/weighbridge" element={<RequirePermission permission={PERMISSIONS.weighbridge.read}><WeighbridgeQueuePage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/tickets/new" element={<RequirePermission permission={PERMISSIONS.weighbridge.weigh}><TicketEntryPage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/tickets/:id" element={<RequirePermission permission={PERMISSIONS.weighbridge.read}><TicketDetailPage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/exceptions" element={<RequirePermission permission={PERMISSIONS.weighbridge.read}><WeighbridgeExceptionsPage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/tares" element={<RequirePermission permission={PERMISSIONS.weighbridge.read}><StoredTaresPage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/reports" element={<RequirePermission permission={PERMISSIONS.weighbridge.read}><WeighbridgeReportPage /></RequirePermission>} />
    <Route path="/fleet/weighbridge/settings" element={<RequirePermission permission={PERMISSIONS.weighbridge.configure}><WeighbridgeSettingsPage /></RequirePermission>} />
  </>
);
