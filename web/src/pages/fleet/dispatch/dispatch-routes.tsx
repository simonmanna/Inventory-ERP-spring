import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';
import { lazyPage as lazy } from '@/lib/lazy-page';

const DispatchBoardPage = lazy(() => import('./DispatchBoardPage').then((m) => ({ default: m.DispatchBoardPage })));
const DeliveryOrdersPage = lazy(() => import('./DeliveryOrdersPage').then((m) => ({ default: m.DeliveryOrdersPage })));
const DeliveryOrderFormPage = lazy(() => import('./DeliveryOrderFormPage').then((m) => ({ default: m.DeliveryOrderFormPage })));
const DeliveryOrderDetailPage = lazy(() => import('./DeliveryOrderDetailPage').then((m) => ({ default: m.DeliveryOrderDetailPage })));
const TripsPage = lazy(() => import('./TripsPage').then((m) => ({ default: m.TripsPage })));
const TripDetailPage = lazy(() => import('./TripDetailPage').then((m) => ({ default: m.TripDetailPage })));
const MyTripsPage = lazy(() => import('./MyTripsPage').then((m) => ({ default: m.MyTripsPage })));
const PodCapturePage = lazy(() => import('./PodCapturePage').then((m) => ({ default: m.PodCapturePage })));
const CustomerSitesPage = lazy(() => import('./CustomerSitesPage').then((m) => ({ default: m.CustomerSitesPage })));
const DiscrepanciesPage = lazy(() => import('./DiscrepanciesPage').then((m) => ({ default: m.DiscrepanciesPage })));
const DispatchSettingsPage = lazy(() => import('./DispatchSettingsPage').then((m) => ({ default: m.DispatchSettingsPage })));

/** Fleet 1.3 — trips, delivery planning & dispatch screens (static segments before `:id`). */
export const dispatchRoutes = (
  <>
    <Route path="/fleet/dispatch" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><DispatchBoardPage /></RequirePermission>} />
    <Route path="/fleet/delivery-orders" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><DeliveryOrdersPage /></RequirePermission>} />
    <Route path="/fleet/delivery-orders/new" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.create}><DeliveryOrderFormPage /></RequirePermission>} />
    <Route path="/fleet/delivery-orders/:id" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><DeliveryOrderDetailPage /></RequirePermission>} />
    <Route path="/fleet/trips" element={<RequirePermission permission={PERMISSIONS.fleetTrip.read}><TripsPage /></RequirePermission>} />
    <Route path="/fleet/trips/:id" element={<RequirePermission permission={PERMISSIONS.fleetTrip.read}><TripDetailPage /></RequirePermission>} />
    <Route path="/fleet/my-trips" element={<RequirePermission permission={PERMISSIONS.fleetTrip.read}><MyTripsPage /></RequirePermission>} />
    <Route path="/fleet/my-trips/:id" element={<RequirePermission permission={PERMISSIONS.fleetTrip.read}><PodCapturePage /></RequirePermission>} />
    <Route path="/fleet/customer-sites" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><CustomerSitesPage /></RequirePermission>} />
    <Route path="/fleet/delivery-discrepancies" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><DiscrepanciesPage /></RequirePermission>} />
    <Route path="/fleet/settings/dispatch" element={<RequirePermission permission={PERMISSIONS.fleetDispatch.read}><DispatchSettingsPage /></RequirePermission>} />
  </>
);
