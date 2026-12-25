import { lazyPage as lazy } from '@/lib/lazy-page';
import { Navigate, Route } from 'react-router';
import { PERMISSIONS } from '@erp/shared';
import { RequirePermission } from '@/components/require-permission';

const SalesDashboardPage = lazy(() => import('./SalesDashboardPage').then((m) => ({ default: m.SalesDashboardPage })));
const SalesOrdersPage = lazy(() => import('./SalesOrdersPage').then((m) => ({ default: m.SalesOrdersPage })));
const SalesOrderPage = lazy(() => import('./SalesOrderPage').then((m) => ({ default: m.SalesOrderPage })));
const QuotationsPage = lazy(() => import('@/pages/crm/QuotationsPage').then((m) => ({ default: m.QuotationsPage })));
const QuotationEditorPage = lazy(() => import('@/pages/crm/QuotationEditorPage').then((m) => ({ default: m.QuotationEditorPage })));
const ProformasPage = lazy(() => import('./ProformasPage').then((m) => ({ default: m.ProformasPage })));
const ProformaPage = lazy(() => import('./ProformasPage').then((m) => ({ default: m.ProformaPage })));
const FieldPhonesPage = lazy(() => import('./FieldPhonesPage').then((m) => ({ default: m.FieldPhonesPage })));
const MeasurementsPage = lazy(() => import('./MeasurementsPage').then((m) => ({ default: m.MeasurementsPage })));
const MeasurementSheetPage = lazy(() => import('./MeasurementSheetPage').then((m) => ({ default: m.MeasurementSheetPage })));
const SalesSettingsPage = lazy(() => import('./SalesSettingsPage').then((m) => ({ default: m.SalesSettingsPage })));
const DeliveriesPage = lazy(() => import('./DeliveriesPages').then((m) => ({ default: m.DeliveriesPage })));
const DeliveryPage = lazy(() => import('./DeliveriesPages').then((m) => ({ default: m.DeliveryPage })));
const PricingToolsPage = lazy(() => import('./PricingToolsPage').then((m) => ({ default: m.PricingToolsPage })));
const CustomerDepositsPage = lazy(() => import('./CustomerDepositsPage').then((m) => ({ default: m.CustomerDepositsPage })));
const CreditNotesPage = lazy(() => import('./CreditNotesPage').then((m) => ({ default: m.CreditNotesPage })));
const QuarantinePage = lazy(() => import('./QuarantinePage').then((m) => ({ default: m.QuarantinePage })));
const CreditRequestsPage = lazy(() => import('./CreditRequestsPage').then((m) => ({ default: m.CreditRequestsPage })));
const StatementsPage = lazy(() => import('./StatementsPage').then((m) => ({ default: m.StatementsPage })));
const PricelistsPage = lazy(() => import('./PricelistsPage').then((m) => ({ default: m.PricelistsPage })));
const PricelistPage = lazy(() => import('./PricelistPage').then((m) => ({ default: m.PricelistPage })));
const MarginFloorsPage = lazy(() => import('./MarginFloorsPage').then((m) => ({ default: m.MarginFloorsPage })));
const CreditPage = lazy(() => import('./CreditPage').then((m) => ({ default: m.CreditPage })));
const BackordersPage = lazy(() => import('./BackordersPage').then((m) => ({ default: m.BackordersPage })));
const ComplaintsPage = lazy(() => import('./ReturnsPages').then((m) => ({ default: m.ComplaintsPage })));
const ReturnDetailPage = lazy(() => import('./ReturnsPages').then((m) => ({ default: m.ReturnDetailPage })));
const ReturnsPage = lazy(() => import('./ReturnsPages').then((m) => ({ default: m.ReturnsPage })));
const CollectionsPage = lazy(() => import('./CollectionsPage').then((m) => ({ default: m.CollectionsPage })));
const AgreementsPage = lazy(() => import('./AgreementsPages').then((m) => ({ default: m.AgreementsPage })));
const CommissionsPage = lazy(() => import('./commissions/CommissionsPage').then((m) => ({ default: m.CommissionsPage })));
const AnalyticsPage = lazy(() => import('./AnalyticsPage').then((m) => ({ default: m.AnalyticsPage })));
const PresentationPage = lazy(() => import('./PresentationPage').then((m) => ({ default: m.PresentationPage })));
const PortalAccessPage = lazy(() => import('./PortalAccessPage').then((m) => ({ default: m.PortalAccessPage })));
const SalesReportsHubPage = lazy(() => import('./reports/SalesReportsHubPage').then((m) => ({ default: m.SalesReportsHubPage })));
const SalesReportPage = lazy(() => import('./reports/SalesReportPage').then((m) => ({ default: m.SalesReportPage })));
const UnbilledAccrualsPage = lazy(() => import('./UnbilledAccrualsPage').then((m) => ({ default: m.UnbilledAccrualsPage })));

const P = PERMISSIONS.sales;

/** Sales / order-to-cash routes (ADR-S011); static segments before `:id`. */
export const salesRoutes = (
  <>
    <Route path="/sales" element={<RequirePermission permission={P.reportRead}><SalesDashboardPage /></RequirePermission>} />
    <Route path="/sales/orders" element={<RequirePermission permission={P.orderRead}><SalesOrdersPage /></RequirePermission>} />
    <Route path="/sales/orders/new" element={<RequirePermission permission={P.orderWrite}><SalesOrderPage /></RequirePermission>} />
    <Route path="/sales/orders/:id" element={<RequirePermission permission={P.orderRead}><SalesOrderPage /></RequirePermission>} />
    <Route path="/sales/direct" element={<RequirePermission permission={P.orderRead}><SalesOrdersPage direct /></RequirePermission>} />
    <Route path="/sales/direct/new" element={<RequirePermission permission={P.orderWrite}><SalesOrderPage /></RequirePermission>} />
    <Route path="/sales/direct/:id" element={<RequirePermission permission={P.orderRead}><SalesOrderPage /></RequirePermission>} />
    <Route path="/sales/quotations" element={<RequirePermission permission={P.quotationRead}><QuotationsPage /></RequirePermission>} />
    <Route path="/sales/quotations/new" element={<RequirePermission permission={P.quotationWrite}><QuotationEditorPage /></RequirePermission>} />
    <Route path="/sales/quotations/:id" element={<RequirePermission permission={P.quotationRead}><QuotationEditorPage /></RequirePermission>} />
    <Route path="/sales/measurements" element={<RequirePermission permission={P.measurementRead}><MeasurementsPage /></RequirePermission>} />
    <Route path="/sales/measurements/new" element={<RequirePermission permission={P.measurementWrite}><MeasurementSheetPage /></RequirePermission>} />
    <Route path="/sales/measurements/phones" element={<RequirePermission permission={P.fieldDeviceManage}><FieldPhonesPage /></RequirePermission>} />
    <Route path="/sales/measurements/:id" element={<RequirePermission permission={P.measurementRead}><MeasurementSheetPage /></RequirePermission>} />
    <Route path="/sales/proformas" element={<RequirePermission permission={P.orderRead}><ProformasPage /></RequirePermission>} />
    <Route path="/sales/proformas/:id" element={<RequirePermission permission={P.orderRead}><ProformaPage /></RequirePermission>} />
    <Route path="/sales/deliveries" element={<RequirePermission permission={P.deliveryRead}><DeliveriesPage /></RequirePermission>} />
    <Route path="/sales/deliveries/:id" element={<RequirePermission permission={P.deliveryRead}><DeliveryPage /></RequirePermission>} />
    <Route path="/sales/settings" element={<RequirePermission permission={P.configure}><SalesSettingsPage /></RequirePermission>} />
    <Route path="/sales/pricing-tools" element={<RequirePermission permission={P.pricingRead}><PricingToolsPage /></RequirePermission>} />
    <Route path="/sales/pricelists" element={<RequirePermission permission={P.pricingRead}><PricelistsPage /></RequirePermission>} />
    <Route path="/sales/pricelists/:id" element={<RequirePermission permission={P.pricingRead}><PricelistPage /></RequirePermission>} />
    <Route path="/sales/statements" element={<RequirePermission permission={P.collectionsRead}><StatementsPage /></RequirePermission>} />
    <Route path="/sales/collections" element={<RequirePermission permission={P.collectionsRead}><CollectionsPage /></RequirePermission>} />
    <Route path="/sales/reports" element={<RequirePermission permission={P.reportRead}><SalesReportsHubPage /></RequirePermission>} />
    <Route path="/sales/reports/:page" element={<RequirePermission permission={P.reportRead}><SalesReportPage /></RequirePermission>} />
    <Route path="/sales/unbilled-accruals" element={<RequirePermission permission={PERMISSIONS.report.accounting}><UnbilledAccrualsPage /></RequirePermission>} />
    <Route path="/sales/analytics" element={<RequirePermission permission={P.reportRead}><AnalyticsPage /></RequirePermission>} />
    <Route path="/sales/presentation" element={<RequirePermission permission={P.reportRead}><PresentationPage /></RequirePermission>} />
    <Route path="/sales/portal-access" element={<RequirePermission permission={P.portalManage}><PortalAccessPage /></RequirePermission>} />
    <Route path="/sales/agreements" element={<RequirePermission permission={P.agreementRead}><AgreementsPage /></RequirePermission>} />
    <Route path="/sales/commissions" element={<RequirePermission permission={P.commissionRead}><CommissionsPage /></RequirePermission>} />
    <Route path="/sales/deposits" element={<RequirePermission permission={PERMISSIONS.payment.read}><CustomerDepositsPage /></RequirePermission>} />
    <Route path="/sales/credit-notes" element={<RequirePermission permission={P.returnRead}><CreditNotesPage /></RequirePermission>} />
    <Route path="/sales/quarantine" element={<RequirePermission permission={P.returnRead}><QuarantinePage /></RequirePermission>} />
    <Route path="/sales/returns" element={<RequirePermission permission={P.returnRead}><ReturnsPage /></RequirePermission>} />
    <Route path="/sales/returns/:id" element={<RequirePermission permission={P.returnRead}><ReturnDetailPage /></RequirePermission>} />
    <Route path="/sales/complaints" element={<RequirePermission permission={P.complaintRead}><ComplaintsPage /></RequirePermission>} />
    <Route path="/sales/backorders" element={<RequirePermission permission={P.reportRead}><BackordersPage /></RequirePermission>} />
    <Route path="/sales/credit-requests" element={<RequirePermission permission={PERMISSIONS.credit.read}><CreditRequestsPage /></RequirePermission>} />
    <Route path="/sales/credit" element={<RequirePermission permission={PERMISSIONS.credit.read}><CreditPage /></RequirePermission>} />
    {/* ADR-S095: cash sales are retired; every sale is a sales order. Old links land on the order list. */}
    <Route path="/sales/cash" element={<Navigate to="/sales/orders" replace />} />
    <Route path="/sales/cash/*" element={<Navigate to="/sales/orders" replace />} />
    <Route path="/sales/cash-sales" element={<Navigate to="/sales/orders" replace />} />
    <Route path="/sales/cash-sales/*" element={<Navigate to="/sales/orders" replace />} />
    <Route path="/sales/branch-profiles" element={<Navigate to="/sales/orders" replace />} />
    <Route path="/sales/margin-floors" element={<RequirePermission permission={P.pricingRead}><MarginFloorsPage /></RequirePermission>} />
  </>
);
