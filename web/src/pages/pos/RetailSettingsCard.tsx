// R-series retail settings (GET/PATCH /pos/settings → retail). Shown open in retail mode, collapsed otherwise.
import React, { useEffect, useState } from 'react';
import { ChevronDown, ChevronRight } from 'lucide-react';
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card';
import type { RetailSettingsForm } from '@/features/pos/retail-extras';
import { tx } from '@/lib/i18n/tx';

const sel = 'h-9 w-full rounded border bg-background px-2 text-sm';
const inp = 'h-9 w-full rounded border bg-background px-2 text-sm';

function Row({ label, hint, children }: { label: string; hint?: string; children: React.ReactNode }) {
  return (
    <label className="space-y-1 text-sm block">
      <span className="font-medium">{label}</span>
      {children}
      {hint ? <span className="block text-xs text-muted-foreground">{hint}</span> : null}
    </label>
  );
}

function Check({ checked, onChange, label }: { checked: boolean; onChange: (v: boolean) => void; label: string }) {
  return (
    <label className="flex items-center gap-2 text-sm cursor-pointer">
      <input type="checkbox" className="rounded" checked={checked} onChange={(e) => onChange(e.target.checked)} />
      {label}
    </label>
  );
}

export const RetailSettingsCard: React.FC<{
  value: RetailSettingsForm;
  onChange: (v: RetailSettingsForm) => void;
  defaultOpen?: boolean;
}> = ({ value: f, onChange, defaultOpen = false }) => {
  const [open, setOpen] = useState(defaultOpen);
  useEffect(() => { if (defaultOpen) setOpen(true); }, [defaultOpen]);
  const set = (patch: Partial<RetailSettingsForm>) => onChange({ ...f, ...patch });
  const setScale = (patch: Partial<RetailSettingsForm['scaleBarcode']>) => set({ scaleBarcode: { ...f.scaleBarcode, ...patch } });
  const setRounding = (patch: Partial<RetailSettingsForm['cashRounding']>) => set({ cashRounding: { ...f.cashRounding, ...patch } });

  return (
    <Card data-testid="retail-settings">
      <CardHeader className="cursor-pointer" onClick={() => setOpen((o) => !o)}>
        <CardTitle className="text-base flex items-center gap-1">
          {open ? <ChevronDown className="h-4 w-4" /> : <ChevronRight className="h-4 w-4" />}
          {tx('Retail till')}
        </CardTitle>
        <CardDescription>
          {tx('Cash rounding, serial and lot capture, expired stock, scale barcodes, returns and receipts for the retail till.')}
        </CardDescription>
      </CardHeader>
      {open ? (
        <CardContent className="space-y-5">
          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Cash rounding')}</h3>
            <div className="grid gap-3 sm:grid-cols-3">
              <Row label={tx('Round to (0 = off)')} hint={tx('e.g. 50 rounds a cash bill to the nearest 50.')}>
                <input type="number" min={0} step="any" className={inp} value={f.cashRounding.increment}
                  onChange={(e) => setRounding({ increment: Number(e.target.value) })} />
              </Row>
              <Row label={tx('Direction')}>
                <select className={sel} value={f.cashRounding.mode}
                  onChange={(e) => setRounding({ mode: e.target.value as RetailSettingsForm['cashRounding']['mode'] })}>
                  <option value="nearest">{tx('Nearest')}</option>
                  <option value="down">{tx('Down')}</option>
                  <option value="up">{tx('Up')}</option>
                </select>
              </Row>
              <Row label={tx('Applies to')}>
                <select className={sel} value={f.cashRounding.appliesTo}
                  onChange={(e) => setRounding({ appliesTo: e.target.value as 'cash' | 'all' })}>
                  <option value="cash">{tx('Cash payments only')}</option>
                  <option value="all">{tx('All payments')}</option>
                </select>
              </Row>
            </div>
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Stock capture at the till')}</h3>
            <div className="grid gap-3 sm:grid-cols-3">
              <Row label={tx('Serial numbers')} hint={tx('For serial-tracked products.')}>
                <select className={sel} value={f.serialCapture}
                  onChange={(e) => set({ serialCapture: e.target.value as RetailSettingsForm['serialCapture'] })}>
                  <option value="off">{tx('Off')}</option>
                  <option value="prompt">{tx('Ask (may skip)')}</option>
                  <option value="required">{tx('Required for every unit')}</option>
                </select>
              </Row>
              <Row label={tx('Lots')}>
                <select className={sel} value={f.lotCapture}
                  onChange={(e) => set({ lotCapture: e.target.value as RetailSettingsForm['lotCapture'] })}>
                  <option value="auto">{tx('Automatic (first expiring first)')}</option>
                  <option value="prompt">{tx('The cashier picks the lot')}</option>
                </select>
              </Row>
              <Row label={tx('Expired stock')}>
                <select className={sel} value={f.expiredStock}
                  onChange={(e) => set({ expiredStock: e.target.value as RetailSettingsForm['expiredStock'] })}>
                  <option value="allow">{tx('Allow')}</option>
                  <option value="warn">{tx('Warn the cashier')}</option>
                  <option value="block">{tx('Block the sale')}</option>
                </select>
              </Row>
            </div>
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Scale barcodes')}</h3>
            <Check checked={f.scaleBarcode.enabled} onChange={(v) => setScale({ enabled: v })}
              label={tx('Read weight or price from scale barcodes')} />
            {f.scaleBarcode.enabled ? (
              <div className="grid gap-3 sm:grid-cols-3">
                <Row label={tx('Prefixes')} hint={tx('Separated by commas, e.g. 20, 21, 22')}>
                  <input type="text" className={inp} value={f.scaleBarcode.prefixes}
                    onChange={(e) => setScale({ prefixes: e.target.value })} />
                </Row>
                <Row label={tx('Item code digits')}>
                  <input type="number" min={1} className={inp} value={f.scaleBarcode.itemDigits}
                    onChange={(e) => setScale({ itemDigits: Number(e.target.value) })} />
                </Row>
                <Row label={tx('Value digits')}>
                  <input type="number" min={1} className={inp} value={f.scaleBarcode.valueDigits}
                    onChange={(e) => setScale({ valueDigits: Number(e.target.value) })} />
                </Row>
                <Row label={tx('The value is')}>
                  <select className={sel} value={f.scaleBarcode.valueType}
                    onChange={(e) => setScale({ valueType: e.target.value as 'weight' | 'price' })}>
                    <option value="weight">{tx('Weight')}</option>
                    <option value="price">{tx('Price')}</option>
                  </select>
                </Row>
                <Row label={tx('Value decimals')}>
                  <input type="number" min={0} className={inp} value={f.scaleBarcode.valueDecimals}
                    onChange={(e) => setScale({ valueDecimals: Number(e.target.value) })} />
                </Row>
              </div>
            ) : null}
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Returns')}</h3>
            <div className="grid gap-3 sm:grid-cols-2">
              <Row label={tx('Return window (days)')} hint={tx('Empty = no limit.')}>
                <input type="number" min={0} className={inp} value={f.returnWindowDays} placeholder={tx('No limit')}
                  onChange={(e) => set({ returnWindowDays: e.target.value })} />
              </Row>
              <Row label={tx('Returns without a receipt')}>
                <select className={sel} value={f.noReceiptReturns}
                  onChange={(e) => set({ noReceiptReturns: e.target.value as RetailSettingsForm['noReceiptReturns'] })}>
                  <option value="off">{tx('Not allowed')}</option>
                  <option value="store_credit">{tx('Store credit only')}</option>
                  <option value="any">{tx('Cash or store credit')}</option>
                </select>
              </Row>
            </div>
            <Check checked={f.refundToStoreCredit} onChange={(v) => set({ refundToStoreCredit: v })}
              label={tx('A refund may go to the customer\'s store credit (exchanges)')} />
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Prices')}</h3>
            <Check checked={f.belowCostRequiresApproval} onChange={(v) => set({ belowCostRequiresApproval: v })}
              label={tx('Selling below cost needs a manager PIN and a reason')} />
            <Check checked={f.minimumMarginRequiresApproval} onChange={(v) => set({ minimumMarginRequiresApproval: v })}
              label={tx('Selling below the smallest margin needs a manager PIN and a reason')} />
            <p className="ps-7 text-xs text-slate-500">
              {tx('You set the smallest margin under Sales → Margin Floors: for everything, for a category or for one product.')}
            </p>
            <p className="ps-7 text-xs text-slate-500">
              {tx('Judged for each item after every discount. The sales are listed under POS Reports → Sales Below Cost.')}
            </p>
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Control at the till')}</h3>
            <Check checked={f.removalsRequireApproval} onChange={(v) => set({ removalsRequireApproval: v })}
              label={tx('Taking items off a sale, or giving up a parked sale, needs a manager PIN')} />
            <Check checked={f.registeredTillsOnly} onChange={(v) => set({ registeredTillsOnly: v })}
              label={tx('Only registered tills may take payments')} />
            <p className="ps-7 text-xs text-slate-500">
              {tx('Register every till first, under Point of Sale → Devices. Any other computer can then no longer sell.')}
            </p>
            <div className="grid gap-3 sm:grid-cols-2">
              <Row label={tx('Lock the till after (minutes)')} hint={tx('Without a touch the till asks for the PIN again. Empty = never.')}>
                <input type="number" min={1} max={240} step={1} className={inp} value={f.idleLockMinutes} placeholder={tx('Never')}
                  onChange={(e) => set({ idleLockMinutes: e.target.value })} />
              </Row>
            </div>
          </section>

          <section className="space-y-2">
            <h3 className="text-sm font-semibold">{tx('Drawer, receipts and tax')}</h3>
            <Check checked={f.noSaleRequiresApproval} onChange={(v) => set({ noSaleRequiresApproval: v })}
              label={tx('Opening the drawer without a sale needs a manager PIN')} />
            <Check checked={f.autoPrintReceipt} onChange={(v) => set({ autoPrintReceipt: v })}
              label={tx('Print the receipt as soon as a sale is paid')} />
            <p className="ps-7 text-xs text-slate-500">
              {tx('On the shop’s network printer, or on this computer’s own printer through the browser.')}
            </p>
            <Check checked={f.taxExemptCustomers} onChange={(v) => set({ taxExemptCustomers: v })}
              label={tx('Customers marked tax exempt buy without VAT')} />
          </section>
        </CardContent>
      ) : null}
    </Card>
  );
};
