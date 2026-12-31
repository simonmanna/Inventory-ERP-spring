import { installLinkPreload, lazyPage as lazy, registerRoutes } from '@/lib/lazy-page';
import { createRoutesFromElements, Navigate, Route, Routes } from 'react-router';
import { useAppLanguage } from '@/lib/i18n/use-app-language';
import { ProtectedRoute } from '@/components/protected-route';
import { AppShell } from '@/components/layout/app-shell';
import { PageOpeningBar, PageSuspense } from '@/components/page-loading';
import { crmRoutes } from '@/pages/crm/routes';
import { salesRoutes } from '@/pages/sales/routes';
import { dmsRoutes } from '@/pages/dms/routes';
import { helpdeskRoutes } from '@/pages/helpdesk/routes';
import { procurementPrintRoutes, procurementPublicRoutes, procurementRoutes } from '@/pages/procurement/routes';
import { precastRoutes } from '@/pages/manufacturing/precast/routes';
import { shopFloorRoutes } from '@/pages/manufacturing/shop-floor/routes';
import { planningBoardRoutes } from '@/pages/manufacturing/planning-board/routes';
import { mfgCostingRoutes } from '@/pages/manufacturing/costing/routes';
import { plmRoutes } from '@/pages/manufacturing/plm/routes';
import { performanceRoutes } from '@/pages/performance/routes';
import { RequirePermission } from '@/components/require-permission';
import { RequireReport } from '@/components/require-report';
import { PERMISSIONS } from '@erp/shared';
import { fleetRoutes } from '@/pages/fleet/routes';
import { qualityRoutes } from '@/pages/quality/routes';
import { qualityControlRoutes } from '@/pages/quality-control/routes';
import { quarryRoutes } from '@/pages/quarry/routes';
import { analyticsRoutes } from '@/pages/analytics/routes';
import { decisionRoutes } from '@/pages/decision/routes';
import { crushingRoutes } from '@/pages/crushing/routes';
import { processingRoutes } from '@/pages/processing/routes';
import { driverRoutes } from '@/pages/driver/routes';
import { portalRoutes } from '@/pages/portal/routes';
import { OPENING_ENTRY_PERMISSIONS } from '@/features/opening-balances/api';
import { AI_OPS_PATH, AI_OPS_ROUTE_PERMISSIONS } from '@/pages/ai-operations/access';
import { AiOperationsRedirect } from '@/pages/ai-operations/AiOperationsRedirect';

const LoginPage = lazy(() => import('@/pages/login').then((m) => ({ default: m.LoginPage })));
const DashboardPage = lazy(() => import('@/pages/dashboard').then((m) => ({ default: m.DashboardPage })));
const BusinessFlowPage = lazy(() => import('@/pages/flow/BusinessFlowPage').then((m) => ({ default: m.BusinessFlowPage })));
const PartnersPage = lazy(() => import('@/pages/partners').then((m) => ({ default: m.PartnersPage })));
const CustomersPage = lazy(() => import('@/pages/customers').then((m) => ({ default: m.CustomersPage })));
const CustomerDetailPage = lazy(() => import('@/pages/customers').then((m) => ({ default: m.CustomerDetailPage })));
const CustomerCreatePage = lazy(() => import('@/pages/customers').then((m) => ({ default: m.CustomerCreatePage })));
const SuppliersPage = lazy(() => import('@/pages/suppliers').then((m) => ({ default: m.SuppliersPage })));
const SupplierDetailPage = lazy(() => import('@/pages/suppliers').then((m) => ({ default: m.SupplierDetailPage })));
const SupplierCreatePage = lazy(() => import('@/pages/suppliers').then((m) => ({ default: m.SupplierCreatePage })));
const SupplierLedgerPage = lazy(() => import('@/pages/purchasing/supplier-ledger').then((m) => ({ default: m.SupplierLedgerPage })));
const ProductsPage = lazy(() => import('@/pages/products').then((m) => ({ default: m.ProductsPage })));
const UomPage = lazy(() => import('@/pages/uom').then((m) => ({ default: m.UomPage })));
const MenuPage = lazy(() => import('@/pages/menu').then((m) => ({ default: m.MenuPage })));
const MenuDetailPage = lazy(() => import('@/pages/menu/MenuDetailPage'));
const ModifiersPage = lazy(() => import('@/pages/menu/ModifiersPage'));
const ComboListPage = lazy(() => import('@/pages/pos/ComboListPage'));
const AccompanimentGroupsPage = lazy(() => import('@/pages/menu/AccompanimentGroupsPage'));
const SettingsPage = lazy(() => import('@/pages/settings').then((m) => ({ default: m.SettingsPage })));
const DevCompanySettingsPage = lazy(() => import('@/pages/settings/DevCompanySettingsPage').then((m) => ({ default: m.DevCompanySettingsPage })));
const CompanySettingsPage = lazy(() => import('@/pages/settings/CompanySettingsPage').then((m) => ({ default: m.CompanySettingsPage })));
const LicensePage = lazy(() => import('@/pages/settings/LicensePage').then((m) => ({ default: m.LicensePage })));
const ReceiptSettingsPage = lazy(() => import('@/pages/pos/ReceiptSettingsPage').then((m) => ({ default: m.ReceiptSettingsPage })));
const DevicesPage = lazy(() => import('@/pages/pos/DevicesPage').then((m) => ({ default: m.DevicesPage })));
const FieldSalesPage = lazy(() => import('@/pages/sales/FieldSalesPage').then((m) => ({ default: m.FieldSalesPage })));
const OfflineSalesReviewPage = lazy(() => import('@/pages/sales/OfflineSalesReviewPage').then((m) => ({ default: m.OfflineSalesReviewPage })));
const OfflinePaymentsPage = lazy(() => import('@/pages/sales/OfflinePaymentsPage').then((m) => ({ default: m.OfflinePaymentsPage })));
const StockTabletPage = lazy(() => import('@/pages/warehouse/StockTabletPage').then((m) => ({ default: m.StockTabletPage })));
const OfflineDiscrepanciesPage = lazy(() => import('@/pages/warehouse/OfflineDiscrepanciesPage').then((m) => ({ default: m.OfflineDiscrepanciesPage })));
const SyncStatusPage = lazy(() => import('@/pages/pos/SyncStatusPage').then((m) => ({ default: m.SyncStatusPage })));
const DeadLettersPage = lazy(() => import('@/pages/pos/DeadLettersPage').then((m) => ({ default: m.DeadLettersPage })));
const InventoryIntegrityPage = lazy(() => import('@/pages/inventory/InventoryIntegrityPage').then((m) => ({ default: m.InventoryIntegrityPage })));
const PostingMonitorPage = lazy(() => import('@/pages/pos/PostingMonitorPage').then((m) => ({ default: m.PostingMonitorPage })));
const ApprovalsPage = lazy(() => import('@/pages/approvals').then((m) => ({ default: m.ApprovalsPage })));
const ApprovalPoliciesPage = lazy(() => import('@/pages/approval-policies').then((m) => ({ default: m.ApprovalPoliciesPage })));
const ApprovalWorkflowsPage = lazy(() => import('@/pages/approval-workflows').then((m) => ({ default: m.ApprovalWorkflowsPage })));
const ApprovalControlsPage = lazy(() => import('@/pages/approval-controls').then((m) => ({ default: m.ApprovalControlsPage })));
const DocumentNumberingPage = lazy(() => import('@/pages/settings/DocumentNumberingPage').then((m) => ({ default: m.DocumentNumberingPage })));
const RecurringPage = lazy(() => import('@/pages/recurring').then((m) => ({ default: m.RecurringPage })));
const WebhooksPage = lazy(() => import('@/pages/webhooks').then((m) => ({ default: m.WebhooksPage })));
const FilesPage = lazy(() => import('@/pages/files').then((m) => ({ default: m.FilesPage })));
const ModulesPage = lazy(() => import('@/pages/modules').then((m) => ({ default: m.ModulesPage })));
const BackupPage = lazy(() => import('@/pages/settings/BackupPage').then((m) => ({ default: m.BackupPage })));
const AssetDashboardPage = lazy(() => import('@/pages/fixed-asset/AssetDashboardPage').then((m) => ({ default: m.AssetDashboardPage })));
const AssetCategoriesPage = lazy(() => import('@/pages/fixed-asset/AssetCategoriesPage').then((m) => ({ default: m.AssetCategoriesPage })));
const AssetsPage = lazy(() => import('@/pages/fixed-asset/AssetsPage').then((m) => ({ default: m.AssetsPage })));
const AssetDetailPage = lazy(() => import('@/pages/fixed-asset/AssetDetailPage').then((m) => ({ default: m.AssetDetailPage })));
const DepreciationRunPage = lazy(() => import('@/pages/fixed-asset/DepreciationRunPage').then((m) => ({ default: m.DepreciationRunPage })));
const AssetImportPage = lazy(() => import('@/pages/fixed-asset/AssetImportPage').then((m) => ({ default: m.AssetImportPage })));
const ProductionDashboardPage = lazy(() => import('@/pages/manufacturing/ProductionDashboardPage').then((m) => ({ default: m.ProductionDashboardPage })));
const BomsPage = lazy(() => import('@/pages/manufacturing/BomsPage').then((m) => ({ default: m.BomsPage })));
const ProductionOrdersPage = lazy(() => import('@/pages/manufacturing/ProductionOrdersPage').then((m) => ({ default: m.ProductionOrdersPage })));
const ProductionOrderDetailPage = lazy(() => import('@/pages/manufacturing/ProductionOrderDetailPage').then((m) => ({ default: m.ProductionOrderDetailPage })));
const ManufacturingPlanningPage = lazy(() => import('@/pages/manufacturing/ManufacturingPlanningPage').then((m) => ({ default: m.ManufacturingPlanningPage })));
const ManufacturingReportsPage = lazy(() => import('@/pages/manufacturing/ManufacturingReportsPage').then((m) => ({ default: m.ManufacturingReportsPage })));
const ManufacturingResourcesPage = lazy(() => import('@/pages/manufacturing/ManufacturingResourcesPage').then((m) => ({ default: m.ManufacturingResourcesPage })));
const MrpPage = lazy(() => import('@/pages/manufacturing/MrpPage').then((m) => ({ default: m.MrpPage })));
const ShopFloorPage = lazy(() => import('@/pages/manufacturing/ShopFloorPage').then((m) => ({ default: m.ShopFloorPage })));
const BomDetailPage = lazy(() => import('@/pages/manufacturing/BomDetailPage').then((m) => ({ default: m.BomDetailPage })));
const EngineeringChangesPage = lazy(() => import('@/pages/manufacturing/EngineeringChangesPage').then((m) => ({ default: m.EngineeringChangesPage })));
const StageWipReportPage = lazy(() => import('@/pages/manufacturing/StageWipReportPage').then((m) => ({ default: m.StageWipReportPage })));
const ChartOfAccountsPage = lazy(() => import('@/pages/accounting/chart-of-accounts').then((m) => ({ default: m.ChartOfAccountsPage })));
const AccountDetailPage = lazy(() => import('@/pages/accounting/AccountDetailPage').then((m) => ({ default: m.AccountDetailPage })));
const CashFlowReportPage = lazy(() => import('@/pages/accounting/cash-flow-report').then((m) => ({ default: m.CashFlowReportPage })));
const MoneyOverviewPage = lazy(() => import('@/pages/money/MoneyOverviewPage').then((m) => ({ default: m.MoneyOverviewPage })));
const MoneyAccountsPage = lazy(() => import('@/pages/money/MoneyAccountsPage').then((m) => ({ default: m.MoneyAccountsPage })));
const MoneyAccountDetailPage = lazy(() => import('@/pages/money/MoneyAccountDetailPage').then((m) => ({ default: m.MoneyAccountDetailPage })));
const MoneyActivityPage = lazy(() => import('@/pages/money/MoneyActivityPage').then((m) => ({ default: m.MoneyActivityPage })));
const MoneySettlementsPage = lazy(() => import('@/pages/money/MoneySettlementsPage').then((m) => ({ default: m.MoneySettlementsPage })));
const PaymentMethodsSettingsPage = lazy(() => import('@/pages/settings/PaymentMethodsSettingsPage').then((m) => ({ default: m.PaymentMethodsSettingsPage })));
const RegistersSettingsPage = lazy(() => import('@/pages/settings/RegistersSettingsPage').then((m) => ({ default: m.RegistersSettingsPage })));
const AccountMappingsPage = lazy(() => import('@/pages/accounting/account-mappings').then((m) => ({ default: m.AccountMappingsPage })));
const AccountCategoriesPage = lazy(() => import('@/pages/accounting/account-categories').then((m) => ({ default: m.AccountCategoriesPage })));
const JournalEntriesPage = lazy(() => import('@/pages/accounting/journal-entries').then((m) => ({ default: m.JournalEntriesPage })));
const GeneralLedgerPage = lazy(() => import('@/pages/accounting/general-ledger').then((m) => ({ default: m.GeneralLedgerPage })));
const ProfitAndLossPage = lazy(() => import('@/pages/accounting/profit-and-loss').then((m) => ({ default: m.ProfitAndLossPage })));
const CashFlowPage = lazy(() => import('@/pages/accounting/cash-flow').then((m) => ({ default: m.CashFlowPage })));
const AccountLedgerPage = lazy(() => import('@/pages/accounting/account-ledger').then((m) => ({ default: m.AccountLedgerPage })));
const TieOutPage = lazy(() => import('@/pages/accounting/tieout').then((m) => ({ default: m.TieOutPage })));
const PosGlReconciliationPage = lazy(() => import('@/pages/accounting/pos-gl-reconciliation').then((m) => ({ default: m.PosGlReconciliationPage })));
const AuditLogPage = lazy(() => import('@/pages/accounting/audit-log').then((m) => ({ default: m.AuditLogPage })));
const FiscalPeriodsPage = lazy(() => import('@/pages/accounting/fiscal-periods'));
const FiscalYearsPage = lazy(() => import('@/pages/accounting/fiscal-years'));
const FiscalYearClosePage = lazy(() => import('@/pages/accounting/fiscal-year-close'));
const AnalyticDimensionsPage = lazy(() => import('@/pages/accounting/analytic-dimensions'));
const IntercompanyPage = lazy(() => import('@/pages/accounting/intercompany'));
const CustomFieldsPage = lazy(() => import('@/pages/settings/custom-fields'));
const CustomObjectRecordsPage = lazy(() => import('@/pages/settings/custom-object-records'));
const PrintTemplatesPage = lazy(() => import('@/pages/settings/print-templates'));
const AutomationRulesPage = lazy(() => import('@/pages/settings/automation-rules'));
const NotificationRoutingPage = lazy(() => import('@/pages/settings/NotificationRoutingPage').then((m) => ({ default: m.NotificationRoutingPage })));
const ApiClientsPage = lazy(() => import('@/pages/settings/api-clients'));
const TaxesPage = lazy(() => import('@/pages/accounting/taxes'));
const WithholdingCertificatesPage = lazy(() => import('@/pages/accounting/withholding-certificates'));
const PaymentTermsPage = lazy(() => import('@/pages/accounting/payment-terms'));
const FiscalPositionsPage = lazy(() => import('@/pages/accounting/fiscal-positions'));
const RecurringEntriesPage = lazy(() => import('@/pages/accounting/recurring-entries'));
const DeferralsPage = lazy(() => import('@/pages/accounting/deferrals'));
const CostCentersPage = lazy(() => import('@/pages/accounting/cost-centers').then((m) => ({ default: m.CostCentersPage })));
const CurrencyPage = lazy(() => import('@/pages/accounting/currency').then((m) => ({ default: m.CurrencyPage })));
const InventoryValuationPage = lazy(() => import('@/pages/accounting/inventory-valuation').then((m) => ({ default: m.InventoryValuationPage })));
const LedgerIntegrityPage = lazy(() => import('@/pages/accounting/ledger-integrity').then((m) => ({ default: m.LedgerIntegrityPage })));
const InventoryGlTieOutPage = lazy(() => import('@/pages/accounting/inventory-gl-tieout').then((m) => ({ default: m.InventoryGlTieOutPage })));
const YearEndClosePage = lazy(() => import('@/pages/accounting/year-end-close').then((m) => ({ default: m.YearEndClosePage })));
const PeriodEndPage = lazy(() => import('@/pages/accounting/period-end').then((m) => ({ default: m.PeriodEndPage })));
const PeriodCloseChecklistPage = lazy(() => import('@/pages/accounting/period-close-checklist').then((m) => ({ default: m.PeriodCloseChecklistPage })));
const TrialBalancePage = lazy(() => import('@/pages/accounting/trial-balance').then((m) => ({ default: m.TrialBalancePage })));
const BudgetsPage = lazy(() => import('@/pages/accounting/budgets').then((m) => ({ default: m.BudgetsPage })));
const BudgetDetailPage = lazy(() => import('@/pages/accounting/budget-detail').then((m) => ({ default: m.BudgetDetailPage })));
const OpeningBalancesPage = lazy(() => import('@/pages/accounting/opening-balances').then((m) => ({ default: m.OpeningBalancesPage })));
const OpeningBalanceEntryPage = lazy(() => import('@/pages/accounting/opening-balance-entry').then((m) => ({ default: m.OpeningBalanceEntryPage })));
const QuickbooksImportPage = lazy(() => import('@/pages/accounting/quickbooks').then((m) => ({ default: m.QuickbooksImportPage })));
const TaxReportPage = lazy(() => import('@/pages/accounting/tax-report').then((m) => ({ default: m.TaxReportPage })));
const FxTreasuryPage = lazy(() => import('@/pages/accounting/fx-treasury'));
const FxReportPage = lazy(() => import('@/pages/accounting/fx-report'));
const BankReconciliationPage = lazy(() => import('@/pages/accounting/bank-reconciliation').then((m) => ({ default: m.BankReconciliationPage })));
const ConsolidatedReportPage = lazy(() => import('@/pages/accounting/consolidated-report').then((m) => ({ default: m.ConsolidatedReportPage })));
const StatementsPage = lazy(() => import('@/pages/invoicing/statements').then((m) => ({ default: m.StatementsPage })));
const DetailedAccountingReportPage = lazy(() => import('@/pages/accounting/detailed-report').then((m) => ({ default: m.DetailedAccountingReportPage })));
const BalanceSheetPage = lazy(() => import('@/pages/accounting/balance-sheet').then((m) => ({ default: m.BalanceSheetPage })));
const InvoicesPage = lazy(() => import('@/pages/invoicing/invoices').then((m) => ({ default: m.InvoicesPage })));
const InvoiceCreatePage = lazy(() => import('@/pages/invoicing/invoice-create').then((m) => ({ default: m.InvoiceCreatePage })));
const InvoiceDetailPage = lazy(() => import('@/pages/invoicing/invoice-detail').then((m) => ({ default: m.InvoiceDetailPage })));
const OrdersPage = lazy(() => import('@/pages/orders/orders').then((m) => ({ default: m.OrdersPage })));
const CommunicationInboxPage = lazy(() => import('@/pages/communication/inbox'));
const CommunicationRulesPage = lazy(() => import('@/pages/communication/rules'));
const CommunicationChannelsPage = lazy(() => import('@/pages/communication/channels'));
const OrderCreatePage = lazy(() => import('@/pages/orders/order-create').then((m) => ({ default: m.OrderCreatePage })));
const OrderDetailPage = lazy(() => import('@/pages/orders/order-detail').then((m) => ({ default: m.OrderDetailPage })));
const ArAgingPage = lazy(() => import('@/pages/invoicing/ar-aging').then((m) => ({ default: m.ArAgingPage })));
const CreditControlPage = lazy(() => import('@/pages/invoicing/credit-control').then((m) => ({ default: m.CreditControlPage })));
const CreditNotesPage = lazy(() => import('@/pages/invoicing/credit-notes').then((m) => ({ default: m.CreditNotesPage })));
const CreditNoteCreatePage = lazy(() => import('@/pages/invoicing/credit-note-create').then((m) => ({ default: m.CreditNoteCreatePage })));
const CreditNoteDetailPage = lazy(() => import('@/pages/invoicing/credit-note-detail').then((m) => ({ default: m.CreditNoteDetailPage })));
const PaymentsPage = lazy(() => import('@/pages/invoicing/payments').then((m) => ({ default: m.PaymentsPage })));
const MobileMoneyPage = lazy(() => import('@/pages/invoicing/MobileMoneyPage').then((m) => ({ default: m.MobileMoneyPage })));
const BankImportPage = lazy(() => import('@/pages/money/BankImportPage').then((m) => ({ default: m.BankImportPage })));
const LabelPrintPage = lazy(() => import('@/pages/labels/LabelPrintPage').then((m) => ({ default: m.LabelPrintPage })));
const ReceivePaymentPage = lazy(() => import('@/pages/invoicing/receive-payment').then((m) => ({ default: m.ReceivePaymentPage })));
const PaymentDetailPage = lazy(() => import('@/pages/invoicing/payment-detail').then((m) => ({ default: m.PaymentDetailPage })));
const ReceiptsPage = lazy(() => import('@/pages/pos/ReceiptsPage').then((m) => ({ default: m.ReceiptsPage })));
const FiscalQueuePage = lazy(() => import('@/pages/pos/FiscalQueuePage').then((m) => ({ default: m.FiscalQueuePage })));
const ReceiptDetailPage = lazy(() => import('@/pages/pos/ReceiptDetailPage').then((m) => ({ default: m.ReceiptDetailPage })));
const ReturnsPage = lazy(() => import('@/pages/returns/ReturnsPage').then((m) => ({ default: m.ReturnsPage })));
const NewReturnPage = lazy(() => import('@/pages/returns/NewReturnPage').then((m) => ({ default: m.NewReturnPage })));
const ReturnDetailPage = lazy(() => import('@/pages/returns/ReturnDetailPage').then((m) => ({ default: m.ReturnDetailPage })));
const ReceivablesPage = lazy(() => import('@/pages/pos/ReceivablesPage').then((m) => ({ default: m.ReceivablesPage })));
const ExchangeRatesPage = lazy(() => import('@/pages/pos/ExchangeRatesPage').then((m) => ({ default: m.ExchangeRatesPage })));
const PosSettingsPage = lazy(() => import('@/pages/pos/SettingsPage').then((m) => ({ default: m.PosSettingsPage })));
const ExpensesPage = lazy(() => import('@/pages/expenses/ExpensesPage').then((m) => ({ default: m.ExpensesPage })));
const ExpensesReportPage = lazy(() => import('@/pages/expenses/ExpensesReportPage'));
const ExpenseCategoriesPage = lazy(() => import('@/pages/expenses/ExpenseCategoriesPage'));
const ExpenseClaimsPage = lazy(() => import('@/pages/expenses/ExpenseClaimsPage'));
const PettyCashPage = lazy(() => import('@/pages/expenses/PettyCashPage'));
const ExpenseSchedulesPage = lazy(() => import('@/pages/expenses/ExpenseSchedulesPage'));
const ExpenseControlsPage = lazy(() => import('@/pages/expenses/ExpenseControlsPage'));
const ExpenseInsightsPage = lazy(() => import('@/pages/expenses/ExpenseInsightsPage'));
const SupplierPaymentsPage = lazy(() => import('@/pages/purchasing/supplier-payments').then((m) => ({ default: m.SupplierPaymentsPage })));
const VendorBillsPage = lazy(() => import('@/pages/purchasing/vendor-bills').then((m) => ({ default: m.VendorBillsPage })));
const VendorBillEditPage = lazy(() => import('@/pages/purchasing/vendor-bill-edit').then((m) => ({ default: m.VendorBillEditPage })));
const VendorBillDetailPage = lazy(() => import('@/pages/purchasing/vendor-bill-detail').then((m) => ({ default: m.VendorBillDetailPage })));
const ApAgingPage = lazy(() => import('@/pages/purchasing/ap-aging').then((m) => ({ default: m.ApAgingPage })));
const PaymentSchedulePage = lazy(() => import('@/pages/purchasing/payment-schedule').then((m) => ({ default: m.PaymentSchedulePage })));
const JournalsPage = lazy(() => import('@/pages/accounting/journals').then((m) => ({ default: m.JournalsPage })));
const JournalDetailPage = lazy(() => import('@/pages/accounting/JournalDetailPage').then((m) => ({ default: m.JournalDetailPage })));
const JournalEditPage = lazy(() => import('@/pages/accounting/JournalEditPage').then((m) => ({ default: m.JournalEditPage })));
const JournalEntryCreatePage = lazy(() => import('@/pages/accounting/journal-entry-create').then((m) => ({ default: m.JournalEntryCreatePage })));
const JournalEntryDetailPage = lazy(() => import('@/pages/accounting/journal-entry-detail').then((m) => ({ default: m.JournalEntryDetailPage })));
const InventoryPostingRulesPage = lazy(() => import('@/pages/accounting/inventory-posting-rules').then((m) => ({ default: m.InventoryPostingRulesPage })));
const ProductEditPage = lazy(() => import('@/pages/products/ProductEditPage').then((m) => ({ default: m.ProductEditPage })));
const ProcurementBudgetsPage = lazy(() => import('@/pages/procurement/procurement-budgets').then((m) => ({ default: m.ProcurementBudgetsPage })));
const ProcurementDelegationsPage = lazy(() => import('@/pages/procurement/procurement-delegations').then((m) => ({ default: m.ProcurementDelegationsPage })));
const CostPoliciesPage = lazy(() => import('@/pages/costing/CostPoliciesPage').then((m) => ({ default: m.CostPoliciesPage })));
const StandardCostsPage = lazy(() => import('@/pages/costing/StandardCostsPage').then((m) => ({ default: m.StandardCostsPage })));
const AdvancedCostingPage = lazy(() => import('@/pages/costing/AdvancedCostingPage').then((m) => ({ default: m.AdvancedCostingPage })));
const CostingSettingsPage = lazy(() => import('@/pages/costing/CostingSettingsPage').then((m) => ({ default: m.CostingSettingsPage })));
const CostAllocationPage = lazy(() => import('@/pages/costing/CostAllocationPage').then((m) => ({ default: m.CostAllocationPage })));
const CostOperationsPage = lazy(() => import('@/pages/costing/CostOperationsPage').then((m) => ({ default: m.CostOperationsPage })));
const CostClosePage = lazy(() => import('@/pages/costing/CostClosePage').then((m) => ({ default: m.CostClosePage })));
const ProfitabilityPage = lazy(() => import('@/pages/costing/ProfitabilityPage').then((m) => ({ default: m.ProfitabilityPage })));
const CostExplanationPage = lazy(() => import('@/pages/inventory/CostExplanationPage').then((m) => ({ default: m.CostExplanationPage })));
const ProcessCostingPage = lazy(() => import('@/pages/costing/ProcessCostingPage').then((m) => ({ default: m.ProcessCostingPage })));
const CostCenterAccountingPage = lazy(() => import('@/pages/costing/CostCenterAccountingPage').then((m) => ({ default: m.CostCenterAccountingPage })));
const SupplierPerformancePage = lazy(() => import('@/pages/procurement/supplier-performance').then((m) => ({ default: m.SupplierPerformancePage })));
const InventoryItemsPage = lazy(() => import('@/pages/inventory/InventoryItemsPage').then((m) => ({ default: m.InventoryItemsPage })));
const InventoryDetailPage = lazy(() => import('@/pages/inventory/InventoryDetailPage'));
const SerialLookupPage = lazy(() => import('@/pages/inventory/SerialLookupPage'));
const ProductImportPage = lazy(() => import('@/pages/products/ProductImportPage'));
const CountSheetPrintPage = lazy(() => import('@/pages/inventory/CountSheetPrintPage'));
const StockAdjustmentsPage = lazy(() => import('@/pages/inventory/StockAdjustmentsPage').then((m) => ({ default: m.StockAdjustmentsPage })));
const StockOutsPage = lazy(() => import('@/pages/inventory/StockOutsPage').then((m) => ({ default: m.StockOutsPage })));
const WastePage = lazy(() => import('@/pages/inventory/WastePage').then((m) => ({ default: m.WastePage })));
const StockTransfersPage = lazy(() => import('@/pages/inventory/StockTransfersPage').then((m) => ({ default: m.StockTransfersPage })));
const InventoryCountPage = lazy(() => import('@/pages/inventory/InventoryCountPage').then((m) => ({ default: m.InventoryCountPage })));
const OpeningStockImportPage = lazy(() => import('@/pages/inventory/OpeningStockImportPage').then((m) => ({ default: m.OpeningStockImportPage })));
const InventoryReportsPage = lazy(() => import('@/pages/inventory/InventoryReportsPage').then((m) => ({ default: m.InventoryReportsPage })));
const BottleCountPage = lazy(() => import('@/pages/beverage/BottleCountPage').then((m) => ({ default: m.BottleCountPage })));
const BeverageDashboardPage = lazy(() => import('@/pages/beverage/BeverageDashboardPage').then((m) => ({ default: m.BeverageDashboardPage })));
const RentalDashboardPage = lazy(() => import('@/pages/rental/RentalDashboardPage').then((m) => ({ default: m.RentalDashboardPage })));
const RentalAgreementsPage = lazy(() => import('@/pages/rental/RentalAgreementsPage').then((m) => ({ default: m.RentalAgreementsPage })));
const RentalAgreementCreatePage = lazy(() => import('@/pages/rental/RentalAgreementCreatePage').then((m) => ({ default: m.RentalAgreementCreatePage })));
const RentalAgreementDetailPage = lazy(() => import('@/pages/rental/RentalAgreementDetailPage').then((m) => ({ default: m.RentalAgreementDetailPage })));
const GateCheckPage = lazy(() => import('@/pages/gate-pass/GateCheckPage').then((m) => ({ default: m.GateCheckPage })));
const GatePassesPage = lazy(() => import('@/pages/gate-pass/GatePassesPage').then((m) => ({ default: m.GatePassesPage })));
const RentalUnitsPage = lazy(() => import('@/pages/rental/RentalUnitsPage').then((m) => ({ default: m.RentalUnitsPage })));
const RentalCatalogPage = lazy(() => import('@/pages/rental/RentalCatalogPage').then((m) => ({ default: m.RentalCatalogPage })));
const RentalReturnsPage = lazy(() => import('@/pages/rental/RentalReturnsPage').then((m) => ({ default: m.RentalReturnsPage })));
const RentalReportsPage = lazy(() => import('@/pages/rental/RentalReportsPage').then((m) => ({ default: m.RentalReportsPage })));
const PortalAccountsPage = lazy(() => import('@/pages/portal/PortalAccountsPage').then((m) => ({ default: m.PortalAccountsPage })));
const RepairDashboardPage = lazy(() => import('@/pages/repair/RepairDashboardPage').then((m) => ({ default: m.RepairDashboardPage })));
const RepairOrdersPage = lazy(() => import('@/pages/repair/RepairOrdersPage').then((m) => ({ default: m.RepairOrdersPage })));
const RepairOrderCreatePage = lazy(() => import('@/pages/repair/RepairOrderCreatePage').then((m) => ({ default: m.RepairOrderCreatePage })));
const RepairOrderDetailPage = lazy(() => import('@/pages/repair/RepairOrderDetailPage').then((m) => ({ default: m.RepairOrderDetailPage })));
const RepairTechniciansPage = lazy(() => import('@/pages/repair/RepairTechniciansPage').then((m) => ({ default: m.RepairTechniciansPage })));
const RepairLabourPage = lazy(() => import('@/pages/repair/RepairLabourPage').then((m) => ({ default: m.RepairLabourPage })));
const RepairJobsPage = lazy(() => import('@/pages/repair/RepairJobsPage').then((m) => ({ default: m.RepairJobsPage })));
const RepairWarrantiesPage = lazy(() => import('@/pages/repair/RepairWarrantiesPage').then((m) => ({ default: m.RepairWarrantiesPage })));
const RepairContractsPage = lazy(() => import('@/pages/repair/RepairContractsPage').then((m) => ({ default: m.RepairContractsPage })));
const RepairReportsPage = lazy(() => import('@/pages/repair/RepairReportsPage').then((m) => ({ default: m.RepairReportsPage })));
const HrDashboardPage = lazy(() => import('@/pages/hr/HrDashboardPage').then((m) => ({ default: m.HrDashboardPage })));
const HrEmployeesPage = lazy(() => import('@/pages/hr/HrEmployeesPage').then((m) => ({ default: m.HrEmployeesPage })));
const HrEmployeeDetailPage = lazy(() => import('@/pages/hr/HrEmployeeDetailPage').then((m) => ({ default: m.HrEmployeeDetailPage })));
const HrDepartmentsPage = lazy(() => import('@/pages/hr/HrDepartmentsPage').then((m) => ({ default: m.HrDepartmentsPage })));
const HrTeamsPage = lazy(() => import('@/pages/hr/HrTeamsPage').then((m) => ({ default: m.HrTeamsPage })));
const HrAttendanceCheckPage = lazy(() => import('@/pages/hr/HrAttendanceCheckPage').then((m) => ({ default: m.HrAttendanceCheckPage })));
const HrPositionsPage = lazy(() => import('@/pages/hr/HrPositionsPage').then((m) => ({ default: m.HrPositionsPage })));
const HrShiftsPage = lazy(() => import('@/pages/hr/HrShiftsPage').then((m) => ({ default: m.HrShiftsPage })));
const HrAttendancePage = lazy(() => import('@/pages/hr/HrAttendancePage').then((m) => ({ default: m.HrAttendancePage })));
const HrTimesheetsPage = lazy(() => import('@/pages/hr/HrTimesheetsPage').then((m) => ({ default: m.HrTimesheetsPage })));
const HrLeavePage = lazy(() => import('@/pages/hr/HrLeavePage').then((m) => ({ default: m.HrLeavePage })));
const HrHolidaysPage = lazy(() => import('@/pages/hr/HrHolidaysPage').then((m) => ({ default: m.HrHolidaysPage })));
const HrPayrollPage = lazy(() => import('@/pages/hr/HrPayrollPage').then((m) => ({ default: m.HrPayrollPage })));
const HrPayrollSettingsPage = lazy(() => import('@/pages/hr/HrPayrollSettingsPage').then((m) => ({ default: m.HrPayrollSettingsPage })));
const HrPayslipsPage = lazy(() => import('@/pages/hr/HrPayslipsPage').then((m) => ({ default: m.HrPayslipsPage })));
const HrAdvancesLoansPage = lazy(() => import('@/pages/hr/HrAdvancesLoansPage').then((m) => ({ default: m.HrAdvancesLoansPage })));
const HrReportsPage = lazy(() => import('@/pages/hr/HrReportsPage').then((m) => ({ default: m.HrReportsPage })));
const HrTeamPage = lazy(() => import('@/pages/hr/HrTeamPage').then((m) => ({ default: m.HrTeamPage })));
const HrDocumentsPage = lazy(() => import('@/pages/hr/HrDocumentsPage').then((m) => ({ default: m.HrDocumentsPage })));
const HrTrainingPage = lazy(() => import('@/pages/hr/HrTrainingPage').then((m) => ({ default: m.HrTrainingPage })));
const HrSelfServicePage = lazy(() => import('@/pages/hr/HrSelfServicePage').then((m) => ({ default: m.HrSelfServicePage })));
const HrRecruitmentPage = lazy(() => import('@/pages/hr/HrRecruitmentPage').then((m) => ({ default: m.HrRecruitmentPage })));
const HrOnboardingPage = lazy(() => import('@/pages/hr/HrOnboardingPage').then((m) => ({ default: m.HrOnboardingPage })));
const HrContractsPage = lazy(() => import('@/pages/hr/HrContractsPage').then((m) => ({ default: m.HrContractsPage })));
const HrReviewsPage = lazy(() => import('@/pages/hr/HrReviewsPage').then((m) => ({ default: m.HrReviewsPage })));
const HrCompensationPage = lazy(() => import('@/pages/hr/HrCompensationPage').then((m) => ({ default: m.HrCompensationPage })));
const HrPayrollOperationsPage = lazy(() => import('@/pages/hr/HrPayrollOperationsPage').then((m) => ({ default: m.HrPayrollOperationsPage })));
const HrLeavePoliciesPage = lazy(() => import('@/pages/hr/HrLeavePoliciesPage').then((m) => ({ default: m.HrLeavePoliciesPage })));
const HrTimeReviewPage = lazy(() => import('@/pages/hr/HrTimeReviewPage').then((m) => ({ default: m.HrTimeReviewPage })));
const HrSeparationsPage = lazy(() => import('@/pages/hr/HrSeparationsPage').then((m) => ({ default: m.HrSeparationsPage })));
const HrRequestsPage = lazy(() => import('@/pages/hr/HrRequestsPage').then((m) => ({ default: m.HrRequestsPage })));
const HrMyRequestsPage = lazy(() => import('@/pages/hr/HrMyRequestsPage').then((m) => ({ default: m.HrMyRequestsPage })));
const HrTalentPage = lazy(() => import('@/pages/hr/HrTalentPage').then((m) => ({ default: m.HrTalentPage })));
const HrWorkforceAnalyticsPage = lazy(() => import('@/pages/hr/HrWorkforceAnalyticsPage').then((m) => ({ default: m.HrWorkforceAnalyticsPage })));
const StockLedgerPage = lazy(() => import('@/pages/inventory/StockLedgerPage').then((m) => ({ default: m.StockLedgerPage })));
const StockMovementDetailPage = lazy(() => import('@/pages/inventory/StockMovementDetailPage').then((m) => ({ default: m.StockMovementDetailPage })));
const LocationsPage = lazy(() => import('@/pages/inventory/LocationsPage'));
const StockReservationsPage = lazy(() => import('@/pages/inventory/StockReservationsPage').then((m) => ({ default: m.StockReservationsPage })));
const ProductSpecsPage = lazy(() => import('@/pages/products/ProductSpecsPage').then((m) => ({ default: m.ProductSpecsPage })));
const ReplenishmentPage = lazy(() => import('@/pages/inventory/ReplenishmentPage').then((m) => ({ default: m.ReplenishmentPage })));
const WarehousePage = lazy(() => import('@/pages/inventory/WarehousePage'));
const TerminalPage = lazy(() => import('@/pages/pos/Terminal'));
const TerminalWorkspace = lazy(() => import('@/pages/pos/TerminalWorkspace').then((m) => ({ default: m.TerminalWorkspace })));
const ReportsPage = lazy(() => import('@/pages/pos/ReportsPage'));
const DisplayPage = lazy(() => import('@/pages/pos/DisplayPage'));
const KdsPage = lazy(() => import('@/pages/pos/KdsPage'));
const KitchenStationsPage = lazy(() => import('@/pages/pos/KitchenStationsPage'));
const PrintersPage = lazy(() => import('@/pages/pos/PrintersPage'));
const KdsReportsPage = lazy(() => import('@/pages/pos/KdsReportsPage'));
const CashRegistersPage = lazy(() => import('@/pages/pos/cash/CashRegistersPage'));
const DigitalMenuPage = lazy(() => import('@/pages/pos/DigitalMenuPage'));
const CustomerPortalPage = lazy(() => import('@/pages/portal/CustomerPortalPage'));
const TablesPage = lazy(() => import('@/pages/tables/TablesPage'));
const ReservationsPage = lazy(() => import('@/pages/tables/ReservationsPage'));
const TableReportsPage = lazy(() => import('@/pages/tables/TableReportsPage'));
const ZonesPage = lazy(() => import('@/pages/tables/ZonesPage'));
const ReportCenterPage = lazy(() => import('@/pages/reports/ReportCenterPage'));
const BiExportsPage = lazy(() => import('@/pages/reports/BiExportsPage').then((m) => ({ default: m.BiExportsPage })));
const AiOperationsPage = lazy(() => import('@/pages/ai-operations/AiOperationsPage').then((m) => ({ default: m.AiOperationsPage })));
const BranchPerformancePage = lazy(() => import('@/pages/reports/BranchPerformancePage').then((m) => ({ default: m.BranchPerformancePage })));
const AllReportsPage = lazy(() => import('@/pages/reports/AllReportsPage').then((m) => ({ default: m.AllReportsPage })));
const ReportLibraryPage = lazy(() => import('@/pages/reports/ReportLibraryPage').then((m) => ({ default: m.ReportLibraryPage })));
const ReportCategoryPage = lazy(() => import('@/pages/reports/ReportCategoryPage').then((m) => ({ default: m.ReportCategoryPage })));
const ReportViewerPage = lazy(() => import('@/pages/reports/ReportViewerPage').then((m) => ({ default: m.ReportViewerPage })));
const SalesAnalysisPage = lazy(() => import('@/pages/reports/SalesAnalysisPage').then((m) => ({ default: m.SalesAnalysisPage })));
const ReportPermissionsPage = lazy(() => import('@/pages/settings/ReportPermissionsPage').then((m) => ({ default: m.ReportPermissionsPage })));
const StaffPage = lazy(() => import('@/pages/staff/StaffPage').then((m) => ({ default: m.StaffPage })));
const RolesPage = lazy(() => import('@/pages/staff/RolesPage').then((m) => ({ default: m.RolesPage })));
const RoleEditPage = lazy(() => import('@/pages/staff/RoleEditPage').then((m) => ({ default: m.RoleEditPage })));
const TasksPage = lazy(() => import('@/pages/tasks/TasksPage').then((m) => ({ default: m.TasksPage })));
const ProjectsPage = lazy(() => import('@/pages/projects/ProjectsPage').then((m) => ({ default: m.ProjectsPage })));
const ProjectDetailPage = lazy(() => import('@/pages/projects/ProjectDetailPage').then((m) => ({ default: m.ProjectDetailPage })));
const ProjectMyTasksPage = lazy(() => import('@/pages/projects/MyTasksPage').then((m) => ({ default: m.MyTasksPage })));
const ProjectTimesheetsPage = lazy(() => import('@/pages/projects/TimesheetsPage').then((m) => ({ default: m.TimesheetsPage })));
const ProjectDashboardPage = lazy(() => import('@/pages/projects/ProjectDashboardPage').then((m) => ({ default: m.ProjectDashboardPage })));
const ProjectReportsPage = lazy(() => import('@/pages/projects/ProjectReportsPage').then((m) => ({ default: m.ProjectReportsPage })));
const ProjectBondsPage = lazy(() => import('@/pages/projects/BondsPage').then((m) => ({ default: m.BondsPage })));
const ProjectTagsPage = lazy(() => import('@/pages/projects/ProjectTagsPage').then((m) => ({ default: m.ProjectTagsPage })));
const TaskEditPage = lazy(() => import('@/pages/tasks/TaskEditPage').then((m) => ({ default: m.TaskEditPage })));

const SharePage = lazy(() => import('@/pages/public/SharePage').then((m) => ({ default: m.SharePage })));
const PublicQuotePage = lazy(() => import('@/pages/public/PublicQuotePage').then((m) => ({ default: m.PublicQuotePage })));
const PublicLeadFormPage = lazy(() => import('@/pages/public/PublicLeadFormPage').then((m) => ({ default: m.PublicLeadFormPage })));
const PublicOptOutPage = lazy(() => import('@/pages/public/PublicOptOutPage').then((m) => ({ default: m.PublicOptOutPage })));

const appRoutes = (
  <>
        <Route path="/login" element={<LoginPage />} />
        {procurementPublicRoutes}
        {/* Digital Menu — customer-facing public route (no auth, no shell). */}
        <Route path="/menu/:branchId/:tableId" element={<DigitalMenuPage />} />
        {/* Customer portal — magic-link token, no staff login (ADR-S011 S10). */}
        <Route path="/sales-portal" element={<CustomerPortalPage />} />
        {/* DMS share link (ADR-S044) — token-authorized, no staff login. */}
        <Route path="/share/:token" element={<SharePage />} />
        <Route path="/q/:token" element={<PublicQuotePage />} />
        <Route path="/forms/lead/:formKey" element={<PublicLeadFormPage />} />
        {/* Opt-out link of a marketing message (ADR-S109) — token-authorized, no staff login. */}
        <Route path="/u/:token" element={<PublicOptOutPage />} />
        <Route element={<ProtectedRoute />}>
          {/* KDS — full-screen kitchen monitor, chrome-less (no sidebar/header). */}
          <Route path="/pos/kds" element={<KdsPage />} />
          {/* POS customer display — second monitor / pole display: the customer never sees the staff menu. */}
          <Route path="/pos/display" element={<DisplayPage />} />
          {/* Driver web app (DRIVER-1) — phone shell, no sidebar. */}
          {driverRoutes}
          {/* Customer portal (PORTAL-1) — customers never see the staff shell. */}
          {portalRoutes}
          {procurementPrintRoutes}
          {/* IIP E5 — printable count sheet, chrome-less. */}
          <Route path="/inventory/count/:id/sheet" element={<RequirePermission permission={PERMISSIONS.inventoryCount.read}><CountSheetPrintPage /></RequirePermission>} />
          <Route element={<AppShell />}>
            <Route path="/" element={<DashboardPage />} />
            {/* QuickBooks-style business flow (owner request 2026-12-15); the home page stays the dashboard. */}
            <Route path="/flow" element={<BusinessFlowPage />} />
            {/* POS terminal — full-screen cashier UI. Renders outside the app shell. */}
            <Route path="/pos/terminal" element={<TerminalWorkspace><TerminalPage /></TerminalWorkspace>} />
            <Route path="/pos/reports" element={<ReportsPage />} />
            {/* POS Dashboard — the sales/KPI dashboard, reachable from the Point of Sale menu. */}
            <Route path="/pos/dashboard" element={<DashboardPage />} />
            <Route path="/pos/settings" element={<RequirePermission permission={PERMISSIONS.setting.update}><PosSettingsPage /></RequirePermission>} />
            <Route path="/pos/settings/exchange-rates" element={<RequirePermission permission={PERMISSIONS.setting.update}><ExchangeRatesPage /></RequirePermission>} />
            {/* KDS station configuration (admin, inside the shell). */}
            <Route path="/pos/kitchen-stations" element={<KitchenStationsPage />} />
            <Route path="/pos/printers" element={<PrintersPage />} />
            {/* KDS kitchen performance reports + live dashboard. */}
            <Route path="/pos/kds-reports" element={<RequireReport reportId="pos.kds"><KdsReportsPage /></RequireReport>} />
            {/* POS Cash Register Management */}
            <Route path="/pos/cash-registers" element={<RequirePermission permission={PERMISSIONS.cashSession.read}><CashRegistersPage /></RequirePermission>} />
            <Route path="/tables" element={<TablesPage />} />
            <Route path="/tables/reservations" element={<ReservationsPage />} />
            <Route path="/tables/reports" element={<RequireReport reportId="pos.tables"><TableReportsPage /></RequireReport>} />
            {/* Zone (dining area) catalog — View Order drives POS table grouping. */}
            <Route path="/tables/zones" element={<ZonesPage />} />
            <Route path="/staff" element={<StaffPage />} />
            <Route path="/staff/roles" element={<RolesPage />} />
            <Route path="/staff/roles/:id/edit" element={<RoleEditPage />} />
            <Route path="/partners" element={<PartnersPage />} />
            <Route path="/customers" element={<CustomersPage />} />
            <Route path="/customers/new" element={<CustomerCreatePage />} />
            <Route path="/customers/:partnerId" element={<CustomerDetailPage />} />
            <Route path="/suppliers" element={<SuppliersPage />} />
            <Route path="/suppliers/new" element={<SupplierCreatePage />} />
            <Route path="/suppliers/:partnerId" element={<SupplierDetailPage />} />
            <Route path="/suppliers/:partnerId/ledger" element={<SupplierLedgerPage />} />
            <Route path="/products" element={<ProductsPage />} />
            <Route path="/products/new" element={<ProductEditPage />} />
            <Route path="/products/import" element={<RequirePermission permission={PERMISSIONS.product.create}><ProductImportPage /></RequirePermission>} />
            <Route path="/products/specifications" element={<ProductSpecsPage />} />
            <Route path="/products/:id/edit" element={<ProductEditPage />} />
            <Route path="/uom" element={<UomPage />} />
            <Route path="/menu" element={<MenuPage />} />
            <Route path="/menu/:menuItemId" element={<MenuDetailPage />} />
            <Route path="/menu/modifiers" element={<ModifiersPage />} />
            <Route path="/menu/combos" element={<ComboListPage />} />
            <Route path="/menu/accompaniments" element={<AccompanimentGroupsPage />} />
            <Route path="/invoices" element={<RequirePermission permission={PERMISSIONS.invoice.read}><InvoicesPage /></RequirePermission>} />
                      <Route path="/invoices/new" element={<RequirePermission permission={PERMISSIONS.invoice.create}><InvoiceCreatePage /></RequirePermission>} />
                      <Route path="/invoices/:id" element={<RequirePermission permission={PERMISSIONS.invoice.read}><InvoiceDetailPage /></RequirePermission>} />
                      <Route path="/orders" element={<OrdersPage />} />
                      <Route path="/orders/new" element={<OrderCreatePage />} />
                      <Route path="/orders/:id" element={<OrderDetailPage />} />
                      <Route path="/communication" element={<CommunicationInboxPage />} />
                      <Route path="/communication/rules" element={<CommunicationRulesPage />} />
                      <Route path="/communication/channels" element={<CommunicationChannelsPage />} />
            <Route path="/credit-control" element={<RequirePermission permission={PERMISSIONS.creditControl.read}><CreditControlPage /></RequirePermission>} />
            <Route path="/credit-notes" element={<RequirePermission permission={PERMISSIONS.creditNote.read}><CreditNotesPage /></RequirePermission>} />
            <Route path="/credit-notes/new" element={<RequirePermission permission={PERMISSIONS.creditNote.create}><CreditNoteCreatePage /></RequirePermission>} />
            <Route path="/credit-notes/:id" element={<RequirePermission permission={PERMISSIONS.creditNote.read}><CreditNoteDetailPage /></RequirePermission>} />
            <Route path="/payments" element={<RequirePermission permission={PERMISSIONS.payment.read}><PaymentsPage /></RequirePermission>} />
            <Route path="/accounts/bank-import" element={<RequirePermission permission={PERMISSIONS.bankAccount.update}><BankImportPage /></RequirePermission>} />
            <Route path="/labels" element={<RequirePermission permission={PERMISSIONS.label.print}><LabelPrintPage /></RequirePermission>} />
            <Route path="/payments/mobile-money" element={<RequirePermission permission={PERMISSIONS.payment.read}><MobileMoneyPage /></RequirePermission>} />
            <Route path="/payments/new" element={<RequirePermission permission={PERMISSIONS.payment.create}><ReceivePaymentPage /></RequirePermission>} />
            <Route path="/payments/:id" element={<RequirePermission permission={PERMISSIONS.payment.read}><PaymentDetailPage /></RequirePermission>} />
            <Route path="/pos/receipts" element={<ReceiptsPage />} />
            <Route path="/pos/receipts/:invoiceId" element={<ReceiptDetailPage />} />
            <Route path="/pos/fiscal-queue" element={<RequirePermission permission={PERMISSIONS.pos.read}><FiscalQueuePage /></RequirePermission>} />
            {/* Sales returns (retail + café/restaurant), recorded through the POS refund engine. */}
            <Route path="/returns" element={<ReturnsPage />} />
            <Route path="/returns/new" element={<NewReturnPage />} />
            <Route path="/returns/:id" element={<ReturnDetailPage />} />
            {/* Sales charged to a customer's account, awaiting payment. */}
            <Route path="/pos/receivables" element={<ReceivablesPage />} />
            <Route path="/expenses" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpensesPage /></RequirePermission>} />
            <Route path="/expenses/categories" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpenseCategoriesPage /></RequirePermission>} />
            <Route path="/expenses/claims" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpenseClaimsPage /></RequirePermission>} />
            <Route path="/expenses/petty-cash" element={<RequirePermission permission={PERMISSIONS.expense.read}><PettyCashPage /></RequirePermission>} />
            <Route path="/expenses/schedules" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpenseSchedulesPage /></RequirePermission>} />
            <Route path="/expenses/controls" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpenseControlsPage /></RequirePermission>} />
            <Route path="/expenses/insights" element={<RequirePermission permission={PERMISSIONS.expense.read}><ExpenseInsightsPage /></RequirePermission>} />
            <Route path="/expenses/reports" element={<RequireReport reportId="expenses.reports"><ExpensesReportPage /></RequireReport>} />
            <Route path="/supplier-payments" element={<RequirePermission permission={PERMISSIONS.payment.read}><SupplierPaymentsPage /></RequirePermission>} />
            <Route path="/vendor-bills" element={<RequirePermission permission={PERMISSIONS.expense.read}><VendorBillsPage /></RequirePermission>} />
            <Route path="/vendor-bills/new" element={<RequirePermission permission={PERMISSIONS.expense.create}><VendorBillEditPage /></RequirePermission>} />
            <Route path="/vendor-bills/:id" element={<RequirePermission permission={PERMISSIONS.expense.read}><VendorBillDetailPage /></RequirePermission>} />
            <Route path="/vendor-bills/:id/edit" element={<RequirePermission permission={PERMISSIONS.expense.update}><VendorBillEditPage /></RequirePermission>} />
            <Route path="/payment-schedule" element={<RequirePermission permission={PERMISSIONS.expense.read}><PaymentSchedulePage /></RequirePermission>} />
            <Route path="/ap-aging" element={<RequirePermission permission={PERMISSIONS.report.ar}><ApAgingPage /></RequirePermission>} />
            <Route path="/ar-aging" element={<RequireReport reportId="sales.ar-aging"><ArAgingPage /></RequireReport>} />
            <Route path="/accounts" element={<RequirePermission permission={PERMISSIONS.account.read}><ChartOfAccountsPage /></RequirePermission>} />
            <Route path="/accounts/new" element={<RequirePermission permission={PERMISSIONS.account.create}><AccountDetailPage /></RequirePermission>} />
            {/* Static segments must stay ahead of /accounts/:id. */}
            <Route path="/accounts/categories" element={<RequirePermission permission={PERMISSIONS.accountCategory.read}><AccountCategoriesPage /></RequirePermission>} />
            <Route path="/accounts/:id" element={<RequirePermission permission={PERMISSIONS.account.read}><AccountDetailPage /></RequirePermission>} />
            {/* Cash and Banks — overview keeps the old /accounts/cash-accounts URL. */}
            <Route path="/accounts/cash-accounts" element={<RequirePermission permission={PERMISSIONS.account.read}><MoneyOverviewPage /></RequirePermission>} />
            <Route path="/accounts/cash-accounts/accounts" element={<RequirePermission permission={PERMISSIONS.account.read}><MoneyAccountsPage /></RequirePermission>} />
            <Route path="/accounts/cash-accounts/activity" element={<RequirePermission permission={PERMISSIONS.account.read}><MoneyActivityPage /></RequirePermission>} />
            <Route path="/accounts/cash-accounts/settlements" element={<RequirePermission permission={PERMISSIONS.cashSession.reconcile}><MoneySettlementsPage /></RequirePermission>} />
            <Route path="/fx-treasury" element={<RequirePermission permission={PERMISSIONS.treasury.read}><FxTreasuryPage /></RequirePermission>} />
            <Route path="/fx-treasury/report" element={<RequirePermission permission={PERMISSIONS.currency.read}><FxReportPage /></RequirePermission>} />
            <Route path="/bank-reconciliation" element={<RequirePermission permission={PERMISSIONS.bankAccount.read}><BankReconciliationPage /></RequirePermission>} />
            <Route path="/accounts/cash-accounts/transactions" element={<Navigate to="/accounts/cash-accounts/activity" replace />} />
            <Route path="/accounts/cash-accounts/:id" element={<RequirePermission permission={PERMISSIONS.account.read}><MoneyAccountDetailPage /></RequirePermission>} />
            <Route path="/cash-flow/report" element={<RequireReport reportId="money.reports"><RequirePermission permission={PERMISSIONS.account.read}><CashFlowReportPage /></RequirePermission></RequireReport>} />
            <Route path="/accounts/cash-registers" element={<Navigate to="/settings/registers" replace />} />
            <Route path="/settings/registers" element={<RequirePermission permission={PERMISSIONS.cashRegister.read}><RegistersSettingsPage /></RequirePermission>} />
            <Route path="/settings/payment-methods" element={<RequirePermission permission={PERMISSIONS.account.read}><PaymentMethodsSettingsPage /></RequirePermission>} />
            <Route path="/accounts/mappings" element={<RequirePermission permission={PERMISSIONS.accountMapping.read}><AccountMappingsPage /></RequirePermission>} />
            <Route path="/accounts/posting-rules" element={<RequirePermission permission={PERMISSIONS.inventoryPostingRule.read}><InventoryPostingRulesPage /></RequirePermission>} />
            <Route path="/journals" element={<RequirePermission permission={PERMISSIONS.journal.read}><JournalsPage /></RequirePermission>} />
            <Route path="/journals/new" element={<RequirePermission permission={PERMISSIONS.journal.create}><JournalEditPage /></RequirePermission>} />
            <Route path="/journals/:id" element={<RequirePermission permission={PERMISSIONS.journal.read}><JournalDetailPage /></RequirePermission>} />
            <Route path="/journals/:id/edit" element={<RequirePermission permission={PERMISSIONS.journal.update}><JournalEditPage /></RequirePermission>} />
            <Route path="/journal-entries" element={<RequirePermission permission={PERMISSIONS.journalEntry.read}><JournalEntriesPage /></RequirePermission>} />
            <Route path="/journal-entries/new" element={<RequirePermission permission={PERMISSIONS.journalEntry.create}><JournalEntryCreatePage /></RequirePermission>} />
            <Route path="/journal-entries/:id" element={<RequirePermission permission={PERMISSIONS.journalEntry.read}><JournalEntryDetailPage /></RequirePermission>} />
            <Route path="/trial-balance" element={<RequireReport reportId="accounting.trial-balance"><TrialBalancePage /></RequireReport>} />
            <Route path="/budgets" element={<RequirePermission permission={PERMISSIONS.budget.read}><BudgetsPage /></RequirePermission>} />
            <Route path="/budgets/:id" element={<RequirePermission permission={PERMISSIONS.budget.read}><BudgetDetailPage /></RequirePermission>} />
            <Route path="/opening-balances" element={<RequirePermission permission={OPENING_ENTRY_PERMISSIONS}><OpeningBalancesPage /></RequirePermission>} />
            <Route path="/opening-balances/:id" element={<RequirePermission permission={OPENING_ENTRY_PERMISSIONS}><OpeningBalanceEntryPage /></RequirePermission>} />
            <Route path="/quickbooks-import" element={<RequirePermission permission={PERMISSIONS.account.create}><QuickbooksImportPage /></RequirePermission>} />
            <Route path="/tax-report" element={<RequirePermission permission={PERMISSIONS.report.accounting}><TaxReportPage /></RequirePermission>} />
            <Route path="/reports/sales-analysis" element={<RequirePermission permission={PERMISSIONS.report.ar}><SalesAnalysisPage /></RequirePermission>} />
            <Route path="/reports/branches" element={<RequirePermission permission={PERMISSIONS.report.accounting}><BranchPerformancePage /></RequirePermission>} />
            <Route path="/reports/all" element={<AllReportsPage />} />
            <Route path="/reports/library" element={<RequirePermission permission={PERMISSIONS.reportLibrary.read}><ReportLibraryPage /></RequirePermission>} />
            <Route path="/reports/library/category/:slug" element={<RequirePermission permission={PERMISSIONS.reportLibrary.read}><ReportCategoryPage /></RequirePermission>} />
            <Route path="/reports/library/:id" element={<RequirePermission permission={PERMISSIONS.reportLibrary.read}><ReportViewerPage /></RequirePermission>} />
            <Route path="/reports/bi-exports" element={<RequirePermission permission={PERMISSIONS.bi.export}><BiExportsPage /></RequirePermission>} />
            <Route path={AI_OPS_PATH} element={<RequirePermission permission={AI_OPS_ROUTE_PERMISSIONS}><AiOperationsPage /></RequirePermission>} />
            {/* The old addresses stay valid: alert digests link to /alerts?type=…, agent-health alerts to /loss-prevention. */}
            <Route path="/alerts" element={<AiOperationsRedirect tab="alerts" />} />
            <Route path="/loss-prevention" element={<AiOperationsRedirect tab="overview" />} />
            <Route path="/consolidated-report" element={<RequirePermission permission={PERMISSIONS.report.accounting}><ConsolidatedReportPage /></RequirePermission>} />
            <Route path="/statements" element={<RequirePermission permission={PERMISSIONS.report.ar}><StatementsPage /></RequirePermission>} />
            <Route path="/general-ledger" element={<RequireReport reportId="accounting.general-ledger"><GeneralLedgerPage /></RequireReport>} />
            <Route path="/accounting-detailed-report" element={<RequireReport reportId="accounting.detailed"><DetailedAccountingReportPage /></RequireReport>} />
            <Route path="/profit-and-loss" element={<RequireReport reportId="accounting.profit-and-loss"><ProfitAndLossPage /></RequireReport>} />
            <Route path="/cash-flow" element={<RequireReport reportId="accounting.cash-flow-statement"><RequirePermission permission={PERMISSIONS.report.accounting}><CashFlowPage /></RequirePermission></RequireReport>} />
            <Route path="/accounts/ledger/:id" element={<RequirePermission permission={PERMISSIONS.report.accounting}><AccountLedgerPage /></RequirePermission>} />
            <Route path="/tieout" element={<RequireReport reportId="accounting.tieout"><TieOutPage /></RequireReport>} />
            <Route path="/pos-gl-reconciliation" element={<RequireReport reportId="accounting.pos-gl-recon"><PosGlReconciliationPage /></RequireReport>} />
            <Route path="/audit-log" element={<RequirePermission permission={PERMISSIONS.auditLog.read}><AuditLogPage /></RequirePermission>} />
            <Route path="/fiscal-periods" element={<RequirePermission permission={PERMISSIONS.fiscalPeriod.read}><FiscalPeriodsPage /></RequirePermission>} />
            <Route path="/fiscal-years" element={<RequirePermission permission={PERMISSIONS.fiscalPeriod.read}><FiscalYearsPage /></RequirePermission>} />
            <Route path="/fiscal-years/:id" element={<RequirePermission permission={PERMISSIONS.fiscalPeriod.read}><FiscalYearClosePage /></RequirePermission>} />
            <Route path="/analytic-dimensions" element={<RequirePermission permission={PERMISSIONS.analyticDimension.read}><AnalyticDimensionsPage /></RequirePermission>} />
            <Route path="/intercompany" element={<RequirePermission permission={PERMISSIONS.intercompany.read}><IntercompanyPage /></RequirePermission>} />
            <Route path="/settings/custom-fields" element={<RequirePermission permission={PERMISSIONS.customization.read}><CustomFieldsPage /></RequirePermission>} />
            <Route path="/custom-objects/:key" element={<RequirePermission permission={PERMISSIONS.customRecord.read}><CustomObjectRecordsPage /></RequirePermission>} />
            <Route path="/settings/print-templates" element={<RequirePermission permission={PERMISSIONS.printTemplate.read}><PrintTemplatesPage /></RequirePermission>} />
            <Route path="/settings/automation" element={<RequirePermission permission={PERMISSIONS.automation.read}><AutomationRulesPage /></RequirePermission>} />
            <Route path="/settings/notification-routing" element={<RequirePermission permission={PERMISSIONS.notificationRouting.read}><NotificationRoutingPage /></RequirePermission>} />
            <Route path="/settings/api-clients" element={<RequirePermission permission={PERMISSIONS.apiClient.read}><ApiClientsPage /></RequirePermission>} />
            <Route path="/fiscal-periods/:id/checklist" element={<RequirePermission permission={PERMISSIONS.fiscalPeriod.read}><PeriodCloseChecklistPage /></RequirePermission>} />
            <Route path="/taxes" element={<RequirePermission permission={PERMISSIONS.tax.read}><TaxesPage /></RequirePermission>} />
            <Route path="/withholding-certificates" element={<RequirePermission permission={PERMISSIONS.withholding.read}><WithholdingCertificatesPage /></RequirePermission>} />
            <Route path="/accounts/payment-terms" element={<RequirePermission permission={PERMISSIONS.account.read}><PaymentTermsPage /></RequirePermission>} />
            <Route path="/accounts/fiscal-positions" element={<RequirePermission permission={PERMISSIONS.account.read}><FiscalPositionsPage /></RequirePermission>} />
            <Route path="/recurring-entries" element={<RequirePermission permission={PERMISSIONS.recurringEntry.read}><RecurringEntriesPage /></RequirePermission>} />
            <Route path="/deferrals" element={<RequirePermission permission={PERMISSIONS.deferral.read}><DeferralsPage /></RequirePermission>} />
            <Route path="/cost-centers" element={<RequirePermission permission={PERMISSIONS.costCenter.read}><CostCentersPage /></RequirePermission>} />
            <Route path="/cost-center-accounting" element={<RequirePermission permission={PERMISSIONS.costCenter.read}><CostCenterAccountingPage /></RequirePermission>} />
            <Route path="/currency" element={<RequirePermission permission={PERMISSIONS.currency.read}><CurrencyPage /></RequirePermission>} />
            <Route path="/inventory-valuation" element={<RequireReport reportId="accounting.inventory-valuation"><InventoryValuationPage /></RequireReport>} />
            <Route path="/inventory-gl-tieout" element={<RequireReport reportId="accounting.inventory-gl-tieout"><InventoryGlTieOutPage /></RequireReport>} />
            <Route path="/ledger-integrity" element={<RequireReport reportId="accounting.ledger-integrity"><LedgerIntegrityPage /></RequireReport>} />
            <Route path="/year-end-close" element={<RequirePermission permission={PERMISSIONS.fiscalPeriod.update}><YearEndClosePage /></RequirePermission>} />
            <Route path="/period-end" element={<RequirePermission permission={[PERMISSIONS.currency.read, PERMISSIONS.report.accounting]}><PeriodEndPage /></RequirePermission>} />
            <Route path="/balance-sheet" element={<RequireReport reportId="accounting.balance-sheet"><BalanceSheetPage /></RequireReport>} />
            <Route path="/reports" element={<RequireReport reportId="accounting.report-center"><ReportCenterPage /></RequireReport>} />
            <Route path="/approvals" element={<ApprovalsPage />} />
            <Route path="/approval-workflows" element={<ApprovalWorkflowsPage />} />
            <Route path="/approval-controls" element={<ApprovalControlsPage />} />
            <Route path="/settings/document-numbering" element={<DocumentNumberingPage />} />
            <Route path="/approval-policies" element={<ApprovalPoliciesPage />} />
            <Route path="/recurring" element={<RecurringPage />} />
            <Route path="/webhooks" element={<WebhooksPage />} />
            <Route path="/files" element={<FilesPage />} />
            <Route path="/modules" element={<ModulesPage />} />
            <Route path="/settings" element={<SettingsPage />} />
            <Route path="/settings/developer" element={<DevCompanySettingsPage />} />
            <Route path="/settings/company" element={<CompanySettingsPage />} />
            {/* Reachable by anyone who can read settings: when the licence has lapsed this is
                the one page that leads out of read-only, so it must not be hard to find. */}
            <Route path="/settings/license" element={<RequirePermission permission={PERMISSIONS.setting.read}><LicensePage /></RequirePermission>} />
            <Route path="/settings/receipt" element={<ReceiptSettingsPage />} />
            <Route path="/settings/backup" element={<BackupPage />} />
            <Route path="/settings/portal-accounts" element={<RequirePermission permission={PERMISSIONS.portal.manage}><PortalAccountsPage /></RequirePermission>} />
            <Route path="/settings/report-permissions" element={<RequirePermission permission={PERMISSIONS.role.read}><ReportPermissionsPage /></RequirePermission>} />
            <Route path="/settings/devices" element={<DevicesPage />} />
            <Route path="/settings/devices/rejected" element={<DeadLettersPage />} />
            <Route path="/settings/sync-status" element={<SyncStatusPage />} />
            <Route path="/inventory/posting-monitor" element={<RequirePermission permission={PERMISSIONS.pos.reports}><PostingMonitorPage /></RequirePermission>} />
            <Route path="/fixed-assets" element={<AssetDashboardPage />} />
            <Route path="/fixed-assets/categories" element={<AssetCategoriesPage />} />
            <Route path="/fixed-assets/register" element={<AssetsPage />} />
            <Route path="/fixed-assets/depreciation" element={<RequirePermission permission={[PERMISSIONS.assetDepreciation.read, PERMISSIONS.assetDepreciation.run]}><DepreciationRunPage /></RequirePermission>} />
            <Route path="/fixed-assets/import" element={<RequirePermission permission={PERMISSIONS.fixedAsset.create}><AssetImportPage /></RequirePermission>} />
            <Route path="/fixed-assets/:id" element={<AssetDetailPage />} />
            {/* Manufacturing — static segments before the :id route */}
            <Route path="/manufacturing" element={<ProductionDashboardPage />} />
            <Route path="/manufacturing/boms" element={<BomsPage />} />
            <Route path="/manufacturing/boms/:id" element={<BomDetailPage />} />
            <Route path="/manufacturing/mrp" element={<MrpPage />} />
            <Route path="/manufacturing/shop-floor" element={<ShopFloorPage />} />
            <Route path="/manufacturing/engineering" element={<EngineeringChangesPage />} />
            <Route path="/manufacturing/standard-costs" element={<StandardCostsPage />} />
            <Route path="/costing/advanced" element={<RequirePermission permission={PERMISSIONS.advancedCosting.read}><AdvancedCostingPage /></RequirePermission>} />
            <Route path="/costing/settings" element={<RequirePermission permission={PERMISSIONS.costingSettings.read}><CostingSettingsPage /></RequirePermission>} />
            <Route path="/costing/allocation" element={<RequirePermission permission={PERMISSIONS.costAllocation.read}><CostAllocationPage /></RequirePermission>} />
            <Route path="/costing/operations" element={<RequirePermission permission={PERMISSIONS.advancedCosting.read}><CostOperationsPage /></RequirePermission>} />
            {/* Review 2026-11-17 (ease of use): screens for the API-only costing routes */}
            <Route path="/costing/close" element={<RequirePermission permission={PERMISSIONS.costingClose.read}><CostClosePage /></RequirePermission>} />
            <Route path="/costing/profitability" element={<RequirePermission permission={PERMISSIONS.profitability.read}><ProfitabilityPage /></RequirePermission>} />
            <Route path="/inventory/cost-explanation" element={<RequirePermission permission={PERMISSIONS.inventoryValuation.read}><CostExplanationPage /></RequirePermission>} />
            <Route path="/inventory/integrity" element={<RequirePermission permission={PERMISSIONS.inventoryValuation.read}><InventoryIntegrityPage /></RequirePermission>} />
            <Route path="/manufacturing/process-costing" element={<ProcessCostingPage />} />
            <Route path="/manufacturing/stage-wip" element={<StageWipReportPage />} />
            {/* Concrete block / precast (2.4) — /manufacturing/precast/* */}
            {precastRoutes}
            {/* Crushing & screening (ADR-S016) — screens in pages/crushing/routes.tsx */}
            {crushingRoutes}
            {/* Multi-stage processing (ADR-S060) */}
            {processingRoutes}
            <Route path="/manufacturing/planning" element={<ManufacturingPlanningPage />} />
            <Route path="/manufacturing/reports" element={<RequireReport reportId="manufacturing.reports"><ManufacturingReportsPage /></RequireReport>} />
            <Route path="/manufacturing/resources" element={<ManufacturingResourcesPage />} />
            <Route path="/manufacturing/orders" element={<ProductionOrdersPage />} />
            <Route path="/manufacturing/orders/:id" element={<ProductionOrderDetailPage />} />
            {/* Shop-floor execution & data capture (ADR-S015, 2.7) */}
            {shopFloorRoutes}
            {planningBoardRoutes}
            {mfgCostingRoutes}
            {/* Product lifecycle management (ADR-S063) */}
            {plmRoutes}
            <Route path="/inventory" element={<RequirePermission permission={PERMISSIONS.inventory.read}><InventoryItemsPage /></RequirePermission>} />
            <Route path="/inventory/items" element={<RequirePermission permission={PERMISSIONS.inventory.read}><InventoryItemsPage /></RequirePermission>} />
            <Route path="/inventory/items/:productId" element={<RequirePermission permission={PERMISSIONS.inventory.read}><InventoryDetailPage /></RequirePermission>} />
            <Route path="/inventory/serial-lookup" element={<RequirePermission permission={PERMISSIONS.inventory.read}><SerialLookupPage /></RequirePermission>} />
            <Route path="/inventory/adjustments" element={<RequirePermission permission={PERMISSIONS.inventoryDoc.read}><StockAdjustmentsPage /></RequirePermission>} />
            <Route path="/inventory/stock-outs" element={<RequirePermission permission={PERMISSIONS.inventoryDoc.read}><StockOutsPage /></RequirePermission>} />
            <Route path="/inventory/waste" element={<RequirePermission permission={PERMISSIONS.inventoryDoc.read}><WastePage /></RequirePermission>} />
            <Route path="/inventory/transfers" element={<RequirePermission permission={PERMISSIONS.inventoryDoc.read}><StockTransfersPage /></RequirePermission>} />
            <Route path="/inventory/reports" element={<RequireReport reportId="inventory.reports"><InventoryReportsPage /></RequireReport>} />
            <Route path="/inventory/count" element={<RequirePermission permission={PERMISSIONS.inventoryCount.read}><InventoryCountPage /></RequirePermission>} />
            <Route path="/inventory/opening-stock" element={<RequirePermission permission={PERMISSIONS.inventoryValuation.read}><OpeningStockImportPage /></RequirePermission>} />
            <Route path="/beverage" element={<BeverageDashboardPage />} />
            <Route path="/beverage/count" element={<BottleCountPage />} />
            {/* Rental — static segments before /rental/agreements/:id */}
            <Route path="/rental" element={<RentalDashboardPage />} />
            <Route path="/rental/agreements" element={<RentalAgreementsPage />} />
            <Route path="/rental/agreements/new" element={<RentalAgreementCreatePage />} />
            <Route path="/rental/agreements/:id" element={<RentalAgreementDetailPage />} />
            <Route path="/rental/units" element={<RentalUnitsPage />} />
            <Route path="/rental/catalog" element={<RentalCatalogPage />} />
            <Route path="/rental/returns" element={<RentalReturnsPage />} />
            <Route path="/rental/reports" element={<RequireReport reportId="rental.reports"><RentalReportsPage /></RequireReport>} />
            {/* Gate pass (ADR-S085): gate / security check and the register */}
            <Route path="/gate" element={<RequirePermission permission={PERMISSIONS.gatePass.check}><GateCheckPage /></RequirePermission>} />
            <Route path="/gate-passes" element={<RequirePermission permission={[PERMISSIONS.gatePass.read, PERMISSIONS.gatePass.check]}><GatePassesPage /></RequirePermission>} />
            {/* Fleet & logistics (ADR-S009) — sub-modules 1.1–1.9 register their screens in pages/fleet/routes.tsx */}
            {fleetRoutes}
            {/* Quality management (ADR-S013) — core-available, quality:* permissions */}
            {qualityRoutes}
            {/* Quality control (ADR-S087) — core-available, quality_control:* permissions */}
            {qualityControlRoutes}
            {/* Quarry & extraction (ADR-S012) — screens in pages/quarry/routes.tsx */}
            {quarryRoutes}
            {/* Management dashboards (ADR-S020) — screens in pages/analytics/routes.tsx */}
            {analyticsRoutes}
            {decisionRoutes}
            {/* Repair & Maintenance — static segments before /repair/orders/:id */}
            <Route path="/repair" element={<RepairDashboardPage />} />
            <Route path="/repair/orders" element={<RepairOrdersPage />} />
            <Route path="/repair/orders/new" element={<RepairOrderCreatePage />} />
            <Route path="/repair/orders/:id" element={<RepairOrderDetailPage />} />
            <Route path="/repair/jobs" element={<RepairJobsPage />} />
            <Route path="/repair/technicians" element={<RepairTechniciansPage />} />
            <Route path="/repair/labour" element={<RepairLabourPage />} />
            <Route path="/repair/warranties" element={<RepairWarrantiesPage />} />
            <Route path="/repair/contracts" element={<RepairContractsPage />} />
            <Route path="/repair/reports" element={<RequireReport reportId="repair.reports"><RepairReportsPage /></RequireReport>} />

            {/* Performance and goals (ADR-S104) */}
            {performanceRoutes}
            {/* Workforce Management (HR) — static segments before /hr/employees/:id */}
            <Route path="/hr" element={<HrDashboardPage />} />
            {/* Self-service and team live under /hr but must precede the
                `employees/:id` param route so neither can be swallowed by it. */}
            <Route path="/hr/me" element={<HrSelfServicePage />} />
            <Route path="/hr/team" element={<HrTeamPage />} />
            <Route path="/hr/documents" element={<HrDocumentsPage />} />
            <Route path="/hr/training" element={<HrTrainingPage />} />
            <Route path="/hr/recruitment" element={<HrRecruitmentPage />} />
            <Route path="/hr/onboarding" element={<HrOnboardingPage />} />
            <Route path="/hr/contracts" element={<HrContractsPage />} />
            <Route path="/hr/reviews" element={<HrReviewsPage />} />
            <Route path="/hr/compensation" element={<HrCompensationPage />} />
            <Route path="/hr/payroll/operations" element={<HrPayrollOperationsPage />} />
            <Route path="/hr/leave/policies" element={<HrLeavePoliciesPage />} />
            <Route path="/hr/time/review" element={<HrTimeReviewPage />} />
            <Route path="/hr/separations" element={<HrSeparationsPage />} />
            <Route path="/hr/requests" element={<HrRequestsPage />} />
            <Route path="/hr/me/requests" element={<HrMyRequestsPage />} />
            <Route path="/hr/talent" element={<HrTalentPage />} />
            <Route path="/hr/analytics" element={<HrWorkforceAnalyticsPage />} />
            <Route path="/hr/employees" element={<HrEmployeesPage />} />
            <Route path="/hr/employees/:id" element={<HrEmployeeDetailPage />} />
            <Route path="/hr/departments" element={<HrDepartmentsPage />} />
            <Route path="/hr/teams" element={<HrTeamsPage />} />
            <Route path="/hr/positions" element={<HrPositionsPage />} />
            <Route path="/hr/attendance/check" element={<HrAttendanceCheckPage />} />
            <Route path="/hr/shifts" element={<HrShiftsPage />} />
            <Route path="/hr/attendance" element={<HrAttendancePage />} />
            <Route path="/hr/timesheets" element={<HrTimesheetsPage />} />
            <Route path="/hr/leave" element={<HrLeavePage />} />
            <Route path="/hr/holidays" element={<HrHolidaysPage />} />
            <Route path="/hr/payroll" element={<HrPayrollPage />} />
            <Route path="/hr/payroll/runs/:id" element={<HrPayrollPage />} />
            <Route path="/hr/payroll/settings" element={<HrPayrollSettingsPage />} />
            <Route path="/hr/payslips" element={<HrPayslipsPage />} />
            <Route path="/hr/advances-loans" element={<HrAdvancesLoansPage />} />
            <Route path="/hr/reports" element={<RequireReport reportId="hr.reports"><HrReportsPage /></RequireReport>} />
            <Route path="/inventory/ledger" element={<RequirePermission permission={PERMISSIONS.inventory.read}><StockLedgerPage /></RequirePermission>} />
            <Route path="/inventory/ledger/:id" element={<RequirePermission permission={PERMISSIONS.inventory.read}><StockMovementDetailPage /></RequirePermission>} />
            <Route path="/inventory/locations" element={<RequirePermission permission={PERMISSIONS.inventoryLocation.read}><LocationsPage /></RequirePermission>} />
            <Route path="/inventory/reservations" element={<RequirePermission permission={PERMISSIONS.inventory.read}><StockReservationsPage /></RequirePermission>} />
            <Route path="/inventory/replenishment" element={<RequirePermission permission={PERMISSIONS.inventory.read}><ReplenishmentPage /></RequirePermission>} />
            <Route path="/sales/field" element={<RequirePermission permission={PERMISSIONS.sales.orderWrite}><FieldSalesPage /></RequirePermission>} />
            <Route path="/sales/offline-review" element={<RequirePermission permission={PERMISSIONS.sales.orderRead}><OfflineSalesReviewPage /></RequirePermission>} />
            <Route path="/sales/offline-payments" element={<RequirePermission permission={PERMISSIONS.payment.read}><OfflinePaymentsPage /></RequirePermission>} />
            <Route path="/warehouse/tablet" element={<RequirePermission permission={PERMISSIONS.inventory.move}><StockTabletPage /></RequirePermission>} />
            <Route path="/inventory/offline-discrepancies" element={<RequirePermission permission={PERMISSIONS.inventory.read}><OfflineDiscrepanciesPage /></RequirePermission>} />
            <Route path="/inventory/warehouse" element={<RequirePermission permission={PERMISSIONS.warehouse.read}><WarehousePage /></RequirePermission>} />
            <Route path="/procurement/budgets" element={<RequirePermission permission={PERMISSIONS.procurement.budget.read}><ProcurementBudgetsPage /></RequirePermission>} />
            <Route path="/procurement/delegations" element={<RequirePermission permission={PERMISSIONS.procurement.delegation.read}><ProcurementDelegationsPage /></RequirePermission>} />
            <Route path="/procurement/supplier-performance" element={<RequirePermission permission="purchase_order:read"><SupplierPerformancePage /></RequirePermission>} />
            <Route path="/inventory/cost-policies" element={<RequirePermission permission={PERMISSIONS.costingPolicy.read}><CostPoliciesPage /></RequirePermission>} />
            <Route path="/projects" element={<RequirePermission permission={PERMISSIONS.projectTask.read}><ProjectsPage /></RequirePermission>} />
            <Route path="/projects/dashboard" element={<RequirePermission permission={PERMISSIONS.projectTask.read}><ProjectDashboardPage /></RequirePermission>} />
            <Route path="/projects/my-tasks" element={<RequirePermission permission={PERMISSIONS.projectTask.read}><ProjectMyTasksPage /></RequirePermission>} />
            <Route path="/projects/timesheets" element={<RequirePermission permission={PERMISSIONS.projectTimesheet.log}><ProjectTimesheetsPage /></RequirePermission>} />
            <Route path="/projects/reports" element={<RequirePermission permission={PERMISSIONS.projectReport.read}><ProjectReportsPage /></RequirePermission>} />
            <Route path="/projects/bonds" element={<RequirePermission permission={PERMISSIONS.bond.read}><ProjectBondsPage /></RequirePermission>} />
            <Route path="/projects/tags" element={<RequirePermission permission={PERMISSIONS.projectTask.read}><ProjectTagsPage /></RequirePermission>} />
            <Route path="/projects/:id" element={<RequirePermission permission={PERMISSIONS.projectTask.read}><ProjectDetailPage /></RequirePermission>} />
            <Route path="/tasks" element={<TasksPage />} />
            <Route path="/tasks/new" element={<TaskEditPage />} />
            <Route path="/tasks/:id/edit" element={<TaskEditPage />} />
            {/* CRM sales suite (ADR-S010) — pages/crm/routes.tsx; /crm/deals links redirect */}
            {crmRoutes}
            {/* Sales / order-to-cash (ADR-S011) — pages/sales/routes.tsx */}
            {salesRoutes}
            {/* Document management (ADR-S044) and helpdesk / correspondence (ADR-S045) */}
            {dmsRoutes}
            {helpdeskRoutes}
            {procurementRoutes}

                    </Route>
                  </Route>
                  <Route path="*" element={<Navigate to="/" replace />} />
  </>
);

// Lets a link fetch its screen's code before it is clicked (lib/lazy-page.ts).
registerRoutes(createRoutesFromElements(appRoutes));
installLinkPreload();

export function App() {
  // Remount the whole tree when the language changes so tx() re-evaluates.
  const lang = useAppLanguage();
  return (
    <PageSuspense>
      <PageOpeningBar />
      <Routes key={lang}>{appRoutes}</Routes>
    </PageSuspense>
  );
}
