import { lazyPage as lazy } from '@/lib/lazy-page';
import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';

const DecisionOverviewPage = lazy(() => import('./OverviewPage').then((m) => ({ default: m.DecisionOverviewPage })));
const DecisionSetupPage = lazy(() => import('./SetupPage').then((m) => ({ default: m.DecisionSetupPage })));

const P = PERMISSIONS.decision;

/** Decision Center (ADR-S107): the overview needs decision:view; financial blocks are filtered by the server. */
export const decisionRoutes = (
  <>
    <Route path="/decision" element={<RequirePermission permission={P.view}><DecisionOverviewPage /></RequirePermission>} />
    <Route path="/decision/setup" element={<RequirePermission permission={P.view}><DecisionSetupPage /></RequirePermission>} />
  </>
);
