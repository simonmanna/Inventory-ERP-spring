import { useState, useEffect } from 'react';
import { posModeOptions, CAPABILITY_LABELS, resolveCapabilities, withBlindClose, type PosCapabilities } from '@/features/pos/capabilities';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Skeleton } from '@/components/ui/skeleton';
import { usePosSettings, useUpdatePosSettings, type PosNavVisibility } from '@/features/pos/api';
import { serviceChargeForm, type ServiceChargeSettings } from '@/features/pos/service-charge';
import { useTaxes } from '@/features/accounting/api';
import { handoverRules, type HandoverRules } from '@/features/pos/handover-start';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { RetailSettingsCard } from './RetailSettingsCard';
import { CashDifferenceLimitCard } from './CashDifferenceLimitCard';
import { retailSettingsError, retailSettingsForm, retailSettingsPatch, type RetailSettingsForm } from '@/features/pos/retail-extras';


export function PosSettingsPage() {
  const { data: settings, isLoading } = usePosSettings();
  const update = useUpdatePosSettings();
  const [posMode, setPosMode] = useState('cafe');
  const [sharedDrawer, setSharedDrawer] = useState(false);
  const [tillBanking, setTillBanking] = useState(true);
  const [handover, setHandover] = useState<HandoverRules>(handoverRules(undefined));
  const [showClosingAmounts, setShowClosingAmounts] = useState(true);
  /** ADR-S098: organisation overrides of the mode's capabilities (absent = mode default). */
  const [capOverrides, setCapOverrides] = useState<Partial<PosCapabilities>>({});
  /** ADR-S099: restaurant service charge (own bill line, own revenue account, tax per setting). */
  const [serviceCharge, setServiceCharge] = useState<ServiceChargeSettings>(serviceChargeForm(undefined));
  const { data: taxes } = useTaxes({ pageSize: 200 });
  /** R-series retail settings (docs/spec/pos-retail.md). */
  const [retail, setRetail] = useState<RetailSettingsForm>(retailSettingsForm(undefined));
  const [nav, setNav] = useState<Required<PosNavVisibility>>({
    showDashboard: true,
    showKitchenDisplay: true,
    showKitchenReports: true,
  });

  useEffect(() => {
    if (settings?.posMode) setPosMode(settings.posMode);
    setSharedDrawer(settings?.sharedDrawer === true);
    setTillBanking(settings?.tillBanking !== false);
    setHandover(handoverRules(settings));
    setShowClosingAmounts(settings?.showClosingAmounts !== false);
    setCapOverrides(((settings as any)?.capabilityOverrides ?? {}) as Partial<PosCapabilities>);
    setServiceCharge(serviceChargeForm((settings as any)?.serviceCharge));
    setRetail(retailSettingsForm(settings?.retail));
    setNav({
      showDashboard: settings?.showDashboard !== false,
      showKitchenDisplay: settings?.showKitchenDisplay !== false,
      showKitchenReports: settings?.showKitchenReports !== false,
    });
  }, [settings]);

  const handleSave = async () => {
    const retailError = retailSettingsError(retail);
    if (retailError) { notify.error(retailError); return; }
    try {
      await update.mutateAsync({ posMode, sharedDrawer, tillBanking, showClosingAmounts,
        handoverNeedsManager: handover.needsManager, handoverCashierMayApprove: handover.cashierMayApprove, ...nav, capabilities: capOverrides,
        serviceCharge: { enabled: serviceCharge.enabled, percent: serviceCharge.percent, taxable: serviceCharge.taxable,
          label: serviceCharge.label, appliesTo: serviceCharge.appliesTo, taxId: serviceCharge.taxId ?? '' },
        retail: retailSettingsPatch(retail) } as any);
      notify.success(tx('POS settings saved'));
    } catch {
      notify.error(tx('Failed to save POS settings'));
    }
  };

  const current = posModeOptions(settings?.posMode).find((m) => m.value === posMode);
  // What the till will really do: the mode's default, unless the switch was set.
  const { blindClose, blindSales } = resolveCapabilities({ posMode, capabilities: capOverrides, showClosingAmounts });

  return (
    <div className="space-y-4">
      <div>
        <h1 className="text-2xl font-semibold">{tx('POS Settings')}</h1>
        <p className="text-sm text-muted-foreground">{tx('Configure how your POS terminal behaves.')}</p>
      </div>

      {isLoading ? (
        <Skeleton className="h-32 w-full" />
      ) : (
        <>
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('POS Mode')}</CardTitle>
            <CardDescription>
              {tx('Choose what the company runs. This decides the till screen, the menu and the available features.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-4">
            <Select value={posMode} onValueChange={setPosMode}>
              <SelectTrigger className="w-64">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {posModeOptions(settings?.posMode).map((m) => (
                  <SelectItem key={m.value} value={m.value}>{m.label}</SelectItem>
                ))}
              </SelectContent>
            </Select>
            {current && (
              <p className="text-sm text-muted-foreground">{current.desc}</p>
            )}
            {/* ADR-S098: each capability follows the mode unless the organisation overrides it. */}
            <div className="grid gap-2 sm:grid-cols-2">
              {(Object.keys(CAPABILITY_LABELS) as (keyof PosCapabilities)[]).map((k) => {
                const modeDefault = resolveCapabilities({ posMode })[k];
                const v = capOverrides[k];
                return (
                  <label key={k} className="flex items-center justify-between gap-2 text-sm">
                    <span>{CAPABILITY_LABELS[k]}</span>
                    <select className="h-8 rounded border bg-background px-2 text-xs"
                      value={v === undefined ? 'default' : v ? 'on' : 'off'}
                      onChange={(e) => {
                        const next = { ...capOverrides };
                        if (e.target.value === 'default') delete next[k]; else next[k] = e.target.value === 'on';
                        setCapOverrides(next);
                      }}>
                      <option value="default">{modeDefault ? tx('Mode default (on)') : tx('Mode default (off)')}</option>
                      <option value="on">{tx('On')}</option>
                      <option value="off">{tx('Off')}</option>
                    </select>
                  </label>
                );
              })}
            </div>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('Service charge')}</CardTitle>
            <CardDescription>
              {tx('A percentage of the bill (after discounts, before tax) added as its own line and booked to Service Charge Income. It is taken only where the mode allows it (restaurant by default) and never on sales recorded offline.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input type="checkbox" className="rounded" checked={serviceCharge.enabled}
                onChange={(e) => setServiceCharge({ ...serviceCharge, enabled: e.target.checked })} />
              {tx('Add a service charge to bills')}
            </label>
            <div className="grid gap-3 sm:grid-cols-2">
              <label className="space-y-1 text-sm">
                <span>{tx('Percentage')}</span>
                <input type="number" min={0} max={100} step="0.01" className="h-9 w-full rounded border bg-background px-2"
                  value={serviceCharge.percent}
                  onChange={(e) => setServiceCharge(serviceChargeForm({ ...serviceCharge, percent: Number(e.target.value) }))} />
              </label>
              <label className="space-y-1 text-sm">
                <span>{tx('Label on the bill')}</span>
                <input type="text" maxLength={60} className="h-9 w-full rounded border bg-background px-2"
                  value={serviceCharge.label}
                  onChange={(e) => setServiceCharge({ ...serviceCharge, label: e.target.value })} />
              </label>
              <label className="space-y-1 text-sm">
                <span>{tx('Applies to')}</span>
                <select className="h-9 w-full rounded border bg-background px-2" value={serviceCharge.appliesTo}
                  onChange={(e) => setServiceCharge({ ...serviceCharge, appliesTo: e.target.value as 'dine_in' | 'all' })}>
                  <option value="dine_in">{tx('Dine-in and table orders')}</option>
                  <option value="all">{tx('All orders')}</option>
                </select>
              </label>
              <label className="space-y-1 text-sm">
                <span>{tx('Tax on the service charge')}</span>
                <select className="h-9 w-full rounded border bg-background px-2"
                  value={!serviceCharge.taxable ? 'none' : serviceCharge.taxId || 'default'}
                  onChange={(e) => {
                    const v = e.target.value;
                    setServiceCharge({ ...serviceCharge, taxable: v !== 'none', taxId: v === 'none' || v === 'default' ? null : v });
                  }}>
                  <option value="default">{tx('Default sales tax')}</option>
                  <option value="none">{tx('Not taxable')}</option>
                  {(taxes?.data ?? []).map((t) => (
                    <option key={t.id} value={t.id}>{t.name}</option>
                  ))}
                </select>
              </label>
            </div>
            {serviceCharge.enabled && !resolveCapabilities({ posMode, capabilities: capOverrides }).serviceCharge ? (
              <p className="text-xs text-amber-700">{tx('This mode does not take a service charge. Turn on "Service charge on bills" above to use it.')}</p>
            ) : null}
          </CardContent>
        </Card>
        <RetailSettingsCard value={retail} onChange={setRetail} defaultOpen={resolveCapabilities({ posMode, capabilities: capOverrides }).priceOverride} />
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('Register & drawer')}</CardTitle>
            <CardDescription>
              {tx('One till shared by several cashiers. When off, a collection can only land in the drawer of the cashier who opened it — complete a shift handover before another cashier sells on it. When on, any cashier may settle into the open drawer; every sale still records who settled it.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input
                type="checkbox"
                className="rounded"
                checked={sharedDrawer}
                onChange={(e) => setSharedDrawer(e.target.checked)}
              />
              {tx('Allow other cashiers on this register (shared drawer)')}
            </label>
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input
                type="checkbox"
                className="rounded"
                checked={tillBanking}
                onChange={(e) => setTillBanking(e.target.checked)}
              />
              {tx('The cash of the tills goes to a bank')}
            </label>
            <p className="text-xs text-muted-foreground">
              {tx('Switch this off for a shop without a bank: the Cash Registers page then shows only the drawers of the till, and no till screen offers a bank.')}
            </p>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('Blind session closing')}</CardTitle>
            <CardDescription>
              {tx('When on, the cashier or waiter counts the drawer without seeing how much cash the system expects; the difference is shown after the shift is closed. When off, the expected cash is shown while closing. Supervisors who may approve a cash difference always see it in the reports and on the Cash Register page.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input
                type="checkbox"
                className="rounded"
                checked={blindClose}
                onChange={(e) => {
                  const next = withBlindClose(capOverrides, e.target.checked);
                  setCapOverrides(next.capabilities);
                  setShowClosingAmounts(next.showClosingAmounts);
                }}
              />
              {tx('Hide the expected amounts while closing a session (blind closing)')}
            </label>
            <label className={'flex items-center gap-2 text-sm ' + (blindClose ? 'cursor-pointer' : 'opacity-50')}>
              <input
                type="checkbox"
                className="rounded"
                checked={blindClose && blindSales}
                disabled={!blindClose}
                onChange={(e) => setCapOverrides({ ...capOverrides, blindSales: e.target.checked })}
              />
              {tx('Also hide the sales totals of the open shift')}
            </label>
            <p className="text-xs text-muted-foreground">
              {tx('On a shift that takes only cash, the opening float and the sales together tell how much the drawer should hold.')}
            </p>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('Approval of a shift handover')}</CardTitle>
            <CardDescription>
              {tx('When a cashier hands the till to the next one, a manager approves it with their PIN. The next cashier always enters their own PIN.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input
                type="checkbox"
                className="rounded"
                checked={handover.needsManager}
                onChange={(e) => setHandover({ ...handover, needsManager: e.target.checked })}
              />
              {tx('A manager approves every handover with their PIN')}
            </label>
            <label className="flex items-center gap-2 text-sm cursor-pointer">
              <input
                type="checkbox"
                className="rounded"
                checked={handover.cashierMayApprove}
                onChange={(e) => setHandover({ ...handover, cashierMayApprove: e.target.checked })}
              />
              {tx('The manager may be the one who hands over or takes over the till')}
            </label>
            <p className="text-xs text-muted-foreground">
              {tx('A large cash difference, or a wallet that was not checked, always needs a manager other than the one who hands over.')}
            </p>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle className="text-base">{tx('Point of Sale navigation')}</CardTitle>
            <CardDescription>
              {tx('Choose which optional pages appear under Point of Sale in the sidebar. Hidden pages stay reachable by URL for users with permission.')}
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-3">
            {([
              ['showDashboard', tx('POS Dashboard visible')],
              ['showKitchenDisplay', tx('Kitchen Display visible')],
              ['showKitchenReports', tx('Kitchen Reports visible')],
            ] as const).map(([key, label]) => (
              <label key={key} className="flex items-center gap-2 text-sm cursor-pointer">
                <input
                  type="checkbox"
                  className="rounded"
                  checked={nav[key]}
                  onChange={(e) => setNav({ ...nav, [key]: e.target.checked })}
                />
                {label}
              </label>
            ))}
          </CardContent>
        </Card>
        <Button onClick={handleSave} disabled={update.isPending}>
          {update.isPending ? tx('Saving...') : tx('Save')}
        </Button>
        {/* It saves on its own, so it sits below the page's Save button. */}
        <CashDifferenceLimitCard />
        </>
      )}
    </div>
  );
}
