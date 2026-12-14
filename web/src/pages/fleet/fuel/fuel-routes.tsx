import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';
import { lazyPage as lazy } from '@/lib/lazy-page';

const FuelLogsPage = lazy(() => import('./FuelLogsPage').then((m) => ({ default: m.FuelLogsPage })));
const FuelEntryPage = lazy(() => import('./FuelEntryPage').then((m) => ({ default: m.FuelEntryPage })));
const FuelLogDetailPage = lazy(() => import('./FuelLogDetailPage').then((m) => ({ default: m.FuelLogDetailPage })));
const FuelAnomaliesPage = lazy(() => import('./FuelAnomaliesPage').then((m) => ({ default: m.FuelAnomaliesPage })));
const FuelCardsPage = lazy(() => import('./FuelCardsPage').then((m) => ({ default: m.FuelCardsPage })));
const FuelTanksPage = lazy(() => import('./FuelTanksPage').then((m) => ({ default: m.FuelTanksPage })));
const FuelTankDetailPage = lazy(() => import('./FuelTankDetailPage').then((m) => ({ default: m.FuelTankDetailPage })));
const FuelSettingsPage = lazy(() => import('./FuelSettingsPage').then((m) => ({ default: m.FuelSettingsPage })));

/** Fleet 1.5 — fuel & energy screens (static segments before `:id`). */
export const fuelRoutes = (
  <>
    <Route path="/fleet/fuel" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelLogsPage /></RequirePermission>} />
    <Route path="/fleet/fuel/new" element={<RequirePermission permission={PERMISSIONS.fleetFuel.create}><FuelEntryPage /></RequirePermission>} />
    <Route path="/fleet/fuel/anomalies" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelAnomaliesPage /></RequirePermission>} />
    <Route path="/fleet/fuel/cards" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelCardsPage /></RequirePermission>} />
    <Route path="/fleet/fuel/tanks" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelTanksPage /></RequirePermission>} />
    <Route path="/fleet/fuel/tanks/:id" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelTankDetailPage /></RequirePermission>} />
    <Route path="/fleet/fuel/logs/:id" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelLogDetailPage /></RequirePermission>} />
    <Route path="/fleet/fuel/logs/:id/edit" element={<RequirePermission permission={PERMISSIONS.fleetFuel.update}><FuelEntryPage /></RequirePermission>} />
    <Route path="/fleet/settings/fuel" element={<RequirePermission permission={PERMISSIONS.fleetFuel.read}><FuelSettingsPage /></RequirePermission>} />
  </>
);
