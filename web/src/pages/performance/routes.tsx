import { lazyPage as lazy } from '@/lib/lazy-page';
import { Outlet, Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';

const CompanyPage = lazy(() => import('./CompanyPage').then((m) => ({ default: m.CompanyPage })));
const ScorecardsPage = lazy(() => import('./ScorecardsPage').then((m) => ({ default: m.ScorecardsPage })));
const ScorecardPage = lazy(() => import('./ScorecardPage').then((m) => ({ default: m.ScorecardPage })));
const ScorecardNewPage = lazy(() => import('./ScorecardFormPage').then((m) => ({ default: m.ScorecardNewPage })));
const ScorecardEditPage = lazy(() => import('./ScorecardFormPage').then((m) => ({ default: m.ScorecardEditPage })));
const TargetChangePage = lazy(() => import('./ScorecardFormPage').then((m) => ({ default: m.TargetChangePage })));
const ActionsPage = lazy(() => import('./ActionsPage').then((m) => ({ default: m.ActionsPage })));
const MyGoalsPage = lazy(() => import('./MyGoalsPage').then((m) => ({ default: m.MyGoalsPage })));
const SetupPage = lazy(() => import('./SetupPage').then((m) => ({ default: m.SetupPage })));

const p = PERMISSIONS.performance;
export const PERF_ANY = [p.self, p.read, p.manage, p.manageAll];
export const PERF_OVERVIEW = [p.read, p.manage, p.manageAll];
const MANAGE = [p.manage, p.manageAll];
const guard = (permission: string | string[], el: JSX.Element) => <RequirePermission permission={permission}>{el}</RequirePermission>;

/** The margin of the HR pages beside them. */
const Page = () => <div className="p-4 sm:p-6"><Outlet /></div>;

/**
 * Performance and goals (ADR-S104). One scorecard has no guard: the approver named by the rules needs no permission, and
 * the server answers "not found" to everybody else.
 */
export const performanceRoutes = (
  <Route element={<Page />}>
    <Route path="/performance" element={guard(PERF_OVERVIEW, <CompanyPage />)} />
    <Route path="/performance/me" element={<MyGoalsPage />} />
    <Route path="/performance/scorecards" element={guard(PERF_ANY, <ScorecardsPage />)} />
    <Route path="/performance/scorecards/new" element={guard(MANAGE, <ScorecardNewPage />)} />
    <Route path="/performance/scorecards/:id" element={<ScorecardPage />} />
    <Route path="/performance/scorecards/:id/edit" element={guard(MANAGE, <ScorecardEditPage />)} />
    <Route path="/performance/scorecards/:id/change" element={guard(MANAGE, <TargetChangePage />)} />
    <Route path="/performance/actions" element={guard(PERF_ANY, <ActionsPage />)} />
    <Route path="/performance/setup" element={guard(p.configure, <SetupPage />)} />
  </Route>
);
