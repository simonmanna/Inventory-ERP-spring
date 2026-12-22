import {
  Banknote,
  BookText,
  Boxes,
  Building2,
  Calculator,
  Gauge,
  HandCoins,
  Landmark,
  Layers,
  LineChart,
  Mountain,
  Network,
  ReceiptText,
  ShieldCheck,
  Target,
  Wallet,
  type LucideIcon,
} from 'lucide-react';
import { tx } from '@/lib/i18n/tx';

/**
 * The report library categories (backend ReportCategory, menu order). Static so the sidebar can list them
 * without waiting for the library call; `code` joins them to the API's LibraryCategory.
 */
export interface ReportCategoryNav {
  code: string;
  slug: string;
  title: string;
  icon: LucideIcon;
  /** Module feature the reports belong to: hidden where that is off. */
  feature?: string;
}

export const REPORT_CATEGORIES: ReportCategoryNav[] = [
  { code: '01', slug: 'financial-statements', title: 'Financial Statements', icon: Landmark },
  { code: '02', slug: 'general-ledger', title: 'General Ledger', icon: BookText },
  { code: '03', slug: 'accounts-receivable', title: 'Accounts Receivable', icon: HandCoins },
  { code: '04', slug: 'accounts-payable', title: 'Accounts Payable', icon: Banknote },
  { code: '05', slug: 'cash-banking', title: 'Cash & Banking', icon: Wallet },
  { code: '06', slug: 'tax-statutory', title: 'Tax & Statutory', icon: ReceiptText },
  { code: '07', slug: 'fixed-assets', title: 'Fixed Assets', icon: Building2 },
  { code: '08', slug: 'inventory-accounting', title: 'Inventory Accounting', icon: Boxes },
  { code: '09', slug: 'cost-accounting', title: 'Cost Accounting', icon: Calculator },
  { code: '10', slug: 'budgeting-forecasting', title: 'Budgeting & Forecasting', icon: Target },
  { code: '11', slug: 'financial-analysis', title: 'Financial Analysis', icon: LineChart },
  { code: '12', slug: 'multi-branch-consolidation', title: 'Multi-Branch & Consolidation', icon: Network },
  { code: '13', slug: 'audit-compliance', title: 'Audit & Compliance', icon: ShieldCheck },
  { code: '14', slug: 'advanced-accounting', title: 'Advanced Accounting', icon: Layers },
  { code: '15', slug: 'quarry-manufacturing', title: 'Quarry & Manufacturing', icon: Mountain },
  { code: '16', slug: 'performance-goals', title: 'Performance & Goals', icon: Gauge, feature: 'performance' },
];

/** The titles and levels once more as phrases: the pages translate variables, which the phrase check cannot see. */
export const REPORT_CENTRE_TEXTS = () => [
  tx('Financial Statements'), tx('General Ledger'), tx('Accounts Receivable'), tx('Accounts Payable'), tx('Cash & Banking'),
  tx('Tax & Statutory'), tx('Fixed Assets'), tx('Inventory Accounting'), tx('Cost Accounting'), tx('Budgeting & Forecasting'),
  tx('Financial Analysis'), tx('Multi-Branch & Consolidation'), tx('Audit & Compliance'), tx('Advanced Accounting'),
  tx('Quarry & Manufacturing'), tx('Performance & Goals'), tx('financial'), tx('operational'), tx('management'),
];

export const reportCategoryPath = (slug: string) => `/reports/library/category/${slug}`;

/** Badge colours per report level. */
export const LEVEL_STYLE: Record<string, string> = {
  FINANCIAL: 'bg-blue-50 text-blue-700 border-blue-200',
  OPERATIONAL: 'bg-gray-50 text-gray-600 border-gray-200',
  MANAGEMENT: 'bg-amber-50 text-amber-700 border-amber-200',
};
