// src/pages/expenses/ExpensesPage.tsx
import { useAuthStore } from "@/stores/auth.store";
import { AttachmentPanel } from '@/components/dms/AttachmentPanel';
import { RecordChatter } from '@/features/communication/record-chatter';
import { useState, useEffect, useCallback } from "react";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
} from "@/components/ui/dialog";
import {
  Form,
  FormControl,
  FormField,
  FormItem,
  FormLabel,
  FormMessage,
} from "@/components/ui/form";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { Input } from "@/components/ui/input";
import { Button } from "@/components/ui/button";
import {
  Loader2,
  Package,
  Building2,
  Banknote,
  CreditCard,
  Receipt,
  CheckCircle,
  XCircle,
  Clock,
  AlertCircle,
  TrendingUp,
  BarChart3,
  Eye,
  Edit3,
  Trash2,
  ChevronDown,
  Search,
  Filter,
  X,
  RefreshCw,
  Plus,
  ChevronLeft,
  ChevronRight,
  Ban,
  RotateCcw,
} from "lucide-react";
import { useForm } from "react-hook-form";

import {
  expensesApi,
  suppliersApi,
  usersApi,
  accountsApi,
} from "@/lib/api/expenses";
import {
  expenseCategoriesApi,
  type ExpenseCategory,
} from "@/lib/api/expenseCategories";
import type {
  Expense,
  ExpenseStats,
  Account,
  User,
  AuditLogRow,
} from "../../types/expenses";
import { Link } from "react-router";

import { formatCurrency } from "@/lib/utils";
import { tx } from '@/lib/i18n/tx';
import { ExpenseExtraFields, extraFromExpense, extraToBody } from './ExpenseExtraFields';
import { expenseFlowApi } from '@/lib/api/expenseExtras';
import { localDay } from '@/lib/dates';
import { dateAs, dateTime } from '@/lib/format';

// ─── Types ─────────────────────────────────────────────────────────────────
interface Supplier {
  id: string;
  name: string;
  contactPerson?: string;
  phone?: string;
}

interface ExpenseFormData {
  categoryId: string;
  title: string;
  description: string;
  amount: string;
  expenseDate: string;
  notes: string;
  createdBy: string;
  supplierId: string;
  paymentType: "CASH" | "CREDIT";
  paymentMethod: string;
  accountId: string;
  paymentReference: string;
}

// ─── Constants ──────────────────────────────────────────────────────────────
// Categories are now a dynamic, user-managed list fetched from the API
// (see expenseCategoriesApi). The form/filter render the live list; existing
// expenses display their permanent `categoryName` snapshot.

const CASH_PAY_METHODS = [
  { value: "CASH", label: tx('Cash') },
  { value: "BANK_TRANSFER", label: tx('Bank Transfer') },
  { value: "MTN_MOBILE_MONEY", label: tx('MTN Mobile Money') },
  { value: "AIRTEL_MONEY", label: tx('Airtel Money') },
  { value: "CHEQUE", label: tx('Cheque') },
];

const STATUS_CONFIG: Record<
  string,
  { label: string; bg: string; text: string; dot: string; border: string }
> = {
  DRAFT: {
    label: tx('Draft'),
    bg: "bg-slate-50",
    text: "text-slate-600",
    dot: "bg-slate-400",
    border: "border-slate-200",
  },
  APPROVED: {
    label: tx('Approved'),
    bg: "bg-blue-50",
    text: "text-blue-700",
    dot: "bg-blue-400",
    border: "border-blue-200",
  },
  POSTED: {
    label: tx('Posted'),
    bg: "bg-indigo-50",
    text: "text-indigo-700",
    dot: "bg-indigo-400",
    border: "border-indigo-200",
  },
  RETURNED: {
    label: tx('Returned'),
    bg: "bg-amber-50",
    text: "text-amber-700",
    dot: "bg-amber-400",
    border: "border-amber-200",
  },
  REJECTED: {
    label: tx('Rejected'),
    bg: "bg-red-50",
    text: "text-red-700",
    dot: "bg-red-400",
    border: "border-red-200",
  },
  CANCELLED: {
    label: tx('Cancelled'),
    bg: "bg-slate-100",
    text: "text-slate-500",
    dot: "bg-slate-400",
    border: "border-slate-200",
  },
  VOID: {
    label: tx('Void'),
    bg: "bg-rose-50",
    text: "text-rose-700",
    dot: "bg-rose-500",
    border: "border-rose-200",
  },
  // Legacy values, in case old data is still around
  PENDING: {
    label: tx('Pending'),
    bg: "bg-amber-50",
    text: "text-amber-700",
    dot: "bg-amber-400",
    border: "border-amber-200",
  },
  PAID: {
    label: tx('Paid (legacy)'),
    bg: "bg-emerald-50",
    text: "text-emerald-700",
    dot: "bg-emerald-400",
    border: "border-emerald-200",
  },
};

const PAYMENT_STATUS_CONFIG: Record<
  string,
  { label: string; bg: string; text: string; dot: string; border: string }
> = {
  UNPAID: {
    label: tx('Unpaid'),
    bg: "bg-amber-50",
    text: "text-amber-700",
    dot: "bg-amber-400",
    border: "border-amber-200",
  },
  PARTIALLY_PAID: {
    label: tx('Partial'),
    bg: "bg-blue-50",
    text: "text-blue-700",
    dot: "bg-blue-400",
    border: "border-blue-200",
  },
  PAID: {
    label: tx('Paid'),
    bg: "bg-emerald-50",
    text: "text-emerald-700",
    dot: "bg-emerald-400",
    border: "border-emerald-200",
  },
};

// ─── Helpers ────────────────────────────────────────────────────────────────
// function fmtCurrency(n: number) {
//   return `UGX ${n.toLocaleString()}`;
// }

/** Display "{icon} {name}" for an expense using its live category (preferred)
 *  or its permanent snapshot name (history-safe if the category was deleted). */
function categoryDisplay(e: Expense): string {
  const icon = e.category?.icon ?? "🗂️";
  return `${icon} ${e.categoryName ?? e.category?.name ?? "—"}`;
}

function fmtDate(d: string) {
  return dateAs(d, {
    day: "2-digit",
    month: "short",
    year: "numeric",
  }, "en-UG");
}

function staffName(
  user?: { staff?: { firstName: string } | null } | null,
) {
  return user?.staff ? user.staff.firstName : "—";
}

// ─── Status Badge ────────────────────────────────────────────────────────────
function StatusBadge({ status }: { status: string }) {
  const c = STATUS_CONFIG[status] ?? STATUS_CONFIG.DRAFT;
  return (
    <span
      className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full text-xs font-semibold border ${c.bg} ${c.text} ${c.border}`}
    >
      <span className={`w-1.5 h-1.5 rounded-full ${c.dot}`} />
      {c.label}
    </span>
  );
}

// ─── Payment Type Badge ───────────────────────────────────────────────────────
function PaymentTypeBadge({ type }: { type?: string }) {
  if (!type) return null;
  return type === "CASH" ? (
    <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-xs font-medium bg-emerald-100 text-emerald-700 border border-emerald-200">
      <Banknote className="w-3 h-3" /> {tx('Cash')}
    </span>
  ) : (
    <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-xs font-medium bg-slate-100 text-slate-600 border border-slate-200">
      <CreditCard className="w-3 h-3" /> {tx('Credit')}
    </span>
  );
}

// ─── Stat Card ───────────────────────────────────────────────────────────────
function StatCard({
  label,
  value,
  sub,
  icon: Icon,
  color = "blue",
}: {
  label: string;
  value: string;
  sub?: string;
  icon: React.ElementType;
  color?: "blue" | "amber" | "emerald" | "slate" | "rose" | "violet";
}) {
  const palette = {
    blue: {
      grad: "from-blue-500 to-blue-600",
      iconBg: "bg-blue-400/30",
      sub: "text-blue-100",
    },
    amber: {
      grad: "from-amber-500 to-amber-600",
      iconBg: "bg-amber-400/30",
      sub: "text-amber-100",
    },
    emerald: {
      grad: "from-emerald-500 to-emerald-600",
      iconBg: "bg-emerald-400/30",
      sub: "text-emerald-100",
    },
    slate: {
      grad: "from-slate-600 to-slate-700",
      iconBg: "bg-slate-500/30",
      sub: "text-slate-200",
    },
    rose: {
      grad: "from-rose-500 to-rose-600",
      iconBg: "bg-rose-400/30",
      sub: "text-rose-100",
    },
    violet: {
      grad: "from-violet-500 to-violet-600",
      iconBg: "bg-violet-400/30",
      sub: "text-violet-100",
    },
  }[color];

  return (
    <div
      className={`relative overflow-hidden rounded-2xl bg-gradient-to-br ${palette.grad} py-1 px-6 text-white shadow-lg`}
    >
      <div className="flex items-start justify-between gap-3">
        <div className="min-w-0">
          <p
            className={`text-xs font-semibold uppercase tracking-widest ${palette.sub} mb-0`}
          >
            {label}
          </p>
          <p className="text-xl font-bold leading-tight truncate">{value}</p>
          {sub && (
            <p className={`text-xs mt-0 ${palette.sub} opacity-90`}>{sub}</p>
          )}
        </div>
        <div
          className={`shrink-0 w-10 h-10 ${palette.iconBg} rounded-xl flex items-center justify-center backdrop-blur-sm`}
        >
          <Icon className="w-5 h-5 text-white" />
        </div>
      </div>
      <div className="absolute -bottom-6 -right-6 w-24 h-24 rounded-full bg-white/5 pointer-events-none" />
    </div>
  );
}

// ─── Expense Form Dialog (AdminLTE Themed) ──────────────────────────────────
function ExpenseFormDialog({
  expense,
  suppliers,
  accounts,
  categories,
  onClose,
  onSaved,
}: {
  expense?: Expense | null;
  users: User[];
  suppliers: Supplier[];
  accounts: Account[];
  categories: ExpenseCategory[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const form = useForm<ExpenseFormData>({
    defaultValues: {
      categoryId: expense?.categoryId ?? expense?.category?.id ?? "",
      title: expense?.title ?? "",
      description: expense?.description ?? "",
      amount: expense ? String(expense.amount) : "",
      expenseDate: expense
        ? expense.expenseDate.split("T")[0]
        : localDay(),
      notes: expense?.notes ?? "",
      createdBy: "",
      supplierId: (expense as any)?.supplier?.id ?? "",
      paymentType: (expense as any)?.paymentType ?? "CREDIT",
      paymentMethod: "",
      accountId: accounts[0]?.id ?? "",
      paymentReference: "",
    },
  });

  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [extra, setExtra] = useState(() => extraFromExpense(expense as any));
  const [originalExtra] = useState(() => extraFromExpense(expense as any));
  const isCash = form.watch("paymentType") === "CASH";
  const isEdit = !!expense;

  const onSubmit = async (data: ExpenseFormData) => {
    if (!data.title.trim()) return setError(tx('Title is required'));
    if (!data.amount || +data.amount <= 0)
      return setError(tx('Enter a valid amount greater than 0'));
    if (isCash && !data.paymentMethod)
      return setError(tx('Select a payment method for cash expenses'));
    if (isCash && !data.accountId)
      return setError(tx('Select an account to debit for cash expenses'));
    if (!data.categoryId) return setError(tx('Select a category'));

    setSaving(true);
    setError("");
    try {
      const body: any = {
        title: data.title.trim(),
        description: data.description || undefined,
        amount: parseFloat(data.amount),
        categoryId: data.categoryId,
        expenseDate: data.expenseDate,
        notes: data.notes || undefined,
        // EXP-R1: "none" is the select's "None (Internal)" option, not an id; on edit null clears the supplier
        supplierId: data.supplierId && data.supplierId !== 'none' ? data.supplierId : expense ? null : undefined,
        paymentType: data.paymentType,
        ...extraToBody(extra, !!expense, expense ? originalExtra : undefined),
      };

      if (!isEdit) {
        if (isCash) {
          body.paymentMethod = data.paymentMethod;
          body.accountId = data.accountId;
          body.paymentReference = data.paymentReference || undefined;
        }
      }

      if (isEdit) {
        await expensesApi.update(expense!.id, body);
      } else {
        await expensesApi.create(body);
      }
      onSaved();
    } catch (e: any) {
      const msg = e.response?.data?.message;
      setError(
        Array.isArray(msg)
          ? msg.join(", ")
          : msg || e.message || tx('Failed to save'),
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-w-3xl p-0 border-none overflow-hidden shadow-2xl">
        {/* AdminLTE Themed Header */}
        <div className="bg-[#3c8dbc] px-4 py-3">
          <DialogHeader className="text-white">
            <DialogTitle className="text-xl font-bold text-white flex items-center gap-2">
              <Receipt className="h-5 w-5" />
              {isEdit ? tx('Edit: {{title}}', { title: expense?.title }) : tx('Add New Expense')}
            </DialogTitle>
          </DialogHeader>
        </div>

        <Form {...form}>
          <form onSubmit={form.handleSubmit(onSubmit)} className="bg-[#f4f6f9]">
            <div className="p-4 max-h-[70vh] overflow-y-auto space-y-6">
              {error && (
                <div className="flex items-start gap-2.5 p-3 bg-red-50 border border-red-200 rounded-xl text-red-700 text-sm">
                  <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
                  <span>{error}</span>
                </div>
              )}

              {/* SECTION: Identity */}
              <div className="bg-white rounded border shadow-sm overflow-hidden">
                <div className="p-4 grid grid-cols-1 gap-4 sm:grid-cols-2">
                  <FormField
                    control={form.control}
                    name="title"
                    render={({ field }) => (
                      <FormItem>
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Title *')}
                        </FormLabel>
                        <FormControl>
                          <Input
                            className="rounded-none border-gray-300 focus:border-[#3c8dbc]"
                            placeholder={tx('e.g. Monthly electricity bill')}
                            {...field}
                          />
                        </FormControl>
                        <FormMessage />
                      </FormItem>
                    )}
                  />
                  <FormField
                    control={form.control}
                    name="expenseDate"
                    render={({ field }) => (
                      <FormItem>
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Date')}
                        </FormLabel>
                        <FormControl>
                          <Input
                            type="date"
                            className="rounded-none border-gray-300 focus:border-[#3c8dbc]"
                            {...field}
                          />
                        </FormControl>
                        <FormMessage />
                      </FormItem>
                    )}
                  />
                  <FormField
                    control={form.control}
                    name="categoryId"
                    render={({ field }) => (
                      <FormItem>
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Category')}
                        </FormLabel>
                        <Select
                          onValueChange={field.onChange}
                          value={field.value}
                        >
                          <FormControl>
                            <SelectTrigger className="rounded-none border-gray-300">
                              <SelectValue placeholder={tx('Select Category')} />
                            </SelectTrigger>
                          </FormControl>
                          <SelectContent>
                            {categories.map((cat) => (
                              <SelectItem key={cat.id} value={cat.id}>
                                {cat.icon ? `${cat.icon} ` : ""}
                                {cat.name}
                                {cat.ledgerAccountId ? "" : tx('  · (no GL)')}
                              </SelectItem>
                            ))}
                          </SelectContent>
                        </Select>
                        <FormMessage />
                      </FormItem>
                    )}
                  />
                  <FormField
                    control={form.control}
                    name="supplierId"
                    render={({ field }) => (
                      <FormItem>
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Supplier')}
                        </FormLabel>
                        <Select
                          onValueChange={field.onChange}
                          value={field.value || "none"}
                        >
                          <FormControl>
                            <SelectTrigger className="rounded-none border-gray-300">
                              <SelectValue placeholder={tx('Select supplier…')} />
                            </SelectTrigger>
                          </FormControl>
                          <SelectContent>
                            <SelectItem value="none">
                              {tx('None (Internal)')}
                            </SelectItem>
                            {suppliers.map((s) => (
                              <SelectItem key={s.id} value={s.id}>
                                {s.name}
                                {s.contactPerson ? ` — ${s.contactPerson}` : ""}
                              </SelectItem>
                            ))}
                          </SelectContent>
                        </Select>
                        <p className="text-[10px] text-muted-foreground mt-1">
                          {tx('Link to external vendor or mark as internal expense.')}
                        </p>
                      </FormItem>
                    )}
                  />
                  <FormField
                    control={form.control}
                    name="description"
                    render={({ field }) => (
                      <FormItem className="sm:col-span-2">
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Description')}
                        </FormLabel>
                        <FormControl>
                          <Input
                            className="rounded-none border-gray-300 focus:border-[#3c8dbc]"
                            placeholder={tx('Additional details about this expense')}
                            {...field}
                          />
                        </FormControl>
                        <FormMessage />
                      </FormItem>
                    )}
                  />
                </div>
              </div>

              {/* SECTION: EX-1 accounting, tax & controls (ADR-S052) */}
              <ExpenseExtraFields value={extra} onChange={setExtra} />

              {/* SECTION: Amount & Payment Grid */}
              <div className="grid grid-cols-2 md:grid-cols-2 gap-2">
                {/* Amount Card */}
                <div className="bg-white rounded border shadow-sm overflow-hidden">
                  <div className="bg-gray-50 px-4 py-2 border-b text-sm font-bold text-gray-700 uppercase tracking-wider">
                    {tx('Amount Details')}
                  </div>
                  <div className="p-4 space-y-4">
                    <FormField
                      control={form.control}
                      name="amount"
                      render={({ field }) => (
                        <FormItem>
                          <FormLabel className="text-xs font-bold text-gray-500 uppercase">
                            {tx('Amount ({{currency}}) *', { currency: useAuthStore.getState().organization?.currencyCode ?? '' })}
                          </FormLabel>
                          <div className="relative">
                            <span className="absolute left-3 top-1/2 -translate-y-1/2 text-xs font-bold text-slate-400 pointer-events-none">
                              {useAuthStore.getState().organization?.currencyCode ?? ''}
                            </span>
                            <FormControl>
                              <Input
                                type="number"
                                min={0}
                                className="rounded-none border-gray-300 pl-12 focus:border-[#3c8dbc]"
                                placeholder="0"
                                {...field}
                              />
                            </FormControl>
                          </div>
                          <FormMessage />
                        </FormItem>
                      )}
                    />
                    <FormField
                      control={form.control}
                      name="paymentType"
                      render={({ field }) => (
                        <FormItem>
                          <FormLabel className="text-xs font-bold text-gray-500 uppercase">
                            {tx('Payment Type')}
                          </FormLabel>
                          <Select
                            onValueChange={field.onChange}
                            value={field.value}
                          >
                            <FormControl>
                              <SelectTrigger className="rounded-none border-gray-300">
                                <SelectValue placeholder={tx('Select type')} />
                              </SelectTrigger>
                            </FormControl>
                            <SelectContent>
                              <SelectItem value="CREDIT">
                                <CreditCard className="w-4 h-4 inline mr-2" />{" "}
                                {tx('Credit (Pay Later)')}
                              </SelectItem>
                              <SelectItem value="CASH">
                                <Banknote className="w-4 h-4 inline mr-2" />{" "}
                                {tx('Cash (Pay Now)')}
                              </SelectItem>
                            </SelectContent>
                          </Select>
                        </FormItem>
                      )}
                    />
                  </div>
                </div>

                {/* Cash Payment Card */}
                {isCash && !isEdit && (
                  <div className="bg-white rounded border border-l-4 border-l-emerald-500 shadow-sm overflow-hidden">
                    <div className="bg-emerald-50/50 px-4 py-2 border-b text-sm font-bold text-emerald-700 uppercase tracking-wider text-right">
                      {tx('Cash Payment Details')}
                    </div>
                    <div className="p-4 space-y-4">
                      <FormField
                        control={form.control}
                        name="paymentMethod"
                        render={({ field }) => (
                          <FormItem>
                            <FormLabel className="text-xs font-bold text-gray-500 uppercase">
                              {tx('Payment Method *')}
                            </FormLabel>
                            <Select
                              onValueChange={field.onChange}
                              value={field.value}
                            >
                              <FormControl>
                                <SelectTrigger className="rounded-none border-gray-300">
                                  <SelectValue placeholder={tx('Select method')} />
                                </SelectTrigger>
                              </FormControl>
                              <SelectContent>
                                {CASH_PAY_METHODS.map((m) => (
                                  <SelectItem key={m.value} value={m.value}>
                                    {m.label}
                                  </SelectItem>
                                ))}
                              </SelectContent>
                            </Select>
                            <FormMessage />
                          </FormItem>
                        )}
                      />
                      <FormField
                        control={form.control}
                        name="accountId"
                        render={({ field }) => (
                          <FormItem>
                            <FormLabel className="text-xs font-bold text-gray-500 uppercase">
                              {tx('Debit Account *')}
                            </FormLabel>
                            <Select
                              onValueChange={field.onChange}
                              value={field.value}
                            >
                              <FormControl>
                                <SelectTrigger className="rounded-none border-gray-300">
                                  <SelectValue placeholder={tx('Select account')} />
                                </SelectTrigger>
                              </FormControl>
                              <SelectContent>
                                {accounts.map((a) => (
                                  <SelectItem key={a.id} value={a.id}>
                                    {a.name} · {formatCurrency(a.currentBalance)}
                                  </SelectItem>
                                ))}
                              </SelectContent>
                            </Select>
                            <FormMessage />
                          </FormItem>
                        )}
                      />
                      <FormField
                        control={form.control}
                        name="paymentReference"
                        render={({ field }) => (
                          <FormItem>
                            <FormLabel className="text-xs font-bold text-gray-500 uppercase">
                              {tx('Reference / Txn ID')}
                            </FormLabel>
                            <FormControl>
                              <Input
                                className="rounded-none border-gray-300 focus:border-[#3c8dbc]"
                                placeholder={tx('Optional transaction reference')}
                                {...field}
                              />
                            </FormControl>
                          </FormItem>
                        )}
                      />
                    </div>
                  </div>
                )}
              </div>

              {/* SECTION: Metadata & Notes */}
              <div className="bg-white rounded border shadow-sm overflow-hidden">
                <div className="bg-gray-50 px-4 py-2 border-b">
                  <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
                    <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
                    {tx('Metadata & Notes')}
                  </h3>
                </div>
                <div className="p-4 space-y-4">
                  {/* EXP-R4: the server records who created the expense (the signed-in user); no picker */}
                  <FormField
                    control={form.control}
                    name="notes"
                    render={({ field }) => (
                      <FormItem>
                        <FormLabel className="text-xs font-bold uppercase text-gray-500">
                          {tx('Internal Notes')}
                        </FormLabel>
                        <FormControl>
                          <textarea
                            className="w-full rounded-none border-gray-300 focus:border-[#3c8dbc] px-3 py-2 text-sm bg-white"
                            rows={3}
                            placeholder={tx('Optional internal notes...')}
                            {...field}
                          />
                        </FormControl>
                      </FormItem>
                    )}
                  />
                </div>
              </div>

              {/* Info Banner */}
              {isCash && !isEdit && (
                <div className="flex items-start gap-2.5 p-3 bg-emerald-50 border border-emerald-200 rounded-xl text-emerald-700 text-xs">
                  <CheckCircle className="w-4 h-4 mt-0.5 shrink-0" />
                  <span>
                    {tx('This expense will be')}{" "}
                    <strong>{tx('automatically registered as Paid')}</strong> {tx('once saved.')}
                  </span>
                </div>
              )}
              {!isCash && !isEdit && (
                <div className="flex items-start gap-2.5 p-3 bg-blue-50 border border-blue-200 rounded-xl text-blue-700 text-xs">
                  <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
                  <span>
                    {tx('This expense will be saved as')} <strong>{tx('Approved')}</strong>{tx('. You can record payment later.')}
                  </span>
                </div>
              )}
            </div>

            {/* Footer Bar */}
            <div className="bg-white px-6 py-4 flex justify-between items-center border-t">
              <span className="text-[10px] text-gray-400 font-bold uppercase tracking-widest">
                {isEdit ? tx('Editing: {{title}}', { title: expense?.title }) : tx('New Expense Entry')}
              </span>
              <div className="flex gap-3">
                <Button
                  type="button"
                  variant="outline"
                  className="rounded-none px-6"
                  onClick={onClose}
                  disabled={saving}
                >
                  {tx('Cancel')}
                </Button>
                <Button
                  type="submit"
                  className="bg-[#3c8dbc] hover:bg-[#367fa9] rounded-none px-8 font-bold shadow-md"
                  disabled={saving}
                >
                  {saving ? (
                    <Loader2 className="mr-2 h-4 w-4 animate-spin" />
                  ) : null}
                  {isEdit
                    ? tx('UPDATE EXPENSE')
                    : isCash
                      ? tx('SAVE & PAY')
                      : tx('CREATE EXPENSE')}
                </Button>
              </div>
            </div>
          </form>
        </Form>
      </DialogContent>
    </Dialog>
  );
}

// ─── Audit Trail Section ─────────────────────────────────────────────────────
const AUDIT_ACTION_STYLE: Record<string, string> = {
  CREATE: "bg-emerald-50 text-emerald-700",
  UPDATE: "bg-amber-50 text-amber-700",
  PAY: "bg-sky-50 text-sky-700",
  VOID: "bg-red-50 text-red-700",
  CANCEL: "bg-slate-100 text-slate-600",
  DELETE: "bg-red-50 text-red-700",
};

function ExpenseAuditSection({ expenseId }: { expenseId: string }) {
  const [rows, setRows] = useState<AuditLogRow[]>([]);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let active = true;
    setLoading(true);
    expensesApi
      .getAudit(expenseId)
      .then((data: AuditLogRow[]) => active && setRows(data ?? []))
      .catch(() => active && setRows([]))
      .finally(() => active && setLoading(false));
    return () => {
      active = false;
    };
  }, [expenseId]);

  return (
    <div className="bg-white rounded border shadow-sm overflow-hidden">
      <div className="bg-gray-50 px-4 py-2 border-b">
        <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
          <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
          {tx('Audit Trail')}
        </h3>
      </div>
      <div className="p-4">
        {loading ? (
          <div className="flex items-center gap-2 text-sm text-slate-400">
            <Loader2 className="w-4 h-4 animate-spin" /> {tx('Loading history…')}
          </div>
        ) : rows.length === 0 ? (
          <p className="text-sm text-slate-400">{tx('No audit history recorded.')}</p>
        ) : (
          <ol className="space-y-3">
            {rows.map((r) => (
              <li key={r.id} className="flex gap-3 text-sm">
                <span
                  className={`shrink-0 h-fit text-[10px] font-bold uppercase px-2 py-0.5 rounded ${
                    AUDIT_ACTION_STYLE[r.action] ?? "bg-slate-100 text-slate-600"
                  }`}
                >
                  {r.action}
                </span>
                <div className="min-w-0">
                  <p className="text-slate-700">
                    <span className="font-medium">
                      {r.entityType === "Payment" ? tx('Payment') : tx('Expense')}
                    </span>{" "}
                    {r.action.toLowerCase()} {tx('by')}{" "}
                    <span className="font-medium">
                      {r.userName ?? r.userId ?? "system"}
                    </span>
                  </p>
                  <p className="text-xs text-slate-400">
                    {dateTime(r.createdAt, "en-UG")}
                  </p>
                  {r.reason && (
                    <p className="text-xs text-slate-500 italic mt-0.5">
                      "{r.reason}"
                    </p>
                  )}
                </div>
              </li>
            ))}
          </ol>
        )}
      </div>
    </div>
  );
}

// ─── Expense Detail Dialog (AdminLTE Themed) ────────────────────────────────
function ExpenseDetailDialog({
  expense,
  onClose,
}: {
  expense: Expense;
  onClose: () => void;
}) {
  const supplier = (expense as any).supplier;

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-w-2xl p-0 border-none overflow-hidden shadow-2xl">
        {/* AdminLTE Themed Header */}
        <div className="bg-[#0369a1] px-4 py-3">
          <DialogHeader className="text-white">
            <DialogTitle className="text-xl font-bold text-white flex items-center gap-2">
              <Receipt className="h-5 w-5" />
              {tx('Expense Details')}
            </DialogTitle>
            <DialogDescription className="text-sky-100 opacity-90">
              {tx('View complete information about this expense record')}
            </DialogDescription>
          </DialogHeader>
        </div>

        <div className="bg-[#f4f6f9]">
          <div className="p-4 max-h-[70vh] overflow-y-auto space-y-6">
            {/* Hero Summary */}
            <div className="rounded-xl bg-[#0369a1] from-slate-800 to-slate-900 p-5 text-white">
              <p className="text-xs text-slate-400 uppercase tracking-wider font-medium">
                {categoryDisplay(expense)}
              </p>
              <p className="text-3xl font-bold mt-2">
                {formatCurrency(expense.amount)}
              </p>
              <p className="text-sm text-slate-300 mt-1">{expense.title}</p>
              <div className="flex items-center gap-2 mt-3">
                <StatusBadge status={expense.status} />
                <PaymentTypeBadge type={(expense as any).paymentType} />
              </div>
            </div>

            {/* SECTION: Core Details */}
            <div className="bg-white rounded border shadow-sm overflow-hidden">
              <div className="bg-gray-50 px-4 py-2 border-b">
                <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
                  <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
                  {tx('Core Information')}
                </h3>
              </div>
              <div className="p-4 grid grid-cols-1 sm:grid-cols-2 gap-4">
                {[
                  {
                    label: tx('Expense Code'),
                    value: expense.expenseCode,
                    mono: true,
                  },
                  { label: tx('Date'), value: fmtDate(expense.expenseDate) },
                  { label: tx('Created By'), value: staffName(expense.createdBy) },
                  {
                    label: tx('Category'),
                    value: categoryDisplay(expense),
                  },
                ].map(({ label, value, mono }) => (
                  <div key={label}>
                    <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                      {label}
                    </p>
                    <p
                      className={`text-sm font-semibold text-slate-700 ${mono ? "font-mono text-xs" : ""}`}
                    >
                      {value}
                    </p>
                  </div>
                ))}
              </div>
            </div>

            {/* SECTION: Supplier & Payment */}
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              {supplier && (
                <div className="bg-white rounded border shadow-sm overflow-hidden">
                  <div className="bg-gray-50 px-4 py-2 border-b">
                    <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
                      <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
                      {tx('Supplier')}
                    </h3>
                  </div>
                  <div className="p-4 space-y-2">
                    <p className="text-sm font-semibold text-slate-700">
                      {supplier.name}
                    </p>
                    {supplier.contactPerson && (
                      <p className="text-xs text-slate-400">
                        {supplier.contactPerson}
                      </p>
                    )}
                    {supplier.phone && (
                      <p className="text-xs text-slate-400">{supplier.phone}</p>
                    )}
                  </div>
                </div>
              )}

              <div className="bg-white rounded border shadow-sm overflow-hidden">
                <div className="bg-gray-50 px-4 py-2 border-b">
                  <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
                    <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
                    {tx('Payment Info')}
                  </h3>
                </div>
                <div className="p-4 space-y-2">
                  <p className="text-xs font-bold uppercase text-gray-500">
                    {tx('Type')}
                  </p>
                  <PaymentTypeBadge type={(expense as any).paymentType} />
                  {(expense as any).paymentMethod && (
                    <>
                      <p className="text-xs font-bold uppercase text-gray-500 mt-3">
                        {tx('Method')}
                      </p>
                      <p className="text-sm font-semibold text-slate-700">
                        {(expense as any).paymentMethod}
                      </p>
                    </>
                  )}
                  {(expense as any).paymentReference && (
                    <>
                      <p className="text-xs font-bold uppercase text-gray-500 mt-3">
                        {tx('Reference')}
                      </p>
                      <p className="text-sm font-mono text-slate-700">
                        {(expense as any).paymentReference}
                      </p>
                    </>
                  )}
                </div>
              </div>
            </div>

            {/* SECTION: Workflow & Notes */}
            <div className="bg-white rounded border shadow-sm overflow-hidden">
              <div className="bg-gray-50 px-4 py-2 border-b">
                <h3 className="text-sm font-bold text-gray-700 uppercase tracking-wider flex items-center gap-2">
                  <span className="w-1 h-4 bg-[#3c8dbc] rounded-full" />
                  {tx('Workflow & Notes')}
                </h3>
              </div>
              <div className="p-4 space-y-4">
                <div className="grid grid-cols-1 sm:grid-cols-3 gap-4">
                  <div>
                    <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                      {tx('Status')}
                    </p>
                    <StatusBadge status={expense.status} />
                  </div>
                  {expense.approvedBy && (
                    <div>
                      <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                        {tx('Approved By')}
                      </p>
                      <p className="text-sm font-semibold text-slate-700">
                        {staffName(expense.approvedBy)}
                      </p>
                    </div>
                  )}
                  {expense.paidAt && (
                    <div>
                      <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                        {tx('Paid At')}
                      </p>
                      <p className="text-sm font-semibold text-slate-700">
                        {fmtDate(expense.paidAt)}
                      </p>
                    </div>
                  )}
                </div>
                {expense.notes && (
                  <div>
                    <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                      {tx('Notes')}
                    </p>
                    <p className="text-sm text-slate-600 bg-slate-50 p-3 rounded border">
                      {expense.notes}
                    </p>
                  </div>
                )}
                {expense.approvalNotes && (
                  <div>
                    <p className="text-xs font-bold uppercase text-gray-500 mb-1">
                      {tx('Approval Notes')}
                    </p>
                    <p className="text-sm text-slate-600 bg-slate-50 p-3 rounded border">
                      {expense.approvalNotes}
                    </p>
                  </div>
                )}
              </div>
            </div>

            {/* SECTION: Receipts (DMS, ADR-S044) */}
            <AttachmentPanel resType="expense" resId={expense.id} title={tx('Receipts & documents')} tags={['Receipt']} />

            {/* SECTION: Audit Trail */}
            <ExpenseAuditSection expenseId={expense.id} />

            {/* SECTION: Discussion (ADR-S064 chatter) */}
            <RecordChatter contextType="Expense" contextId={expense.id} className="bg-white" />
          </div>

          {/* Footer Bar */}
          <div className="bg-white px-6 py-4 flex justify-end items-center border-t">
            <Button
              variant="outline"
              className="rounded-none px-6"
              onClick={onClose}
            >
              {tx('Close')}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

// ─── Pay Expense Dialog (AdminLTE Themed) ───────────────────────────────────
function PayExpenseDialog({
  expense,
  accounts,
  onClose,
  onSaved,
}: {
  expense: Expense;
  accounts: Account[];
  users: User[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form, setForm] = useState({
    paymentMethod: "",
    reference: "",
    accountId: accounts[0]?.id ?? "",
    paymentNotes: "",
    amount: "",
    foreignAmount: "",
    exchangeRate: "",
  });
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  // FX-2 E: a foreign-currency expense can be paid in its currency, with the payment-date rate (realised FX)
  const expCcy = (expense as any).currencyCode as string | undefined;
  const orgCcy = useAuthStore.getState().organization?.currencyCode;
  const foreignExpense = !!expCcy && expCcy !== orgCcy;

  const selectedAccount = accounts.find((a) => a.id === form.accountId);
  // EXP-R4: a partly paid expense owes only its balance
  const outstanding = Math.max(
    0,
    Number(expense.amount) - Number((expense as any).amountPaid ?? 0),
  );
  const paying = form.amount ? parseFloat(form.amount) || 0 : outstanding;

  const handlePay = async () => {
    if (!form.paymentMethod) return setError(tx('Select a payment method'));
    if (!form.accountId) return setError(tx('Select an account to debit'));
    if (form.amount && !foreignExpense) {
      const a = parseFloat(form.amount);
      if (!(a > 0)) return setError(tx('Enter an amount greater than 0'));
      if (a > outstanding + 0.005)
        return setError(
          tx('At most {{v1}} is still owed on this expense', { v1: formatCurrency(outstanding) }),
        );
    }

    setSaving(true);
    setError("");
    try {
      await expensesApi.pay(expense.id, {
        paymentMethod: form.paymentMethod,
        reference: form.reference || undefined,
        ...(form.amount && !form.foreignAmount ? { amount: parseFloat(form.amount) } : {}),
        ...(foreignExpense && form.foreignAmount ? { foreignAmount: parseFloat(form.foreignAmount) } : {}),
        ...(foreignExpense && form.exchangeRate ? { exchangeRate: parseFloat(form.exchangeRate) } : {}),
        paymentNotes: form.paymentNotes || undefined,
        accountId: form.accountId,
      });
      onSaved();
    } catch (e: any) {
      const msg = e.response?.data?.message;
      setError(
        Array.isArray(msg)
          ? msg.join(", ")
          : msg || e.message || tx('Payment failed'),
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-w-lg p-0 border-none overflow-hidden shadow-2xl">
        <div className="bg-[#3c8dbc] px-4 py-3">
          <DialogHeader className="text-white">
            <DialogTitle className="text-xl font-bold text-white flex items-center gap-2">
              <Banknote className="h-5 w-5" />
              {tx('Process Payment')}
            </DialogTitle>
            <DialogDescription className="text-sky-100 opacity-90">
              {tx('Record cash-out and mark expense as paid')}
            </DialogDescription>
          </DialogHeader>
        </div>

        <div className="bg-[#f4f6f9] p-4 space-y-4 max-h-[70vh] overflow-y-auto">
          {/* Amount Summary */}
          <div className="rounded-xl bg-gradient-to-br from-slate-800 to-slate-900 p-4 text-white">
            <div className="flex items-start justify-between">
              <div>
                <p className="text-xs text-slate-400 font-medium uppercase tracking-wider">
                  {tx('Paying')}
                </p>
                <p className="font-semibold mt-0.5">{expense.title}</p>
                <p className="text-xs text-slate-400 mt-0.5">
                  {categoryDisplay(expense)} · {expense.expenseCode}
                </p>
                {(expense as any).supplier && (
                  <p className="text-xs text-slate-400 mt-0.5">
                    <Building2 className="w-3 h-3 inline mr-1" />
                    {(expense as any).supplier.name}
                  </p>
                )}
              </div>
              <div className="text-right">
                <p className="text-2xl font-bold">{formatCurrency(outstanding)}</p>
                {outstanding !== Number(expense.amount) && (
                  <p className="text-xs text-slate-400 mt-0.5">
                    {tx('of {{v1}} ({{v2}} paid)', {
                      v1: formatCurrency(expense.amount),
                      v2: formatCurrency((expense as any).amountPaid ?? 0),
                    })}
                  </p>
                )}
              </div>
            </div>
          </div>

          {error && (
            <div className="flex items-start gap-2.5 p-3 bg-red-50 border border-red-200 rounded-xl text-red-700 text-sm">
              <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
              <span>{error}</span>
            </div>
          )}

          <div className="grid grid-cols-1 gap-4">
            {/* EXP-R4: the server records who paid (the signed-in user); no picker */}
            {foreignExpense && (
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                    {tx('Amount in {{v1}}', { v1: expCcy })}
                  </label>
                  <input type="number" min="0" step="0.01" value={form.foreignAmount}
                    placeholder={tx('Whole balance')}
                    onChange={(e) => setForm((p) => ({ ...p, foreignAmount: e.target.value }))}
                    className="w-full px-3 py-2 rounded-none border border-gray-300 text-sm" />
                </div>
                <div>
                  <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                    {tx('Rate on payment date')}
                  </label>
                  <input type="number" min="0" step="any" value={form.exchangeRate}
                    placeholder={tx('Rate table')}
                    onChange={(e) => setForm((p) => ({ ...p, exchangeRate: e.target.value }))}
                    className="w-full px-3 py-2 rounded-none border border-gray-300 text-sm" />
                </div>
                <p className="col-span-2 text-xs text-slate-500">
                  {tx('Pay from a functional account or an account held in {{v1}}; the difference to the expense rate is realised exchange gain or loss.', { v1: expCcy })}
                </p>
              </div>
            )}

            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('Debit Account *')}
              </label>
              <select
                value={form.accountId}
                onChange={(e) =>
                  setForm((p) => ({ ...p, accountId: e.target.value }))
                }
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              >
                <option value="">{tx('— Select account —')}</option>
                {accounts.map((a) => (
                  <option key={a.id} value={a.id}>
                    {a.name} · {a.currency} {formatCurrency(a.currentBalance)}
                  </option>
                ))}
              </select>
              {selectedAccount && (
                <p className="text-xs text-slate-500 mt-1">
                  {tx('Balance after:')}{" "}
                  <span
                    className={`font-semibold ${selectedAccount.currentBalance - paying < 0 ? "text-red-600" : "text-emerald-600"}`}
                  >
                    {formatCurrency(selectedAccount.currentBalance - paying)}
                  </span>
                </p>
              )}
            </div>

            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('Payment Method *')}
              </label>
              <select
                value={form.paymentMethod}
                onChange={(e) =>
                  setForm((p) => ({ ...p, paymentMethod: e.target.value }))
                }
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              >
                <option value="">{tx('— Select method —')}</option>
                {CASH_PAY_METHODS.map((m) => (
                  <option key={m.value} value={m.value}>
                    {m.label}
                  </option>
                ))}
              </select>
            </div>

            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('Amount to pay (blank = full balance)')}
              </label>
              <input
                type="number"
                min={0}
                value={form.amount}
                onChange={(e) =>
                  setForm((p) => ({ ...p, amount: e.target.value }))
                }
                placeholder={tx('Full balance')}
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              />
            </div>

            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('Reference / Txn ID')}
              </label>
              <input
                value={form.reference}
                onChange={(e) =>
                  setForm((p) => ({ ...p, reference: e.target.value }))
                }
                placeholder={tx('Optional')}
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              />
            </div>
          </div>
        </div>

        <div className="bg-white px-6 py-4 flex justify-end items-center border-t">
          <div className="flex gap-3">
            <Button
              variant="outline"
              className="rounded-none px-6"
              onClick={onClose}
            >
              {tx('Cancel')}
            </Button>
            <Button
              className="bg-[#3c8dbc] hover:bg-[#367fa9] rounded-none px-8 font-bold shadow-md"
              onClick={handlePay}
              disabled={
                saving || !form.accountId || !form.paymentMethod
              }
            >
              {saving ? (
                <>
                  <Loader2 className="mr-2 h-4 w-4 animate-spin" /> {tx('Processing…')}
                </>
              ) : (
                <>
                  <CheckCircle className="w-4 h-4 mr-2" /> {tx('Confirm Payment')}
                </>
              )}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

// ─── Approve Dialog (AdminLTE Themed) ───────────────────────────────────────
function ApproveDialog({
  expense,
  onClose,
  onSaved,
}: {
  expense: Expense;
  users: User[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [approvalNotes, setApprovalNotes] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");

  const handleApprove = async () => {
    setSaving(true);
    setError("");
    try {
      await expensesApi.approve(expense.id, {
        approvalNotes: approvalNotes || undefined,
      });
      onSaved();
    } catch (e: any) {
      const msg = e.response?.data?.message;
      setError(
        Array.isArray(msg)
          ? msg.join(", ")
          : msg || e.message || tx('Approval failed'),
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-w-md p-0 border-none overflow-hidden shadow-2xl">
        <div className="bg-[#3c8dbc] px-4 py-3">
          <DialogHeader className="text-white">
            <DialogTitle className="text-xl font-bold text-white flex items-center gap-2">
              <CheckCircle className="h-5 w-5" />
              {tx('Approve Expense')}
            </DialogTitle>
            <DialogDescription className="text-sky-100 opacity-90">
              {tx('Confirm approval for this expense request')}
            </DialogDescription>
          </DialogHeader>
        </div>

        <div className="bg-[#f4f6f9] p-4 space-y-4">
          {error && (
            <div className="flex items-start gap-2.5 p-3 bg-red-50 border border-red-200 rounded-xl text-red-700 text-sm">
              <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
              <span>{error}</span>
            </div>
          )}

          <div className="rounded-xl bg-gradient-to-br from-slate-800 to-slate-900 p-4 text-white">
            <p className="text-xs text-slate-400 uppercase tracking-wider">
              {tx('Approving')}
            </p>
            <p className="font-semibold mt-0.5">{expense.title}</p>
            <p className="text-2xl font-bold mt-2">
              {formatCurrency(expense.amount)}
            </p>
          </div>

          {/* EXP-R4: the server records the approver (the signed-in user); no picker */}
          <div>
            <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
              {tx('Approval Notes')}
            </label>
            <textarea
              value={approvalNotes}
              onChange={(e) => setApprovalNotes(e.target.value)}
              placeholder={tx('Optional notes...')}
              rows={3}
              className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm resize-none"
            />
          </div>
        </div>

        <div className="bg-white px-6 py-4 flex justify-end items-center border-t">
          <div className="flex gap-3">
            <Button
              variant="outline"
              className="rounded-none px-6"
              onClick={onClose}
            >
              {tx('Cancel')}
            </Button>
            <Button
              className="bg-[#3c8dbc] hover:bg-[#367fa9] rounded-none px-8 font-bold shadow-md"
              onClick={handleApprove}
              disabled={saving}
            >
              {saving ? (
                <>
                  <Loader2 className="mr-2 h-4 w-4 animate-spin" /> {tx('Approving…')}
                </>
              ) : (
                tx('Approve')
              )}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

// ─── Reject Dialog (AdminLTE Themed) ────────────────────────────────────────
function RejectDialog({
  expense,
  onClose,
  onSaved,
}: {
  expense: Expense;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [reason, setReason] = useState("");
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");

  const handleReject = async () => {
    setSaving(true);
    setError("");
    try {
      await expensesApi.reject(expense.id, reason || undefined);
      onSaved();
    } catch (e: any) {
      // EXP-R4: the server's message in the dialog, not a browser alert
      const msg = e.response?.data?.message;
      setError(Array.isArray(msg) ? msg.join(", ") : msg || e.message);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="max-w-md p-0 border-none overflow-hidden shadow-2xl">
        <div className="bg-red-600 px-4 py-3">
          <DialogHeader className="text-white">
            <DialogTitle className="text-xl font-bold text-white flex items-center gap-2">
              <XCircle className="h-5 w-5" />
              {tx('Reject Expense')}
            </DialogTitle>
            <DialogDescription className="text-red-100 opacity-90">
              {tx('Provide reason for rejecting this expense')}
            </DialogDescription>
          </DialogHeader>
        </div>

        <div className="bg-[#f4f6f9] p-4 space-y-4">
          {error && (
            <div className="flex items-start gap-2.5 p-3 bg-red-50 border border-red-200 rounded-xl text-red-700 text-sm">
              <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
              <span>{error}</span>
            </div>
          )}
          <div className="rounded-xl bg-gradient-to-br from-slate-800 to-slate-900 p-4 text-white">
            <p className="text-xs text-slate-400 uppercase tracking-wider">
              {tx('Rejecting')}
            </p>
            <p className="font-semibold mt-0.5">{expense.title}</p>
            <p className="text-2xl font-bold mt-2">
              {formatCurrency(expense.amount)}
            </p>
          </div>

          <div>
            <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
              {tx('Rejection Reason')}
            </label>
            <textarea
              value={reason}
              onChange={(e) => setReason(e.target.value)}
              placeholder={tx('Enter reason for rejection...')}
              rows={4}
              className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-red-500 bg-white text-sm resize-none"
            />
          </div>
        </div>

        <div className="bg-white px-6 py-4 flex justify-end items-center border-t">
          <div className="flex gap-3">
            <Button
              variant="outline"
              className="rounded-none px-6"
              onClick={onClose}
            >
              {tx('Cancel')}
            </Button>
            <Button
              className="bg-red-600 hover:bg-red-700 rounded-none px-8 font-bold shadow-md"
              onClick={handleReject}
              disabled={saving}
            >
              {saving ? (
                <>
                  <Loader2 className="mr-2 h-4 w-4 animate-spin" /> {tx('Rejecting…')}
                </>
              ) : (
                tx('Reject')
              )}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

// ─── Main Page ────────────────────────────────────────────────────────────────
export function ExpensesPage() {
  const [expenses, setExpenses] = useState<Expense[]>([]);
  const [stats, setStats] = useState<ExpenseStats | null>(null);
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [users, setUsers] = useState<User[]>([]);
  const [suppliers, setSuppliers] = useState<Supplier[]>([]);
  const [categories, setCategories] = useState<ExpenseCategory[]>([]);
  const [loading, setLoading] = useState(true);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(1);
  const limit = 15;

  const [search, setSearch] = useState("");
  const [categoryFilter, setCategoryFilter] = useState("");
  const [statusFilter, setStatusFilter] = useState("");
  const [dateFrom, setDateFrom] = useState("");
  const [dateTo, setDateTo] = useState("");
  const [showFilters, setShowFilters] = useState(false);

  const [expenseDialog, setExpenseDialog] = useState<{
    open: boolean;
    expense?: Expense | null;
  }>({ open: false });
  const [payDialog, setPayDialog] = useState<{
    open: boolean;
    expense?: Expense;
  }>({ open: false });
  const [approveDialog, setApproveDialog] = useState<{
    open: boolean;
    expense?: Expense;
  }>({ open: false });
  const [rejectDialog, setRejectDialog] = useState<{
    open: boolean;
    expense?: Expense;
  }>({ open: false });
  const [detailDialog, setDetailDialog] = useState<Expense | null>(null);
  const [paymentTypeFilter, setPaymentTypeFilter] = useState("");
  const [paymentStatusFilter, setPaymentStatusFilter] = useState("");
  const [pageError, setPageError] = useState("");
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const can = {
    create: hasPermission("expense:create"),
    update: hasPermission("expense:update"),
    approve: hasPermission("expense:approve"),
    pay: hasPermission("expense:post"),
    cancel: hasPermission("expense:cancel"),
  };
  const showError = (e: any) => {
    const msg = e?.response?.data?.message;
    setPageError(Array.isArray(msg) ? msg.join(", ") : msg || e?.message || tx('Something went wrong'));
  };

  // EXP-R4: the user list (needs user.read) and the suppliers are optional extras: a failure there must not empty
  // the expense list.
  useEffect(() => {
    if (hasPermission('user:read')) {
      usersApi
        .getAll()
        .then((d: any) => setUsers(Array.isArray(d) ? d : (d.data ?? [])))
        .catch(() => setUsers([]));
    }
    suppliersApi
      .getAll()
      .then((d: any) => setSuppliers(Array.isArray(d) ? d : (d.data ?? [])))
      .catch(() => setSuppliers([]));
  }, [hasPermission]);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const [expensesData, statsData, accountsData] =
        await Promise.all([
          expensesApi.getAll({
            page,
            limit,
            categoryId: categoryFilter || undefined,
            status: (statusFilter || undefined) as any,
            dateFrom: dateFrom || undefined,
            dateTo: dateTo || undefined,
            search: search || undefined,
            paymentType: paymentTypeFilter || undefined,
            paymentStatus: paymentStatusFilter || undefined,
          }),
          expensesApi.getStats(dateFrom || undefined, dateTo || undefined),
          accountsApi.getAll().catch(() => []),
        ]);
      setExpenses(expensesData.data ?? []);
      setTotal(expensesData.total ?? 0);
      setStats(statsData);
      setAccounts(
        Array.isArray(accountsData)
          ? accountsData
          : (accountsData.accounts ?? []),
      );
      setPageError("");
    } catch (e: any) {
      showError(e);
    } finally {
      setLoading(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [page, categoryFilter, statusFilter, dateFrom, dateTo, search, paymentTypeFilter, paymentStatusFilter]);

  useEffect(() => {
    load();
  }, [load]);

  // Categories are independent of the list filters — load once (and after the
  // category manager closes, via reloadCategories).
  const reloadCategories = useCallback(async () => {
    try {
      setCategories(await expenseCategoriesApi.list());
    } catch (e) {
      console.error("Failed to load categories:", e);
    }
  }, []);
  useEffect(() => {
    reloadCategories();
  }, [reloadCategories]);

  const handleDelete = async (expense: Expense) => {
    if (!confirm(tx('Delete "{{title}}"? This cannot be undone.', { title: expense.title }))) return;
    try {
      await expensesApi.delete(expense.id);
      load();
    } catch (e: any) {
      showError(e);
    }
  };

  const handleReturn = async (expense: Expense) => {
    const reason = prompt(tx('Return "{{title}}" to its raiser for correction. Reason:', { title: expense.title }));
    if (!reason || !reason.trim()) return;
    try {
      await expenseFlowApi.returnForCorrection(expense.id, reason.trim());
      load();
    } catch (e: any) {
      showError(e);
    }
  };

  const handleResubmit = async (expense: Expense) => {
    try {
      await expenseFlowApi.submit(expense.id);
      load();
    } catch (e: any) {
      showError(e);
    }
  };

  const handleVoid = async (expense: Expense) => {
    const reason = prompt(
      `Void "${expense.title}"?\nThis reverses ALL underlying payments.\n\nReason:`,
    );
    if (!reason || !reason.trim()) return;
    try {
      await expensesApi.void(expense.id, { voidReason: reason.trim() });
      load();
    } catch (e: any) {
      showError(e);
    }
  };

  const totalPages = Math.ceil(total / limit);
  const activeFilters = [
    categoryFilter,
    statusFilter,
    dateFrom,
    dateTo,
    paymentTypeFilter,
    paymentStatusFilter,
  ].filter(Boolean).length;

  if (loading && expenses.length === 0) {
    return (
      <div className="min-h-screen bg-slate-50 flex items-center justify-center">
        <div className="text-center">
          <RefreshCw className="w-8 h-8 animate-spin text-[#3c8dbc] mx-auto mb-3" />
          <p className="text-sm text-slate-500">{tx('Loading expenses…')}</p>
        </div>
      </div>
    );
  }

  return (
    <div className="min-h-screen bg-[#f4f6f9]">
      <div className="px-1 py-1 space-y-1">
        {pageError && (
          <div className="flex items-start gap-2.5 p-3 bg-red-50 border border-red-200 rounded-xl text-red-700 text-sm">
            <AlertCircle className="w-4 h-4 mt-0.5 shrink-0" />
            <span className="flex-1">{pageError}</span>
            <button onClick={() => setPageError("")} aria-label={tx('Dismiss')}>
              <X className="w-4 h-4" />
            </button>
          </div>
        )}
        {/* Page Header */}
        <div className="flex items-start justify-between gap-4">
          <div>
            <h1 className="text-2xl font-bold text-slate-900 tracking-tight px-4">
              {tx('Expenses')}
            </h1>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={load}
              className="flex items-center gap-1.5 px-3 py-2 text-sm font-medium text-slate-600 bg-white border border-slate-200 rounded-xl hover:bg-slate-50 shadow-sm"
            >
              <RefreshCw
                className={`w-3.5 h-3.5 ${loading ? "animate-spin" : ""}`}
              />
              {tx('Refresh')}
            </button>
            <Link
              to="/expenses/categories"
              className="flex items-center gap-1.5 px-3 py-2 text-sm font-medium text-slate-600 bg-white border border-slate-200 rounded-xl hover:bg-slate-50 shadow-sm"
            >
              <Filter className="w-3.5 h-3.5" /> {tx('Categories')}
            </Link>
            {can.create && (
              <button
                onClick={() => setExpenseDialog({ open: true })}
                className="flex items-center gap-2 px-4 py-2 bg-[#3c8dbc] text-white text-sm font-semibold rounded-xl hover:bg-[#367fa9] shadow-md transition-colors"
              >
                <Plus className="w-4 h-4" /> {tx('New Expense')}
              </button>
            )}
          </div>
        </div>

        {/* Stats */}
        {stats && (
          <div className="grid grid-cols-2 lg:grid-cols-5 gap-3">
            <StatCard
              label={tx('Grand Total')}
              value={formatCurrency(stats.grandTotal)}
              icon={TrendingUp}
              color="blue"
            />
            <StatCard
              label={tx('Unpaid')}
              value={formatCurrency(stats.totalUnpaid)}
              sub={`${stats.totalUnpaidCount} expenses`}
              icon={Clock}
              color="amber"
            />
            <StatCard
              label={tx('Partial')}
              value={formatCurrency(stats.totalPartiallyPaid)}
              sub={`${stats.totalPartiallyPaidCount} partly paid`}
              icon={CheckCircle}
              color="slate"
            />
            <StatCard
              label={tx('Paid')}
              value={formatCurrency(stats.totalPaid)}
              sub={`${stats.totalPaidCount} settled`}
              icon={Receipt}
              color="emerald"
            />
            <StatCard
              label={tx('Total Count')}
              value={stats.count.toString()}
              icon={BarChart3}
              color="violet"
            />
          </div>
        )}

        {/* Search + Filters */}
        <div className="flex flex-wrap items-center gap-2">
          <div className="relative flex-1 min-w-[200px] max-w-sm">
            <Search className="w-4 h-4 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2 pointer-events-none" />
            <input
              type="text"
              placeholder={tx('Search title, code, supplier…')}
              className="w-full pl-9 pr-4 py-2.5 bg-white border border-slate-200 rounded-xl text-sm focus:outline-none focus:ring-2 focus:ring-[#3c8dbc]/20 focus:border-[#3c8dbc]"
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setPage(1);
              }}
            />
          </div>
          <button
            onClick={() => setShowFilters(!showFilters)}
            className={`flex items-center gap-2 px-4 py-2.5 text-sm font-medium rounded-xl transition-colors ${
              showFilters || activeFilters > 0
                ? "bg-[#3c8dbc] text-white shadow-md shadow-blue-200"
                : "bg-white border border-slate-200 text-slate-600 hover:bg-slate-50"
            }`}
          >
            <Filter className="w-4 h-4" />
            {tx('Filters')}
            {activeFilters > 0 && (
              <span className="ml-0.5 px-1.5 py-0.5 text-xs font-bold bg-white/20 rounded-full">
                {activeFilters}
              </span>
            )}
            <ChevronDown
              className={`w-3.5 h-3.5 transition-transform ${showFilters ? "rotate-180" : ""}`}
            />
          </button>
          {activeFilters > 0 && (
            <button
              onClick={() => {
                setCategoryFilter("");
                setStatusFilter("");
                setDateFrom("");
                setDateTo("");
                setPage(1);
                setPaymentTypeFilter("");
                setPaymentStatusFilter("");
              }}
              className="flex items-center gap-1 px-3 py-2.5 text-xs font-medium text-slate-500 hover:text-slate-700 rounded-xl border border-slate-200 bg-white"
            >
              <X className="w-3.5 h-3.5" /> {tx('Clear')}
            </button>
          )}
        </div>

        {showFilters && (
          <div className="grid grid-cols-2 sm:grid-cols-5 gap-3 p-2 bg-white rounded-xl border border-slate-200 shadow-sm">
            {[
              {
                label: tx('Category'),
                value: categoryFilter,
                onChange: (v: string) => {
                  setCategoryFilter(v);
                  setPage(1);
                },
                options: categories.map((c) => ({
                  value: c.id,
                  label: `${c.icon ? `${c.icon} ` : ""}${c.name}`,
                })),
                placeholder: tx('All Categories'),
              },
              {
                label: tx('Status'),
                value: statusFilter,
                onChange: (v: string) => {
                  setStatusFilter(v);
                  setPage(1);
                },
                options: Object.entries(STATUS_CONFIG).map(([k, v]) => ({
                  value: k,
                  label: v.label,
                })),
                placeholder: tx('All Status'),
              },
              {
                label: tx('Payment Type'),
                value: paymentTypeFilter,
                onChange: (v: string) => {
                  setPaymentTypeFilter(v);
                  setPage(1);
                },
                options: [
                  { value: "CASH", label: tx('💵 Cash') },
                  { value: "CREDIT", label: tx('💳 Credit') },
                ],
                placeholder: tx('All Types'),
              },
              {
                label: tx('Payment Status'),
                value: paymentStatusFilter,
                onChange: (v: string) => {
                  setPaymentStatusFilter(v);
                  setPage(1);
                },
                options: [
                  { value: "UNPAID", label: tx('Unpaid') },
                  { value: "PARTIALLY_PAID", label: tx('Partly paid') },
                  { value: "PAID", label: tx('Paid') },
                ],
                placeholder: tx('Any payment status'),
              },
            ].map(({ label, value, onChange, options, placeholder }) => (
              <div key={label}>
                <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                  {label}
                </label>
                <div className="relative">
                  <select
                    value={value}
                    onChange={(e) => onChange(e.target.value)}
                    className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm appearance-none"
                  >
                    <option value="">{placeholder}</option>
                    {options.map((o) => (
                      <option key={o.value} value={o.value}>
                        {o.label}
                      </option>
                    ))}
                  </select>
                  <ChevronDown className="w-4 h-4 text-slate-400 absolute right-3 top-1/2 -translate-y-1/2 pointer-events-none" />
                </div>
              </div>
            ))}
            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('From Date')}
              </label>
              <input
                type="date"
                value={dateFrom}
                onChange={(e) => {
                  setDateFrom(e.target.value);
                  setPage(1);
                }}
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              />
            </div>
            <div>
              <label className="block text-xs font-bold uppercase text-gray-500 mb-1">
                {tx('To Date')}
              </label>
              <input
                type="date"
                value={dateTo}
                onChange={(e) => {
                  setDateTo(e.target.value);
                  setPage(1);
                }}
                className="w-full px-3 py-2 rounded-none border border-gray-300 focus:border-[#3c8dbc] bg-white text-sm"
              />
            </div>
          </div>
        )}

        {/* Table */}
        <div className="bg-white rounded-2xl border border-slate-200 overflow-hidden shadow-sm">
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead>
                <tr className="bg-slate-50 border-b border-slate-200">
                  {[
                    "Code",
                    "Title / Supplier",
                    "Category",
                    "Amount",
                    "Date",
                    "Type",
                    "Status",
                    "Payment",
                    "Actions",
                  ].map((h) => (
                    <th
                      key={h}
                      className={`px-4 py-3 text-xs font-semibold text-slate-500 uppercase tracking-wider ${h === "Amount" ? "text-right" : h === "Actions" ? "text-center" : "text-left"}`}
                    >
                      {h}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-100">
                {expenses.length === 0 ? (
                  <tr>
                    <td
                      colSpan={9}
                      className="px-4 py-12 text-center text-slate-400"
                    >
                      <Package className="w-8 h-8 mx-auto mb-2 opacity-40" />
                      <p className="text-sm font-medium">{tx('No expenses found')}</p>
                      <p className="text-xs mt-0.5">
                        {tx('Try adjusting your filters or create a new expense')}
                      </p>
                    </td>
                  </tr>
                ) : (
                  expenses.map((exp) => {
                    const supplier = (exp as any).supplier;
                    return (
                      <tr
                        key={exp.id}
                        className="hover:bg-slate-50/60 transition-colors"
                      >
                        <td className="px-4 py-3 font-mono text-xs text-slate-400 whitespace-nowrap">
                          {exp.expenseCode}
                        </td>
                        <td className="px-4 py-3">
                          <p className="font-medium text-slate-800">
                            {exp.title}
                          </p>
                          {supplier ? (
                            <p className="text-xs text-slate-400 mt-0.5 flex items-center gap-1">
                              <Building2 className="w-3 h-3" />
                              {supplier.name}
                            </p>
                          ) : (
                            exp.description && (
                              <p className="text-xs text-slate-400 truncate max-w-[200px]">
                                {exp.description}
                              </p>
                            )
                          )}
                        </td>
                        <td className="px-4 py-3">
                          <span className="text-xs font-medium text-slate-600">
                            {categoryDisplay(exp)}
                          </span>
                        </td>
                        <td className="px-4 py-3 text-right">
                          <span className="font-bold text-slate-800 whitespace-nowrap">
                            {formatCurrency(exp.amount)}
                          </span>
                        </td>
                        <td className="px-4 py-3 text-xs text-slate-500 whitespace-nowrap">
                          {fmtDate(exp.expenseDate)}
                        </td>
                        <td className="px-4 py-3">
                          <PaymentTypeBadge type={(exp as any).paymentType} />
                        </td>
                        <td className="px-4 py-3">
                          <StatusBadge status={exp.status} />
                        </td>
                        <td className="px-4 py-3">
                          {(() => {
                            const ps =
                              (exp as any).paymentStatus ?? "UNPAID";
                            const pc =
                              PAYMENT_STATUS_CONFIG[ps] ??
                              PAYMENT_STATUS_CONFIG.UNPAID;
                            return (
                              <span
                                className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full text-xs font-semibold border ${pc.bg} ${pc.text} ${pc.border}`}
                              >
                                <span
                                  className={`w-1.5 h-1.5 rounded-full ${pc.dot}`}
                                />
                                {pc.label}
                              </span>
                            );
                          })()}
                        </td>
                        <td className="px-4 py-3">
                          <div className="flex items-center justify-center gap-1">
                            <button
                              onClick={() => setDetailDialog(exp)}
                              className="p-1.5 text-slate-400 hover:text-[#3c8dbc] hover:bg-blue-50 rounded-lg transition-colors"
                              title={tx('View Details')}
                            >
                              <Eye className="w-4 h-4" />
                            </button>
                            {/* EXP-R4: a claim line is acted on through its claim */}
                            {(exp as any).claimId && (
                              <span className="px-2 py-0.5 text-[10px] font-semibold uppercase text-slate-500 bg-slate-100 rounded">
                                {tx('Claim line')}
                              </span>
                            )}
                            {can.update && !(exp as any).claimId &&
                              (exp.status === "DRAFT" ||
                              exp.status === "APPROVED" ||
                              exp.status === "RETURNED") &&
                              ((exp as any).paymentStatus ?? "UNPAID") ===
                                "UNPAID" && (
                                <button
                                  onClick={() =>
                                    setExpenseDialog({
                                      open: true,
                                      expense: exp,
                                    })
                                  }
                                  className="p-1.5 text-slate-400 hover:text-indigo-600 hover:bg-indigo-50 rounded-lg transition-colors"
                                  title={tx('Edit')}
                                >
                                  <Edit3 className="w-4 h-4" />
                                </button>
                              )}
                            {can.approve && !(exp as any).claimId && exp.status === "DRAFT" && (
                              <>
                                <button
                                  onClick={() =>
                                    setApproveDialog({
                                      open: true,
                                      expense: exp,
                                    })
                                  }
                                  className="p-1.5 text-emerald-500 hover:text-emerald-700 hover:bg-emerald-50 rounded-lg transition-colors"
                                  title={tx('Approve')}
                                >
                                  <CheckCircle className="w-4 h-4" />
                                </button>
                                <button
                                  onClick={() =>
                                    setRejectDialog({
                                      open: true,
                                      expense: exp,
                                    })
                                  }
                                  className="p-1.5 text-red-400 hover:text-red-600 hover:bg-red-50 rounded-lg transition-colors"
                                  title={tx('Reject')}
                                >
                                  <XCircle className="w-4 h-4" />
                                </button>
                                <button
                                  onClick={() => handleReturn(exp)}
                                  className="p-1.5 text-amber-500 hover:text-amber-700 hover:bg-amber-50 rounded-lg transition-colors"
                                  title={tx('Return for correction')}
                                >
                                  <RotateCcw className="w-4 h-4" />
                                </button>
                              </>
                            )}
                            {can.create && !(exp as any).claimId && exp.status === "RETURNED" && (
                              <button
                                onClick={() => handleResubmit(exp)}
                                className="flex items-center gap-1 px-2.5 py-1.5 bg-amber-500 text-white text-xs font-semibold rounded-lg hover:bg-amber-600 transition-colors"
                                title={(exp as any).approvalNotes || tx('Resubmit')}
                              >
                                {tx('Resubmit')}
                              </button>
                            )}
                            {can.pay && !(exp as any).claimId &&
                              (exp.status === "APPROVED" ||
                              exp.status === "POSTED") &&
                              ((exp as any).paymentStatus ?? "UNPAID") !==
                                "PAID" && (
                                <button
                                  onClick={() =>
                                    setPayDialog({ open: true, expense: exp })
                                  }
                                  className="flex items-center gap-1 px-2.5 py-1.5 bg-emerald-600 text-white text-xs font-semibold rounded-lg hover:bg-emerald-700 transition-colors"
                                >
                                  <Banknote className="w-3.5 h-3.5" />{" "}
                                  {((exp as any).paymentStatus ?? "UNPAID") ===
                                  "PARTIALLY_PAID"
                                    ? tx('Pay Bal.')
                                    : tx('Pay')}
                                </button>
                              )}
                            {can.cancel && !(exp as any).claimId &&
                              exp.status !== "VOID" &&
                              exp.status !== "CANCELLED" && (
                                <button
                                  onClick={() => handleVoid(exp)}
                                  className="p-1.5 text-rose-400 hover:text-rose-600 hover:bg-rose-50 rounded-lg transition-colors"
                                  title={tx('Void (reverse payments)')}
                                >
                                  <Ban className="w-4 h-4" />
                                </button>
                              )}
                            {can.cancel && !(exp as any).claimId &&
                              (exp.status === "DRAFT" ||
                              exp.status === "APPROVED" ||
                              exp.status === "RETURNED" ||
                              exp.status === "REJECTED" ||
                              exp.status === "CANCELLED" ||
                              exp.status === "VOID") &&
                              (((exp as any).paymentStatus ?? "UNPAID") ===
                                "UNPAID" ||
                                exp.status === "VOID") && (
                                <button
                                  onClick={() => handleDelete(exp)}
                                  className="p-1.5 text-red-400 hover:text-red-600 hover:bg-red-50 rounded-lg transition-colors"
                                  title={tx('Delete')}
                                >
                                  <Trash2 className="w-4 h-4" />
                                </button>
                              )}
                          </div>
                        </td>
                      </tr>
                    );
                  })
                )}
              </tbody>
            </table>
          </div>

          {/* Pagination */}
          {totalPages > 1 && (
            <div className="flex items-center justify-between px-5 py-3 border-t border-slate-200 bg-slate-50/50">
              <p className="text-xs text-slate-500">
                {tx('Showing')} {Math.min((page - 1) * limit + 1, total)}–
                {Math.min(page * limit, total)} {tx('of')} {total}
              </p>
              <div className="flex items-center gap-2">
                <button
                  onClick={() => setPage((p) => Math.max(1, p - 1))}
                  disabled={page === 1}
                  className="p-1.5 rounded-lg border border-slate-200 bg-white text-slate-500 disabled:opacity-40 hover:bg-slate-50"
                >
                  <ChevronLeft className="w-4 h-4" />
                </button>
                <span className="text-xs font-medium text-slate-600 px-2">
                  {tx('Page')} {page} {tx('of')} {totalPages}
                </span>
                <button
                  onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
                  disabled={page === totalPages}
                  className="p-1.5 rounded-lg border border-slate-200 bg-white text-slate-500 disabled:opacity-40 hover:bg-slate-50"
                >
                  <ChevronRight className="w-4 h-4" />
                </button>
              </div>
            </div>
          )}
        </div>
      </div>

      {/* Dialogs */}
      {expenseDialog.open && (
        <ExpenseFormDialog
          expense={expenseDialog.expense}
          users={users}
          suppliers={suppliers}
          accounts={accounts}
          categories={categories.filter(
            (c) => c.isActive || c.id === expenseDialog.expense?.categoryId,
          )}
          onClose={() => setExpenseDialog({ open: false })}
          onSaved={() => {
            setExpenseDialog({ open: false });
            load();
          }}
        />
      )}
      {payDialog.open && payDialog.expense && (
        <PayExpenseDialog
          expense={payDialog.expense}
          accounts={accounts}
          users={users}
          onClose={() => setPayDialog({ open: false })}
          onSaved={() => {
            setPayDialog({ open: false });
            load();
          }}
        />
      )}
      {approveDialog.open && approveDialog.expense && (
        <ApproveDialog
          expense={approveDialog.expense}
          users={users}
          onClose={() => setApproveDialog({ open: false })}
          onSaved={() => {
            setApproveDialog({ open: false });
            load();
          }}
        />
      )}
      {rejectDialog.open && rejectDialog.expense && (
        <RejectDialog
          expense={rejectDialog.expense}
          onClose={() => setRejectDialog({ open: false })}
          onSaved={() => {
            setRejectDialog({ open: false });
            load();
          }}
        />
      )}
      {detailDialog && (
        <ExpenseDetailDialog
          expense={detailDialog}
          onClose={() => setDetailDialog(null)}
        />
      )}
    </div>
  );
}
