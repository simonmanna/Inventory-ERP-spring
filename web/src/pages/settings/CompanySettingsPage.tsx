import { useEffect, useState } from 'react';
import { useQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { Save, Loader2, Landmark, BookOpen, ArrowLeftRight, Coins, Boxes, UserPlus, KeyRound, Mail, Building2, Users, ReceiptText, Settings as SettingsIcon, ShieldCheck, ShoppingCart, Percent, DollarSign, FileText } from 'lucide-react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Skeleton } from '@/components/ui/skeleton';
import { Badge } from '@/components/ui/badge';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter } from '@/components/ui/dialog';
import {
  Select, SelectContent, SelectItem, SelectTrigger, SelectValue,
} from '@/components/ui/select';
import { Tabs, TabsList, TabsTrigger, TabsContent } from '@/components/ui/tabs';
import { OwnPasswordDialog } from '@/components/change-password-dialog';
import { api } from '@/lib/api';
import { quotedRate } from '@/features/pos/till-currency';
import { usePosSettings } from '@/features/pos/api';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';
import { SystemConfigSection, GroupCard } from './system-config';
import TaxesPage from '@/pages/accounting/taxes';
import { CurrencyPage } from '@/pages/accounting/currency';
import { TimeZoneSelect } from '@/components/settings/TimeZoneSelect';
import { tx } from '@/lib/i18n/tx';

// ── Types ────────────────────────────────────────────────────────────────────

interface ReferenceItem {
  id: string;
  code: string;
  name: string;
  accountType?: string;
}

interface TaxItem {
  id: string;
  name: string;
  code: string;
  rate: number;
}

interface CurrencyItem {
  code: string;
  name: string;
  symbol: string;
}

interface CompanySettingsData {
  incomeAccountId: string | null;
  expenseAccountId: string | null;
  defaultSalesTaxId: string | null;
  exchangeDifferenceJournalId: string | null;
  defaultSalesJournalId: string | null;
  exchangeGainAccountId: string | null;
  exchangeLossAccountId: string | null;
  productIncomeAccountId: string | null;
  productExpenseAccountId: string | null;
  allCurrencyCodes: string[];
  costingMethod: string | null;
  baseCurrencyCode: string | null;
  fiscalYearStartMonth: number | null;
  /** The second currency of the total on receipts; absent on an older API. */
  receiptCurrencyCode?: string | null;
  _references: {
    accounts: ReferenceItem[];
    journals: ReferenceItem[];
    taxes: TaxItem[];
    currencies: CurrencyItem[];
  };
}

interface OrgDetails {
  id: string;
  code: string;
  name: string;
  timezone: string;
  currencyCode: string;
}

interface OrgUser {
  id: string;
  email: string;
  firstName: string;
  lastName: string | null;
  isActive: boolean;
  roles: { id: string; name: string }[];
}

interface InventoryDefaults {
  costingMethod: string | null;
  pickingStrategy: string | null;
  batchTracking: boolean;
  expiryTracking: boolean;
  serialTracking: boolean;
}

// ── Constants ────────────────────────────────────────────────────────────────

const COSTING_METHODS = [
  { value: 'AVCO', label: tx('Average Cost (AVCO)') },
  { value: 'FIFO', label: tx('First-In, First-Out (FIFO)') },
  { value: 'STANDARD', label: tx('Standard Cost') },
  { value: 'SPECIFIC', label: tx('Specific Identification') },
] as const;

const PICKING_STRATEGIES = [
  { value: 'FEFO', label: tx('FEFO — nearest expiry first') },
  { value: 'FIFO', label: tx('FIFO — oldest receipt first') },
  { value: 'MANUAL', label: tx('Manual batch selection') },
  { value: 'SERIAL', label: tx('Serial selection') },
] as const;

const FISCAL_MONTHS = [
  { value: 1, label: tx('January') },
  { value: 2, label: tx('February') },
  { value: 3, label: tx('March') },
  { value: 4, label: tx('April') },
  { value: 5, label: tx('May') },
  { value: 6, label: tx('June') },
  { value: 7, label: tx('July') },
  { value: 8, label: tx('August') },
  { value: 9, label: tx('September') },
  { value: 10, label: tx('October') },
  { value: 11, label: tx('November') },
  { value: 12, label: tx('December') },
] as const;

// ── Reusable field wrappers ──────────────────────────────────────────────────

function AccountField({ label, description, value, accounts, onChange }: {
  label: string;
  description: string;
  value: string | null;
  accounts: ReferenceItem[];
  onChange: (v: string) => void;
}) {
  return (
    <div className="space-y-1.5">
      <label className="text-sm font-medium">{label}</label>
      <p className="text-xs text-muted-foreground">{description}</p>
      <Select value={value ?? ''} onValueChange={onChange}>
        <SelectTrigger><SelectValue placeholder={tx('Select account...')} /></SelectTrigger>
        <SelectContent>
          <SelectItem value="">{tx('— None —')}</SelectItem>
          {accounts.map((a) => (
            <SelectItem key={a.id} value={a.id}>{a.code} — {a.name}</SelectItem>
          ))}
        </SelectContent>
      </Select>
    </div>
  );
}

function JournalField({ label, description, value, journals, onChange }: {
  label: string;
  description: string;
  value: string | null;
  journals: ReferenceItem[];
  onChange: (v: string) => void;
}) {
  return (
    <div className="space-y-1.5">
      <label className="text-sm font-medium">{label}</label>
      <p className="text-xs text-muted-foreground">{description}</p>
      <Select value={value ?? ''} onValueChange={onChange}>
        <SelectTrigger><SelectValue placeholder={tx('Select journal...')} /></SelectTrigger>
        <SelectContent>
          <SelectItem value="">{tx('— None —')}</SelectItem>
          {journals.map((j) => (
            <SelectItem key={j.id} value={j.id}>{j.code} — {j.name}</SelectItem>
          ))}
        </SelectContent>
      </Select>
    </div>
  );
}

// ── Document configuration (DMS registry) ────────────────────────────────────

interface DocType {
  id: string;
  code: string;
  name: string;
  description: string | null;
  category: string;
  isSystem: boolean;
  isActive: boolean;
  numberingKey: string | null;
  numberingPrefix: string | null;
  numberingPadding: number;
  editPolicy: string;
  isFinancial: boolean;
  isInventoryRelevant: boolean;
  requiresPosting: boolean;
  postingPolicy: unknown;
  cancellationPolicy: unknown;
}

function DocFlag({ on, label }: { on: boolean; label: string }) {
  return (
    <span className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${on ? 'bg-primary/10 text-primary' : 'bg-muted text-muted-foreground'}`}>
      {label}
    </span>
  );
}

function DocumentConfigSection() {
  const qc = useQueryClient();
  const { data, isLoading } = useQuery<DocType[]>({
    queryKey: ['document-types'],
    queryFn: async () => (await api.get<DocType[]>('/documents/types')).data,
  });

  const toggle = useMutation({
    mutationFn: async ({ code, isActive }: { code: string; isActive: boolean }) =>
      (await api.patch(`/documents/types/${code}`, { isActive })).data,
    onSuccess: () => {
      notify.success(tx('Document type updated'));
      qc.invalidateQueries({ queryKey: ['document-types'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const types = data ?? [];

  return (
    <Card>
      <CardHeader>
        <div className="flex items-center gap-2">
          <FileText className="h-4 w-4 text-muted-foreground" />
          <div>
            <CardTitle>{tx('Document Types & Numbering')}</CardTitle>
            <CardDescription>
              {tx('Document types registered for this organization, their number sequences, and how they behave. Toggle a type to enable/disable it org-wide.')}
            </CardDescription>
          </div>
        </div>
      </CardHeader>
      <CardContent>
        {isLoading ? (
          <Skeleton className="h-40 w-full" />
        ) : types.length === 0 ? (
          <p className="py-6 text-sm text-muted-foreground">{tx('No document types configured.')}</p>
        ) : (
          <div className="divide-y">
            {types.map((t) => (
              <div key={t.id} className="flex flex-col gap-2 py-3 sm:flex-row sm:items-center sm:justify-between">
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-sm font-medium">{t.name}</span>
                    <Badge variant="outline" className="text-[10px] font-mono">{t.code}</Badge>
                    <Badge variant={t.isSystem ? 'secondary' : 'outline'} className="text-[10px]">{t.isSystem ? 'system' : 'custom'}</Badge>
                  </div>
                  <p className="text-xs text-muted-foreground">{t.description ?? '—'}</p>
                  <div className="mt-1 flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground">
                    <span>{tx('Category:')} <span className="font-medium text-foreground">{t.category}</span></span>
                    <span className="text-muted-foreground/50">·</span>
                    <span>{tx('Sequence:')} <span className="font-mono">{t.numberingPrefix ?? ''}{'{'}1→{t.numberingPadding}{'}'}</span></span>
                    <span className="text-muted-foreground/50">·</span>
                    <span>{tx('Edit:')} <span className="font-medium">{t.editPolicy}</span></span>
                  </div>
                  <div className="mt-1.5 flex flex-wrap gap-1">
                    <DocFlag on={t.isFinancial} label={tx('Financial')} />
                    <DocFlag on={t.isInventoryRelevant} label={tx('Inventory')} />
                    <DocFlag on={t.requiresPosting} label={tx('Requires Posting')} />
                    <DocFlag on={!!t.postingPolicy} label={tx('Has Posting Policy')} />
                    <DocFlag on={!!t.cancellationPolicy} label={tx('Cancellable')} />
                  </div>
                </div>
                <div className="shrink-0">
                  <label className="flex items-center gap-2 text-sm cursor-pointer">
                    <input
                      type="checkbox"
                      className="rounded"
                      checked={t.isActive}
                      onChange={(e) => toggle.mutate({ code: t.code, isActive: e.target.checked })}
                      disabled={toggle.isPending}
                    />
                    {t.isActive ? tx('Enabled') : tx('Disabled')}
                  </label>
                </div>
              </div>
            ))}
          </div>
        )}
      </CardContent>
    </Card>
  );
}

// ── Branch management (core/branch) ──────────────────────────────────────────

interface Branch {
  id: string;
  code: string;
  name: string;
  timezone: string | null;
  isActive: boolean;
}

function BranchConfigSection() {
  const qc = useQueryClient();
  const auth = useAuthStore();
  const canCreate = auth.hasPermission('branch:create');
  const canUpdate = auth.hasPermission('branch:update');
  const canDelete = auth.hasPermission('branch:delete');

  const { data, isLoading } = useQuery<{ data: Branch[]; meta: { total: number } }>({
    queryKey: ['branches'],
    queryFn: async () => (await api.get('/branches', { params: { pageSize: 200 } })).data,
  });

  const createBranch = useMutation({
    mutationFn: async (body: { code: string; name: string; timezone?: string }) =>
      (await api.post('/branches', body)).data,
    onSuccess: () => { notify.success(tx('Branch created')); qc.invalidateQueries({ queryKey: ['branches'] }); },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });
  const updateBranch = useMutation({
    mutationFn: async ({ id, ...body }: { id: string; name?: string; timezone?: string; isActive?: boolean }) =>
      (await api.patch(`/branches/${id}`, body)).data,
    onSuccess: () => { notify.success(tx('Branch updated')); qc.invalidateQueries({ queryKey: ['branches'] }); },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });
  const deleteBranch = useMutation({
    mutationFn: async (id: string) => (await api.delete(`/branches/${id}`)).data,
    onSuccess: () => { notify.success(tx('Branch deleted')); qc.invalidateQueries({ queryKey: ['branches'] }); },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const [dialogOpen, setDialogOpen] = useState(false);
  const [editing, setEditing] = useState<Branch | null>(null);
  const [form, setForm] = useState({ code: '', name: '', timezone: '' });

  useEffect(() => {
    if (!dialogOpen) return;
    setForm(editing ? { code: editing.code, name: editing.name, timezone: editing.timezone ?? '' } : { code: '', name: '', timezone: '' });
  }, [dialogOpen, editing]);

  const save = async () => {
    if (!form.code.trim() || !form.name.trim()) { notify.error(tx('Code and name are required')); return; }
    if (editing) {
      await updateBranch.mutateAsync({ id: editing.id, name: form.name.trim(), timezone: form.timezone.trim() || undefined });
    } else {
      await createBranch.mutateAsync({ code: form.code.trim(), name: form.name.trim(), timezone: form.timezone.trim() || undefined });
    }
    setDialogOpen(false);
  };

  const branches = data?.data ?? [];

  return (
    <Card>
      <CardHeader>
        <div className="flex items-center justify-between">
          <div className="flex items-center gap-2">
            <Building2 className="h-4 w-4 text-muted-foreground" />
            <div>
              <CardTitle>{tx('Branches')}</CardTitle>
              <CardDescription>{tx('Manage the company\'s locations. Each branch can scope documents, stock, and cash sessions.')}</CardDescription>
            </div>
          </div>
          {canCreate && (
            <Button size="sm" onClick={() => { setEditing(null); setDialogOpen(true); }}>
              <UserPlus className="mr-2 h-3 w-3" /> {tx('Add Branch')}
            </Button>
          )}
        </div>
      </CardHeader>
      <CardContent>
        {isLoading ? (
          <Skeleton className="h-32 w-full" />
        ) : branches.length === 0 ? (
          <p className="py-6 text-sm text-muted-foreground">{tx('No branches yet. Add one to start separating locations.')}</p>
        ) : (
          <div className="divide-y">
            {branches.map((b) => (
              <div key={b.id} className="flex items-center justify-between py-3">
                <div>
                  <div className="flex items-center gap-2">
                    <span className="text-sm font-medium">{b.name}</span>
                    <Badge variant="outline" className="text-[10px] font-mono">{b.code}</Badge>
                    {b.isActive ? (
                      <Badge className="bg-green-100 text-green-700 hover:bg-green-100">{tx('Active')}</Badge>
                    ) : (
                      <Badge variant="secondary">{tx('Inactive')}</Badge>
                    )}
                  </div>
                  <p className="text-xs text-muted-foreground">{b.timezone || tx('No timezone set')}</p>
                </div>
                <div className="flex items-center gap-2">
                  {canUpdate && (
                    <>
                      <Button size="sm" variant="ghost" onClick={() => { setEditing(b); setDialogOpen(true); }}>{tx('Edit')}</Button>
                      <label className="flex items-center gap-2 text-sm cursor-pointer">
                        <input
                          type="checkbox"
                          className="rounded"
                          checked={b.isActive}
                          onChange={(e) => updateBranch.mutate({ id: b.id, isActive: e.target.checked })}
                          disabled={updateBranch.isPending}
                        />
                        {b.isActive ? tx('On') : tx('Off')}
                      </label>
                    </>
                  )}
                  {canDelete && (
                    <Button size="sm" variant="ghost" className="text-destructive" onClick={() => deleteBranch.mutate(b.id)}>{tx('Delete')}</Button>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      </CardContent>

      <Dialog open={dialogOpen} onOpenChange={setDialogOpen}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{editing ? tx('Edit Branch') : tx('Add Branch')}</DialogTitle>
          </DialogHeader>
          <div className="space-y-3 py-2">
            <div className="grid grid-cols-2 gap-3">
              <div className="space-y-1.5">
                <Label htmlFor="bcode">{tx('Code')}</Label>
                <Input id="bcode" value={form.code} disabled={!!editing} onChange={(e) => setForm({ ...form, code: e.target.value })} placeholder={tx('e.g. HQ')} />
              </div>
              <div className="space-y-1.5">
                <Label htmlFor="bname">{tx('Name')}</Label>
                <Input id="bname" value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder={tx('e.g. Head Office')} />
              </div>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="btz">{tx('Timezone')}</Label>
              <TimeZoneSelect id="btz" value={form.timezone} onValueChange={(timezone) => setForm({ ...form, timezone })} />
            </div>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setDialogOpen(false)}>{tx('Cancel')}</Button>
            <Button onClick={save} disabled={createBranch.isPending || updateBranch.isPending}>
              {editing ? tx('Save') : tx('Create')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </Card>
  );
}

// ── Page ─────────────────────────────────────────────────────────────────────

export function CompanySettingsPage() {
  const qc = useQueryClient();
  const auth = useAuthStore();

  // -- Accounting settings state --
  const [incomeAccountId, setIncomeAccountId] = useState('');
  const [expenseAccountId, setExpenseAccountId] = useState('');
  const [costingMethod, setCostingMethod] = useState('');
  const [baseCurrencyCode, setBaseCurrencyCode] = useState('');
  const [defaultSalesTaxId, setDefaultSalesTaxId] = useState('');
  const [allCurrencyCodes, setAllCurrencyCodes] = useState<string[]>([]);
  const [exchangeDifferenceJournalId, setExchangeDifferenceJournalId] = useState('');
  const [defaultSalesJournalId, setDefaultSalesJournalId] = useState('');
  const [exchangeGainAccountId, setExchangeGainAccountId] = useState('');
  const [exchangeLossAccountId, setExchangeLossAccountId] = useState('');
  const [productIncomeAccountId, setProductIncomeAccountId] = useState('');
  const [productExpenseAccountId, setProductExpenseAccountId] = useState('');
  const [fiscalYearStartMonth, setFiscalYearStartMonth] = useState<number>(1);

  const [receiptCurrencyCode, setReceiptCurrencyCode] = useState('');

  // -- Org / users / inventory state --
  const [timezone, setTimezone] = useState('');
  const [inviteOpen, setInviteOpen] = useState(false);
  const [inviteEmail, setInviteEmail] = useState('');
  const [inviteFirst, setInviteFirst] = useState('');
  const [inviteLast, setInviteLast] = useState('');
  const [passwordOpen, setPasswordOpen] = useState(false);

  const [invCosting, setInvCosting] = useState('');
  const [invPicking, setInvPicking] = useState('FEFO');
  const [invBatch, setInvBatch] = useState(false);
  const [invExpiry, setInvExpiry] = useState(false);
  const [invSerial, setInvSerial] = useState(false);

  // -- Data queries --
  const companyQ = useQuery<CompanySettingsData>({
    queryKey: ['settings-company'],
    queryFn: async () => (await api.get<CompanySettingsData>('/settings/company')).data,
  });

  const org = useQuery<OrgDetails>({
    queryKey: ['organization-me'],
    queryFn: async () => (await api.get<OrgDetails>('/organizations/me')).data,
  });

  const users = useQuery<OrgUser[]>({
    queryKey: ['organization-users'],
    queryFn: async () => (await api.get<OrgUser[]>('/organizations/users')).data,
  });

  const invDefaults = useQuery<InventoryDefaults>({
    queryKey: ['inventory-defaults'],
    queryFn: async () => (await api.get<InventoryDefaults>('/settings/inventory-defaults')).data,
  });

  // The rate the receipts use now, as the tills read it.
  const posSettings = usePosSettings();
  const equivalent = posSettings.data?.receipt?.equivalent;
  // Per 1 unit of the stronger currency, as on the page Exchange Rates: "1 USD = SSP 7,600".
  const receiptRate = equivalent ? quotedRate(equivalent.rate, equivalent.currency, baseCurrencyCode) : null;
  const savedReceiptCurrency = companyQ.data?.receiptCurrencyCode;

  // -- Init form state from query data --
  useEffect(() => {
    const d = companyQ.data;
    if (d) {
      setIncomeAccountId(d.incomeAccountId ?? '');
      setExpenseAccountId(d.expenseAccountId ?? '');
      setCostingMethod(d.costingMethod ?? '');
      setBaseCurrencyCode(d.baseCurrencyCode ?? '');
      setDefaultSalesTaxId(d.defaultSalesTaxId ?? '');
      setAllCurrencyCodes(d.allCurrencyCodes ?? []);
      setExchangeDifferenceJournalId(d.exchangeDifferenceJournalId ?? '');
      setDefaultSalesJournalId(d.defaultSalesJournalId ?? '');
      setExchangeGainAccountId(d.exchangeGainAccountId ?? '');
      setExchangeLossAccountId(d.exchangeLossAccountId ?? '');
      setProductIncomeAccountId(d.productIncomeAccountId ?? '');
      setProductExpenseAccountId(d.productExpenseAccountId ?? '');
      setFiscalYearStartMonth(d.fiscalYearStartMonth ?? 1);
      setReceiptCurrencyCode(d.receiptCurrencyCode ?? '');
    }
  }, [companyQ.data]);

  useEffect(() => {
    if (org.data) setTimezone(org.data.timezone);
  }, [org.data]);

  useEffect(() => {
    const d = invDefaults.data;
    if (d) {
      setInvCosting(d.costingMethod ?? '');
      setInvPicking(d.pickingStrategy ?? 'FEFO');
      setInvBatch(!!d.batchTracking);
      setInvExpiry(!!d.expiryTracking);
      setInvSerial(!!d.serialTracking);
    }
  }, [invDefaults.data]);

  // -- Mutations --
  const saveAccounting = useMutation({
    mutationFn: async () => (await api.put('/settings/company', {
      incomeAccountId: incomeAccountId || undefined,
      expenseAccountId: expenseAccountId || undefined,
      costingMethod: costingMethod || undefined,
      baseCurrencyCode: baseCurrencyCode || undefined,
      defaultSalesTaxId: defaultSalesTaxId || undefined,
      allCurrencyCodes,
      exchangeDifferenceJournalId: exchangeDifferenceJournalId || undefined,
      defaultSalesJournalId: defaultSalesJournalId || undefined,
      exchangeGainAccountId: exchangeGainAccountId || undefined,
      exchangeLossAccountId: exchangeLossAccountId || undefined,
      productIncomeAccountId: productIncomeAccountId || undefined,
      productExpenseAccountId: productExpenseAccountId || undefined,
      fiscalYearStartMonth,
      // '' switches it off; a second currency that became the base currency is none any more
      receiptCurrencyCode: receiptCurrencyCode === baseCurrencyCode ? '' : receiptCurrencyCode,
    })).data,
    onSuccess: (data: CompanySettingsData) => {
      notify.success(tx('Accounting settings saved'));
      const o = auth.organization;
      if (data.baseCurrencyCode && o) auth.setOrganization({ ...o, currencyCode: data.baseCurrencyCode });
      qc.invalidateQueries({ queryKey: ['settings-company'] });
      qc.invalidateQueries({ queryKey: ['pos-settings'] });
      // The currency lists of the other screens follow "Enabled Currencies".
      qc.invalidateQueries({ queryKey: ['currencies'] });
      qc.invalidateQueries({ queryKey: ['header-options', 'currencies'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const updateOrg = useMutation({
    mutationFn: async () => (await api.patch('/organizations/me/settings', { timezone })).data,
    onSuccess: (data: OrgDetails) => {
      notify.success(tx('Organization updated'));
      const o = auth.organization;
      if (o) auth.setOrganization({ ...o, timezone: data.timezone });
      qc.invalidateQueries({ queryKey: ['organization-me'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const saveInvDefaults = useMutation({
    mutationFn: async () => {
      const payload: Record<string, unknown> = { batchTracking: invBatch, expiryTracking: invExpiry, serialTracking: invSerial };
      if (invCosting) payload.costingMethod = invCosting;
      if (invPicking) payload.pickingStrategy = invPicking;
      return (await api.put('/settings/inventory-defaults', payload)).data;
    },
    onSuccess: () => {
      notify.success(tx('Inventory defaults saved'));
      qc.invalidateQueries({ queryKey: ['inventory-defaults'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const invite = useMutation({
    mutationFn: async () => (await api.post('/organizations/users/invite', {
      email: inviteEmail, firstName: inviteFirst, lastName: inviteLast || undefined,
    })).data,
    onSuccess: (data: any) => {
      notify.success(tx('Invited'), tx('Token: {{v1}}…', { v1: data.inviteToken?.slice(0, 12) }));
      setInviteOpen(false);
      setInviteEmail('');
      setInviteFirst('');
      setInviteLast('');
      qc.invalidateQueries({ queryKey: ['organization-users'] });
    },
    onError: (e: any) => notify.error(e?.response?.data?.message ?? tx('Failed')),
  });

  const deactivate = useMutation({
    mutationFn: async (id: string) => await api.patch(`/organizations/users/${id}/deactivate`),
    onSuccess: () => { notify.success(tx('Deactivated')); qc.invalidateQueries({ queryKey: ['organization-users'] }); },
  });

  // -- Derived --
  const accounts = companyQ.data?._references?.accounts ?? [];
  const journals = companyQ.data?._references?.journals ?? [];
  const taxes = companyQ.data?._references?.taxes ?? [];
  const currencies = companyQ.data?._references?.currencies ?? [];

  const toggleCurrency = (code: string) => {
    setAllCurrencyCodes((prev) => prev.includes(code) ? prev.filter((c) => c !== code) : [...prev, code]);
  };

  const loading = companyQ.isLoading;

  const tabClass =
    'flex w-full items-center gap-2.5 rounded-md px-3 py-2 text-sm font-medium text-left transition-colors ' +
    'text-muted-foreground hover:bg-muted/60 hover:text-foreground ' +
    'data-[state=active]:bg-primary data-[state=active]:text-primary-foreground';

  return (
    <div className="space-y-6">
      <div>
        <h1 className="text-2xl font-semibold">{tx('Company Settings')}</h1>
        <p className="text-sm text-muted-foreground">
          {tx('Configure financial defaults, organization-wide settings, inventory, and users.')}
        </p>
      </div>

      {loading ? (
        <Skeleton className="h-96 w-full" />
      ) : (
        <Tabs defaultValue="general" className="flex flex-col gap-6 lg:flex-row lg:items-start">
          {/* ── Left vertical tab rail (Odoo-style) ── */}
          <TabsList className="h-auto w-full shrink-0 flex-row gap-1 overflow-x-auto rounded-lg border bg-muted/30 p-2 lg:w-60 lg:flex-col lg:overflow-visible">
            <TabsTrigger value="general" className={tabClass}>
              <Landmark className="h-4 w-4" /> {tx('General')}
            </TabsTrigger>
            <TabsTrigger value="accounting" className={tabClass}>
              <BookOpen className="h-4 w-4" /> {tx('Accounting')}
            </TabsTrigger>
            <TabsTrigger value="currencies" className={tabClass}>
              <Coins className="h-4 w-4" /> {tx('Currencies')}
            </TabsTrigger>
            <TabsTrigger value="inventory" className={tabClass}>
              <Boxes className="h-4 w-4" /> {tx('Inventory')}
            </TabsTrigger>
            <TabsTrigger value="purchase" className={tabClass}>
              <ShoppingCart className="h-4 w-4" /> {tx('Purchase')}
            </TabsTrigger>
            <TabsTrigger value="tax" className={tabClass}>
              <Percent className="h-4 w-4" /> {tx('Tax')}
            </TabsTrigger>
            <TabsTrigger value="multicurrency" className={tabClass}>
              <DollarSign className="h-4 w-4" /> {tx('Multi-Currency')}
            </TabsTrigger>
            <TabsTrigger value="document" className={tabClass}>
              <FileText className="h-4 w-4" /> {tx('Document')}
            </TabsTrigger>
            <TabsTrigger value="branches" className={tabClass}>
              <Building2 className="h-4 w-4" /> {tx('Branches')}
            </TabsTrigger>
            <TabsTrigger value="organization" className={tabClass}>
              <Building2 className="h-4 w-4" /> {tx('Organization')}
            </TabsTrigger>
            <TabsTrigger value="users" className={tabClass}>
              <Users className="h-4 w-4" /> {tx('Users')}
            </TabsTrigger>
            <TabsTrigger value="myaccount" className={tabClass}>
              <ShieldCheck className="h-4 w-4" /> {tx('My Account')}
            </TabsTrigger>
            <TabsTrigger value="system" className={tabClass}>
              <SettingsIcon className="h-4 w-4" /> {tx('System')}
            </TabsTrigger>
          </TabsList>

          {/* ── Right content panel ── */}
          <div className="min-w-0 flex-1 space-y-6">

            {/* ── General ── */}
            <TabsContent value="general" className="mt-0 space-y-6">
              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <Landmark className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Base Configuration')}</CardTitle>
                      <CardDescription>{tx('Core financial settings that affect all transactions.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent className="space-y-4">
                  <div className="space-y-1.5">
                    <label className="text-sm font-medium">{tx('Base Currency')}</label>
                    <p className="text-xs text-muted-foreground">{tx('The primary currency for this organization.')}</p>
                    <Select value={baseCurrencyCode} onValueChange={setBaseCurrencyCode}>
                      <SelectTrigger><SelectValue placeholder={tx('Select currency...')} /></SelectTrigger>
                      <SelectContent>
                        {currencies.map((c) => (
                          <SelectItem key={c.code} value={c.code}>{c.code} — {c.name} ({c.symbol})</SelectItem>
                        ))}
                      </SelectContent>
                    </Select>
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-sm font-medium" htmlFor="receipt-currency">{tx('Second Currency on Receipts')}</label>
                    <p className="text-xs text-muted-foreground">{tx('POS receipts and bills also print the total in this currency, under the total.')}</p>
                    <Select value={receiptCurrencyCode === baseCurrencyCode ? '' : receiptCurrencyCode} onValueChange={setReceiptCurrencyCode}>
                      <SelectTrigger id="receipt-currency"><SelectValue placeholder={tx('— None —')} /></SelectTrigger>
                      <SelectContent>
                        <SelectItem value="">{tx('— None —')}</SelectItem>
                        {currencies.filter((c) => c.code !== baseCurrencyCode).map((c) => (
                          <SelectItem key={c.code} value={c.code}>{c.code} — {c.name} ({c.symbol})</SelectItem>
                        ))}
                      </SelectContent>
                    </Select>
                    {savedReceiptCurrency && savedReceiptCurrency === receiptCurrencyCode && posSettings.isSuccess && !posSettings.isFetching && (
                      equivalent?.currency === savedReceiptCurrency ? (
                        <p className="text-xs text-muted-foreground">
                          {tx('Rate in use: 1 {{currency}} = {{base}} {{rate}}', { currency: receiptRate!.one, base: receiptRate!.other, rate: receiptRate!.rate })}
                        </p>
                      ) : (
                        <p role="status" className="text-xs text-amber-700 dark:text-amber-400">
                          {tx('There is no exchange rate for {{currency}} yet, so receipts do not show it. Add one under Multi-Currency.', { currency: savedReceiptCurrency })}
                        </p>
                      )
                    )}
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-sm font-medium">{tx('Costing Method')}</label>
                    <p className="text-xs text-muted-foreground">{tx('Default inventory costing method.')}</p>
                    <Select value={costingMethod} onValueChange={setCostingMethod}>
                      <SelectTrigger><SelectValue placeholder={tx('Select costing method...')} /></SelectTrigger>
                      <SelectContent>
                        <SelectItem value="">{tx('— None —')}</SelectItem>
                        {COSTING_METHODS.map((m) => (<SelectItem key={m.value} value={m.value}>{m.label}</SelectItem>))}
                      </SelectContent>
                    </Select>
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-sm font-medium">{tx('Fiscal Year Start')}</label>
                    <p className="text-xs text-muted-foreground">{tx('First month of the fiscal year.')}</p>
                    <Select value={String(fiscalYearStartMonth)} onValueChange={(v) => setFiscalYearStartMonth(Number(v))}>
                      <SelectTrigger><SelectValue /></SelectTrigger>
                      <SelectContent>
                        {FISCAL_MONTHS.map((m) => (<SelectItem key={m.value} value={String(m.value)}>{m.label}</SelectItem>))}
                      </SelectContent>
                    </Select>
                  </div>
                  <div className="space-y-1.5">
                    <label className="text-sm font-medium">{tx('Default Sales Tax')}</label>
                    <p className="text-xs text-muted-foreground">{tx('Tax applied to sales transactions by default.')}</p>
                    <Select value={defaultSalesTaxId} onValueChange={setDefaultSalesTaxId}>
                      <SelectTrigger><SelectValue placeholder={tx('Select tax...')} /></SelectTrigger>
                      <SelectContent>
                        <SelectItem value="">{tx('— None —')}</SelectItem>
                        {taxes.map((t) => (<SelectItem key={t.id} value={t.id}>{t.name} ({t.rate}%)</SelectItem>))}
                      </SelectContent>
                    </Select>
                  </div>
                </CardContent>
              </Card>
              <Button onClick={() => saveAccounting.mutate()} disabled={saveAccounting.isPending || loading}>
                {saveAccounting.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Save className="mr-2 h-4 w-4" />}
                {tx('Save Accounting Settings')}
              </Button>
            </TabsContent>

            {/* ── Accounting ── */}
            <TabsContent value="accounting" className="mt-0 space-y-6">
              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <BookOpen className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Default Accounts')}</CardTitle>
                      <CardDescription>{tx('Primary accounts used by the posting engine.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent className="space-y-4">
                  <AccountField label={tx('Income Account')} description={tx('Default account for income/revenue transactions.')} value={incomeAccountId} accounts={accounts} onChange={setIncomeAccountId} />
                  <AccountField label={tx('Expense Account')} description={tx('Default account for expense transactions.')} value={expenseAccountId} accounts={accounts} onChange={setExpenseAccountId} />
                  <AccountField label={tx('Product Income Account')} description={tx('Default income account for product sales.')} value={productIncomeAccountId} accounts={accounts} onChange={setProductIncomeAccountId} />
                  <AccountField label={tx('Product Expense Account')} description={tx('Default expense account for product cost of goods.')} value={productExpenseAccountId} accounts={accounts} onChange={setProductExpenseAccountId} />
                </CardContent>
              </Card>

              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <ReceiptText className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Sales Journals')}</CardTitle>
                      <CardDescription>{tx('Journal used by default for customer invoices and POS sales entries.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent className="space-y-4">
                  <JournalField label={tx('Default Sales Journal')} description={tx('Used automatically for the invoice journal entry unless the invoice picks a specific journal. Falls back to a journal with code SALES, then the first active sales journal.')} value={defaultSalesJournalId} journals={journals} onChange={setDefaultSalesJournalId} />
                </CardContent>
              </Card>

              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <ArrowLeftRight className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Exchange Differences')}</CardTitle>
                      <CardDescription>{tx('Journal and accounts for FX revaluation entries.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent className="space-y-4">
                  <JournalField label={tx('Exchange Difference Journal')} description={tx('Journal used for recording exchange rate gain/loss adjustments.')} value={exchangeDifferenceJournalId} journals={journals} onChange={setExchangeDifferenceJournalId} />
                  <AccountField label={tx('Exchange Gain Account')} description={tx('Account credited for unrealized/realized exchange gains.')} value={exchangeGainAccountId} accounts={accounts} onChange={setExchangeGainAccountId} />
                  <AccountField label={tx('Exchange Loss Account')} description={tx('Account debited for unrealized/realized exchange losses.')} value={exchangeLossAccountId} accounts={accounts} onChange={setExchangeLossAccountId} />
                </CardContent>
              </Card>
              <Button onClick={() => saveAccounting.mutate()} disabled={saveAccounting.isPending || loading}>
                {saveAccounting.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Save className="mr-2 h-4 w-4" />}
                {tx('Save Accounting Settings')}
              </Button>
            </TabsContent>

            {/* ── Currencies ── */}
            <TabsContent value="currencies" className="mt-0 space-y-6">
              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <Coins className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Enabled Currencies')}</CardTitle>
                      <CardDescription>{tx('Currencies available for transactions.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent>
                  <p className="mb-3 text-xs text-muted-foreground">{tx('Base currency is always enabled.')}</p>
                  <div className="grid grid-cols-2 gap-2 sm:grid-cols-3">
                    {currencies.map((c) => {
                      const isBase = c.code === baseCurrencyCode;
                      const enabled = allCurrencyCodes.includes(c.code) || isBase;
                      return (
                        <label key={c.code} className={`flex cursor-pointer items-center gap-2 rounded-lg border p-2.5 text-sm transition-colors ${isBase ? 'border-primary/30 bg-primary/5' : enabled ? 'border-primary' : 'border-muted hover:bg-muted/50'}`}>
                          <input type="checkbox" className="rounded" checked={enabled} disabled={isBase} onChange={() => toggleCurrency(c.code)} />
                          <span className="font-medium">{c.code}</span>
                          <span className="text-xs text-muted-foreground">{c.symbol}</span>
                        </label>
                      );
                    })}
                  </div>
                </CardContent>
              </Card>
              <Button onClick={() => saveAccounting.mutate()} disabled={saveAccounting.isPending || loading}>
                {saveAccounting.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Save className="mr-2 h-4 w-4" />}
                {tx('Save Accounting Settings')}
              </Button>
            </TabsContent>

            {/* ── Inventory ── */}
            <TabsContent value="inventory" className="mt-0">
              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <Boxes className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Inventory Defaults')}</CardTitle>
                      <CardDescription>{tx('Applied to new products that don\'t set their own tracking config.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent>
                  {invDefaults.isLoading ? (
                    <Skeleton className="h-24 w-full" />
                  ) : (
                    <div className="grid gap-4 sm:grid-cols-2">
                      <div className="space-y-1.5">
                        <label className="text-sm font-medium">{tx('Default costing method')}</label>
                        <Select value={invCosting} onValueChange={setInvCosting}>
                          <SelectTrigger><SelectValue placeholder={tx('System default (AVCO)')} /></SelectTrigger>
                          <SelectContent>
                            <SelectItem value="">{tx('System default (AVCO)')}</SelectItem>
                            {COSTING_METHODS.map((m) => (<SelectItem key={m.value} value={m.value}>{m.label}</SelectItem>))}
                          </SelectContent>
                        </Select>
                      </div>
                      <div className="space-y-1.5">
                        <label className="text-sm font-medium">{tx('Default picking strategy')}</label>
                        <Select value={invPicking} onValueChange={setInvPicking}>
                          <SelectTrigger><SelectValue /></SelectTrigger>
                          <SelectContent>
                            {PICKING_STRATEGIES.map((s) => (<SelectItem key={s.value} value={s.value}>{s.label}</SelectItem>))}
                          </SelectContent>
                        </Select>
                      </div>
                      <div className="sm:col-span-2 flex flex-wrap gap-6">
                        <label className="flex items-center gap-2 text-sm cursor-pointer">
                          <input type="checkbox" className="rounded" checked={invBatch} onChange={(e) => { setInvBatch(e.target.checked); if (!e.target.checked) setInvExpiry(false); }} /> {tx('Batch tracking')}
                        </label>
                        <label className="flex items-center gap-2 text-sm cursor-pointer">
                          <input type="checkbox" className="rounded" checked={invExpiry} onChange={(e) => { setInvExpiry(e.target.checked); if (e.target.checked) setInvBatch(true); }} /> {tx('Expiry tracking')}
                        </label>
                        <label className="flex items-center gap-2 text-sm cursor-pointer">
                          <input type="checkbox" className="rounded" checked={invSerial} onChange={(e) => setInvSerial(e.target.checked)} /> {tx('Serial tracking')}
                        </label>
                      </div>
                      <div>
                        <Button onClick={() => saveInvDefaults.mutate()} disabled={saveInvDefaults.isPending}>
                          {saveInvDefaults.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Save className="mr-2 h-4 w-4" />}
                          {tx('Save defaults')}
                        </Button>
                      </div>
                    </div>
                  )}
                </CardContent>
              </Card>
              <GroupCard
                group="inventory"
                title={tx('Inventory Policy')}
                description={tx('Allow Negative Stock, and whether direct stock in/out need an approver.')}
                icon={<Boxes className="h-4 w-4 text-muted-foreground" />}
              />
            </TabsContent>

            {/* ── Purchase ── */}
            <TabsContent value="purchase" className="mt-0">
              <GroupCard
                group="purchasing"
                title={tx('Purchase Configuration')}
                description={tx('Purchase behaviour for this organization.')}
                icon={<ShoppingCart className="h-4 w-4 text-muted-foreground" />}
              />
            </TabsContent>

            {/* ── Tax ── */}
            <TabsContent value="tax" className="mt-0">
              <TaxesPage />
            </TabsContent>

            {/* ── Multi-Currency ── */}
            <TabsContent value="multicurrency" className="mt-0">
              <CurrencyPage />
            </TabsContent>

            {/* ── Document ── */}
            <TabsContent value="document" className="mt-0">
              <DocumentConfigSection />
            </TabsContent>

            {/* ── Branches ── */}
            <TabsContent value="branches" className="mt-0">
              <BranchConfigSection />
            </TabsContent>

            {/* ── Organization ── */}
            <TabsContent value="organization" className="mt-0">
              <Card>
                <CardHeader>
                  <div className="flex items-center gap-2">
                    <Building2 className="h-4 w-4 text-muted-foreground" />
                    <div>
                      <CardTitle>{tx('Organization')}</CardTitle>
                      <CardDescription>{tx('Tenant-wide settings.')}</CardDescription>
                    </div>
                  </div>
                </CardHeader>
                <CardContent className="space-y-3">
                  <div className="text-xs text-muted-foreground rounded-lg bg-muted/30 p-2.5 mb-2">
                    {tx('Company name, logo, and features managed in')}{' '}
                    <a href="/settings/developer" className="underline">{tx('Developer Company Settings')}</a>.
                  </div>
                  {org.isLoading ? <Skeleton className="h-16 w-full" /> : (
                    <>
                      <div className="max-w-md space-y-1.5">
                        <Label htmlFor="company-timezone">{tx('Timezone')}</Label>
                        <TimeZoneSelect id="company-timezone" value={timezone} onValueChange={setTimezone} />
                        <p className="text-xs text-muted-foreground">
                          {tx('Decides when a day, week and month begin and end in every report, due date and receipt. Amounts do not change; times are shown in the new zone.')}
                        </p>
                        {timezone !== '' && org.data && timezone !== org.data.timezone && (
                          <p role="status" className="text-xs text-amber-700 dark:text-amber-400">
                            {tx('From {{from}} to {{to}} when you save. Refused only when a posted entry would move into or out of a closed period.', { from: org.data.timezone, to: timezone })}
                          </p>
                        )}
                      </div>
                      <Button onClick={() => updateOrg.mutate()} disabled={updateOrg.isPending || !timezone || timezone === org.data?.timezone}>
                        {updateOrg.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : <Save className="mr-2 h-4 w-4" />}
                        {tx('Save')}
                      </Button>
                    </>
                  )}
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── Users ── */}
            <TabsContent value="users" className="mt-0">
              <Card>
                <CardHeader>
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <Users className="h-4 w-4 text-muted-foreground" />
                      <div>
                        <CardTitle>{tx('Users')}</CardTitle>
                        <CardDescription>{tx('Manage who has access to this organization')}</CardDescription>
                      </div>
                    </div>
                    <Button size="sm" onClick={() => setInviteOpen(true)}>
                      <UserPlus className="mr-2 h-3 w-3" />{tx('Invite')}
                    </Button>
                  </div>
                </CardHeader>
                <CardContent>
                  {users.isLoading && <Skeleton className="h-24 w-full" />}
                  {users.data?.map((u) => (
                    <div key={u.id} className="flex items-center justify-between border-b py-2 last:border-b-0">
                      <div>
                        <div className="font-medium">{u.firstName}</div>
                        <div className="text-xs text-muted-foreground">{u.email} · {u.roles.map((r) => r.name).join(', ') || tx('no role')}</div>
                      </div>
                      <div className="flex items-center gap-2">
                        <Badge variant={u.isActive ? 'default' : 'outline'}>{u.isActive ? 'active' : 'inactive'}</Badge>
                        {u.isActive && u.id !== auth.user?.id && (
                          <Button size="sm" variant="ghost" onClick={() => deactivate.mutate(u.id)}>{tx('Deactivate')}</Button>
                        )}
                      </div>
                    </div>
                  ))}
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── My Account ── */}
            <TabsContent value="myaccount" className="mt-0">
              <Card>
                <CardHeader>
                  <div className="flex items-center justify-between">
                    <div>
                      <CardTitle>{tx('My Account')}</CardTitle>
                      <CardDescription>{auth.user?.email}</CardDescription>
                    </div>
                    <Button size="sm" variant="outline" onClick={() => setPasswordOpen(true)}>
                      <KeyRound className="mr-2 h-3 w-3" />{tx('Change password')}
                    </Button>
                  </div>
                </CardHeader>
                <CardContent className="space-y-2 text-sm">
                  <div className="flex justify-between">
                    <span className="text-muted-foreground">{tx('Roles')}</span>
                    <span>{auth.user?.roles?.join(', ') || '—'}</span>
                  </div>
                  <div className="flex justify-between">
                    <span className="text-muted-foreground">{tx('Permissions')}</span>
                    <span>{auth.permissions.length}</span>
                  </div>
                </CardContent>
              </Card>
            </TabsContent>

            {/* ── System ── */}
            <TabsContent value="system" className="mt-0">
              <SystemConfigSection />
            </TabsContent>

          </div>
        </Tabs>
      )}

      {/* Invite dialog */}
      <Dialog open={inviteOpen} onOpenChange={setInviteOpen}>
        <DialogContent>
          <DialogHeader><DialogTitle>{tx('Invite user')}</DialogTitle></DialogHeader>
          <div className="space-y-3">
            <div>
              <label className="text-sm font-medium">{tx('Email')}</label>
              <Input type="email" value={inviteEmail} onChange={(e) => setInviteEmail(e.target.value)} className="mt-1" />
            </div>
            <div className="grid grid-cols-2 gap-2">
              <div>
                <label className="text-sm font-medium">{tx('First name')}</label>
                <Input value={inviteFirst} onChange={(e) => setInviteFirst(e.target.value)} className="mt-1" />
              </div>
              <div>
                <label className="text-sm font-medium">{tx('Last name')}</label>
                <Input value={inviteLast} onChange={(e) => setInviteLast(e.target.value)} className="mt-1" />
              </div>
            </div>
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setInviteOpen(false)}>{tx('Cancel')}</Button>
            <Button onClick={() => invite.mutate()} disabled={!inviteEmail || !inviteFirst || invite.isPending}>
              <Mail className="mr-2 h-4 w-4" />{tx('Send invite')}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Change password dialog */}
      <OwnPasswordDialog open={passwordOpen} onOpenChange={setPasswordOpen} />
    </div>
  );
}
