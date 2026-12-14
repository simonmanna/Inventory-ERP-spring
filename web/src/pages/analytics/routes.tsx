import { lazyPage as lazy } from '@/lib/lazy-page';
import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';

const AnalyticsDomainPage = lazy(() => import('./AnalyticsDomainPage').then((m) => ({ default: m.AnalyticsDomainPage })));
const BiModuleDashboardPage = lazy(() => import('./BiModuleDashboardPage').then((m) => ({ default: m.BiModuleDashboardPage })));
const AnalyticsOverviewPage = lazy(() => import('./AnalyticsOverviewPage').then((m) => ({ default: m.AnalyticsOverviewPage })));

const P = PERMISSIONS.analytics;
const DASHBOARDS: Array<[string, string]> = [
  ['quarry', P.quarry], ['aggregates', P.aggregates], ['blocks', P.blocks], ['inventory', P.inventory],
  ['procurement', P.procurement], ['sales', P.sales], ['fleet', P.fleet], ['maintenance', P.maintenance],
  ['finance', P.finance], ['branches', P.branch],
];

/** Management dashboards (ADR-S020): the overview needs analytics:view, each dashboard its own permission too. */
export const analyticsRoutes = (
  <>
    <Route path="/analytics" element={<RequirePermission permission={P.view}><AnalyticsOverviewPage /></RequirePermission>} />
    {/* Embedded Superset dashboards of modules without a built-in one (ADR-S078); the API checks the module's permission. */}
    <Route path="/analytics/bi/:module" element={<RequirePermission permission={P.view}><BiModuleDashboardPage /></RequirePermission>} />
    {DASHBOARDS.map(([path, permission]) => (
      <Route key={path} path={`/analytics/${path}`}
        element={<RequirePermission permission={permission}><AnalyticsDomainPage path={path} /></RequirePermission>} />
    ))}
  </>
);
