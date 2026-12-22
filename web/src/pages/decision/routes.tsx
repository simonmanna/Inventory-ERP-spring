import { lazyPage as lazy } from '@/lib/lazy-page';
import { Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';

const DecisionOverviewPage = lazy(() => import('./OverviewPage').then((m) => ({ default: m.DecisionOverviewPage })));
const DecisionSetupPage = lazy(() => import('./SetupPage').then((m) => ({ default: m.DecisionSetupPage })));
const ScenariosPage = lazy(() => import('./ScenariosPage').then((m) => ({ default: m.ScenariosPage })));
const ScenarioPage = lazy(() => import('./ScenarioPage').then((m) => ({ default: m.ScenarioPage })));
const ComparePage = lazy(() => import('./ComparePage').then((m) => ({ default: m.ComparePage })));
const ForecastsPage = lazy(() => import('./ForecastsPage').then((m) => ({ default: m.ForecastsPage })));
const InsightsPage = lazy(() => import('./InsightsPage').then((m) => ({ default: m.InsightsPage })));
const DemandPage = lazy(() => import('./DemandPage').then((m) => ({ default: m.DemandPage })));
const CustomersPage = lazy(() => import('./CustomersPage').then((m) => ({ default: m.CustomersPage })));
const PlanningPage = lazy(() => import('./PlanningPage').then((m) => ({ default: m.PlanningPage })));
const ActionBoardPage = lazy(() => import('./ActionBoardPage').then((m) => ({ default: m.ActionBoardPage })));
const DecisionsPage = lazy(() => import('./DecisionsPage').then((m) => ({ default: m.DecisionsPage })));
const DecisionPage = lazy(() => import('./DecisionsPage').then((m) => ({ default: m.DecisionPage })));
const AdvisorPage = lazy(() => import('./AdvisorPage').then((m) => ({ default: m.AdvisorPage })));
const AnalysisPage = lazy(() => import('./AnalysisPage').then((m) => ({ default: m.AnalysisPage })));

const P = PERMISSIONS.decision;

/** Decision Center (ADR-S107): the overview needs decision:view; financial blocks are filtered by the server. */
export const decisionRoutes = (
  <>
    <Route path="/decision" element={<RequirePermission permission={P.view}><DecisionOverviewPage /></RequirePermission>} />
    <Route path="/decision/setup" element={<RequirePermission permission={P.view}><DecisionSetupPage /></RequirePermission>} />
    <Route path="/decision/forecasts" element={<RequirePermission permission={P.finance}><ForecastsPage /></RequirePermission>} />
    <Route path="/decision/actions" element={<RequirePermission permission={P.view}><ActionBoardPage /></RequirePermission>} />
    <Route path="/decision/decisions" element={<RequirePermission permission={P.view}><DecisionsPage /></RequirePermission>} />
    <Route path="/decision/decisions/:id" element={<RequirePermission permission={P.view}><DecisionPage /></RequirePermission>} />
    <Route path="/decision/advisor" element={<RequirePermission permission={P.view}><AdvisorPage /></RequirePermission>} />
    <Route path="/decision/analysis" element={<RequirePermission permission={P.finance}><AnalysisPage /></RequirePermission>} />
    <Route path="/decision/insights" element={<RequirePermission permission={P.view}><InsightsPage /></RequirePermission>} />
    <Route path="/decision/demand" element={<RequirePermission permission={P.view}><DemandPage /></RequirePermission>} />
    <Route path="/decision/customers" element={<RequirePermission permission={P.customers}><CustomersPage /></RequirePermission>} />
    <Route path="/decision/planning" element={<RequirePermission permission={P.finance}><PlanningPage /></RequirePermission>} />
    <Route path="/decision/scenarios" element={<RequirePermission permission={P.finance}><ScenariosPage /></RequirePermission>} />
    <Route path="/decision/scenarios/compare" element={<RequirePermission permission={P.finance}><ComparePage /></RequirePermission>} />
    <Route path="/decision/scenarios/:id" element={<RequirePermission permission={P.finance}><ScenarioPage /></RequirePermission>} />
  </>
);
