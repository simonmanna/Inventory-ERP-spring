import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';
import type { CashFlowReportResult, CashFlowResult, CashMovementRow } from '@/features/accounting/api';
import type { PaginatedResult } from '@erp/shared';
import { readAll, type OrderAmounts } from './report-rows';

export interface ReportRange {
  fromDate: string;
  toDate: string;
}

export interface PurchaseOrderRow extends OrderAmounts {
  id: string;
  orderNumber: string;
  orderDate: string;
  partner: { id: string; name: string } | null;
  status: string;
  paymentType: string;
  /** Where the payment stands, as on the list of orders. */
  paymentState: string;
}

export function usePurchasesReport({ fromDate, toDate }: ReportRange) {
  return useQuery({
    queryKey: ['reports', 'purchase-rows', fromDate, toDate],
    queryFn: () => readAll<PurchaseOrderRow>(async (page) => {
      const { data } = await api.get<PaginatedResult<PurchaseOrderRow>>('/procurement/purchase-orders', {
        params: { page, pageSize: 200, dateFrom: fromDate, dateTo: toDate },
      });
      return { data: data.data, total: data.meta.total };
    }),
    enabled: !!fromDate && !!toDate,
  });
}

/** Amounts in the company's currency, tax included. */
export interface ExpenseRow {
  id: string;
  expenseCode: string;
  expenseDate: string;
  title: string;
  categoryName: string | null;
  category: { name: string } | null;
  amount: number;
  amountPaid: number;
  status: string;
  createdBy: { staff: { firstName: string; lastName: string } | null } | null;
  paidAt: string | null;
  notes: string | null;
}

export function useExpensesReport({ fromDate, toDate }: ReportRange, categoryId: string) {
  return useQuery({
    queryKey: ['reports', 'expense-rows', fromDate, toDate, categoryId],
    // The list of expenses names its page size `limit`; it takes no notice of `pageSize`.
    queryFn: () => readAll<ExpenseRow>(async (page) => (await api.get<{ data: ExpenseRow[]; total: number }>('/expenses', {
      params: { page, limit: 200, dateFrom: fromDate, dateTo: toDate, categoryId: categoryId || undefined },
    })).data),
    enabled: !!fromDate && !!toDate,
  });
}

export function useCashFlowSummary({ fromDate, toDate }: ReportRange) {
  return useQuery({
    queryKey: ['reports', 'cash-flow-summary', fromDate, toDate],
    queryFn: async () =>
      (await api.get<CashFlowResult>('/reports/accounting/cash-flow', { params: { from: fromDate, to: toDate } })).data,
    enabled: !!fromDate && !!toDate,
  });
}

/** Every movement on the cash, bank and mobile-money accounts, from the books, with the balances before and after. */
export function useCashMovements({ fromDate, toDate }: ReportRange) {
  return useQuery({
    queryKey: ['reports', 'cash-movements', fromDate, toDate],
    queryFn: async () => {
      let summary: CashFlowReportResult['summary'] | undefined;
      const all = await readAll<CashMovementRow>(async (page) => {
        const { data } = await api.get<CashFlowReportResult>('/accounts/cash-flow/report', {
          params: { from: fromDate, to: toDate, page, pageSize: 500 },
        });
        summary ??= data.summary;
        return data;
      });
      return { ...all, summary: summary! };
    },
    enabled: !!fromDate && !!toDate,
  });
}
