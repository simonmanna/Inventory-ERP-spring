import { api } from '@/lib/api';
import { useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import {
  ChevronRight, Users, Building2, Save, FileText, MapPin, SlidersHorizontal, Landmark, Plus, Trash2,
} from 'lucide-react';
import { PERMISSIONS } from '@erp/shared';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  Table, TableBody, TableCell, TableHead, TableHeader, TableRow,
} from '@/components/ui/table';
import { describeApiError } from '@/lib/api-error';
import { notify } from '@/lib/notify';
import { tx } from '@/lib/i18n/tx';
import { useAuthStore } from '@/stores/auth.store';
import {
  EMPTY_PROFILE, useCreatePartner, useUpdatePartnerProfile, type ContactInput, type PartnerContact,
  type PartnerProfile,
} from '@/features/partners/api';
import {
  AccountingFields, ContactsTable, EMPTY_GENERAL, GeneralFields, KindToggle, SalesConfigFields, cleanProfile,
  generalPayload, selectCls, type GeneralValues,
} from './profile-forms';
import { OpeningBalanceRetry, useOpeningBalanceStep } from './opening-balance-step';

interface AddressDraft {
  key: string;
  type: 'billing' | 'shipping';
  line1: string;
  line2: string;
  city: string;
  state: string;
  postalCode: string;
  country: string;
  isPrimary: boolean;
}

const newKey = () => Math.random().toString(36).slice(2);

function AddressesEditor({ rows, onChange }: { rows: AddressDraft[]; onChange: (rows: AddressDraft[]) => void }) {
  const set = (i: number, patch: Partial<AddressDraft>) =>
    onChange(rows.map((r, j) => (j === i ? { ...r, ...patch } : patch.isPrimary ? { ...r, isPrimary: false } : r)));
  return (
    <div className="rounded-xl border bg-card">
      <div className="flex items-center justify-between px-4 py-3 border-b">
        <div className="text-sm text-muted-foreground">{rows.length === 0 ? tx('No addresses yet') : `${rows.length} ${tx('address(es)')}`}</div>
        <Button
          size="sm"
          onClick={() => onChange([...rows, {
            key: newKey(), type: rows.length === 0 ? 'billing' : 'shipping', line1: '', line2: '', city: '', state: '',
            postalCode: '', country: '', isPrimary: rows.length === 0,
          }])}
        >
          <Plus className="mr-1.5 h-4 w-4" /> {tx('Add address')}
        </Button>
      </div>
      {rows.length > 0 && (
        <div className="overflow-x-auto">
          <Table>
            <TableHeader>
              <TableRow>
                <TableHead>{tx('Type')}</TableHead>
                <TableHead>{tx('Address')}</TableHead>
                <TableHead>{tx('Line 2')}</TableHead>
                <TableHead>{tx('City')}</TableHead>
                <TableHead>{tx('State')}</TableHead>
                <TableHead>{tx('Postal Code')}</TableHead>
                <TableHead>{tx('Country')}</TableHead>
                <TableHead>{tx('Primary')}</TableHead>
                <TableHead className="w-10" />
              </TableRow>
            </TableHeader>
            <TableBody>
              {rows.map((r, i) => (
                <TableRow key={r.key}>
                  <TableCell className="py-1.5">
                    <select className={`${selectCls} h-8 min-w-[110px]`} value={r.type} onChange={(e) => set(i, { type: e.target.value as AddressDraft['type'] })}>
                      <option value="billing">{tx('Billing')}</option>
                      <option value="shipping">{tx('Shipping')}</option>
                    </select>
                  </TableCell>
                  {(['line1', 'line2', 'city', 'state', 'postalCode', 'country'] as const).map((k) => (
                    <TableCell key={k} className="py-1.5">
                      <Input className="h-8 min-w-[110px]" aria-label={k} value={r[k]} onChange={(e) => set(i, { [k]: e.target.value })} />
                    </TableCell>
                  ))}
                  <TableCell className="py-1.5 text-center">
                    <input type="radio" name="addr-primary" className="h-4 w-4 accent-primary" checked={r.isPrimary} onChange={() => set(i, { isPrimary: true })} aria-label={tx('Primary')} />
                  </TableCell>
                  <TableCell className="py-1.5">
                    <Button size="icon" variant="ghost" className="h-8 w-8 text-muted-foreground hover:text-destructive" aria-label={tx('Remove')} onClick={() => onChange(rows.filter((_, j) => j !== i))}>
                      <Trash2 className="h-4 w-4" />
                    </Button>
                  </TableCell>
                </TableRow>
              ))}
            </TableBody>
          </Table>
        </div>
      )}
    </div>
  );
}

/** What a caller needs right after the partner is created (e.g. to use it on a document at once). */
export interface CreatedPartner {
  id: string;
  name: string;
  email: string | null;
  phone: string | null;
  /** Primary address on one line, or null when none was entered. */
  address: string | null;
}

/** Full-page form for a new customer / supplier, laid out like the detail page. */
export function PartnerCreatePage({ partnerType }: { partnerType: 'customer' | 'supplier' }) {
  const navigate = useNavigate();
  const canCreate = useAuthStore((s) => s.hasPermission(PERMISSIONS.partners.create));
  const isCustomer = partnerType === 'customer';
  const plural = isCustomer ? 'customers' : 'suppliers';

  if (!canCreate) {
    return (
      <div className="p-6">
        <div className="rounded-lg border border-destructive/20 bg-destructive/5 p-6 text-center">
          <h1 className="text-xl font-semibold text-destructive">{tx('Access Denied')}</h1>
          <p className="mt-2 text-sm text-muted-foreground">{tx('You do not have permission to create partners.')}</p>
        </div>
      </div>
    );
  }

  return (
    <div className="space-y-5 px-2 md:px-4 py-3 mx-auto">
      <nav className="flex items-center gap-1.5 text-sm text-muted-foreground">
        <button onClick={() => navigate(`/${plural}`)} className="hover:text-foreground transition-colors">
          {isCustomer ? tx('Customers') : tx('Suppliers')}
        </button>
        <ChevronRight className="h-3.5 w-3.5" />
        <span className="text-foreground font-medium">{tx('New')}</span>
      </nav>
      <PartnerCreateForm
        partnerType={partnerType}
        withOpeningBalance
        onCreated={(created) => navigate(`/${plural}/${created.id}`, { replace: true })}
        onCancel={() => navigate(`/${plural}`)}
      />
    </div>
  );
}

/**
 * The new customer / supplier form (header, overview, contacts, addresses, sales config, accounting). Used by the
 * full page and by {@link PartnerCreateDialog}, so both create partners the same way.
 */
export function PartnerCreateForm({ partnerType, onCreated, onCancel, withOpeningBalance = false }: {
  partnerType: 'customer' | 'supplier';
  onCreated: (created: CreatedPartner) => void;
  onCancel: () => void;
  /** Also ask what was open before the company started here (ADR-S108); not where somebody is only added on the way. */
  withOpeningBalance?: boolean;
}) {
  const create = useCreatePartner();
  const updateProfile = useUpdatePartnerProfile();
  const isCustomer = partnerType === 'customer';
  const [general, setGeneral] = useState<GeneralValues>({ ...EMPTY_GENERAL, isCompany: !isCustomer });
  const [profile, setProfile] = useState<PartnerProfile>(EMPTY_PROFILE);
  const [contacts, setContacts] = useState<PartnerContact[]>([]);
  const [addresses, setAddresses] = useState<AddressDraft[]>([]);
  const [tab, setTab] = useState('overview');
  const [nameError, setNameError] = useState(false);
  // The customer or supplier is saved and the opening balance is not.
  const [unfinished, setUnfinished] = useState<{ partner: CreatedPartner; error: string }>();
  const opening = useOpeningBalanceStep(withOpeningBalance, {
    whose: partnerType, id: unfinished?.partner.id, name: general.name, receivableAccountId: profile.receivableAccountId, payableAccountId: profile.payableAccountId,
  });
  // Busy from the click on, not only while a request runs: a second click would save the same customer again.
  const working = useRef(false);
  const [saving, setSaving] = useState(false);

  const finish = async (partner: CreatedPartner) => {
    const error = opening.wanted ? await opening.save(partner.id) : undefined;
    if (error) setUnfinished({ partner, error });
    else onCreated(partner);
  };

  // Local contacts behave like the API: one primary at a time.
  const addContact = (c: ContactInput) => {
    const row: PartnerContact = {
      id: newKey(), firstName: c.firstName ?? '', lastName: c.lastName ?? null, position: c.position ?? null,
      email: c.email ?? null, phone: c.phone ?? null, isPrimary: !!c.isPrimary, isActive: true,
    };
    setContacts((cs) => [...(row.isPrimary ? cs.map((x) => ({ ...x, isPrimary: false })) : cs), row]);
  };
  const updateContact = (id: string, c: ContactInput) => {
    if (c.isActive === false && contacts.find((x) => x.id === id)?.isPrimary) {
      throw new Error(tx('A primary contact cannot be deactivated'));
    }
    setContacts((cs) => cs.map((x) => {
      if (x.id === id) return { ...x, ...c } as PartnerContact;
      return c.isPrimary ? { ...x, isPrimary: false } : x;
    }));
  };

  const onSave = async () => {
    if (working.current) return;
    working.current = true;
    setSaving(true);
    try {
      await save();
    } finally {
      working.current = false;
      setSaving(false);
    }
  };

  const save = async () => {
    if (!general.name.trim()) {
      setNameError(true);
      notify.error(tx('Name is required'));
      return;
    }
    if (general.email.trim() && !/^\S+@\S+\.\S+$/.test(general.email.trim())) {
      setTab('overview');
      notify.error(tx('Invalid email'));
      return;
    }
    if (isCustomer) {
      try {
        const dups = (await api.get<Array<{ code: string; name: string }>>('/sales/customers/duplicates', { params: { name: general.name, email: general.email || undefined, phone: general.phone || undefined } })).data;
        if (dups.length && !confirm(`${tx('Possible duplicate')}: ${dups.map((d) => `${d.code} ${d.name}`).join(', ')}. ${tx('Create anyway?')}`)) return;
      } catch { /* the check is advisory: a user without access still creates */ }
    } else {
      // SUPP-1: the same supplier entered twice splits its bills, payments and AP balance across two records
      try {
        const name = general.name.trim().toLowerCase();
        const email = general.email.trim().toLowerCase();
        const tin = (general.taxNumber ?? '').trim().toLowerCase();
        const terms = [general.name.trim(), tin].filter(Boolean);
        const found = (await Promise.all(terms.map((search) => api.get<{ data: Array<{ id: string; code: string; name: string; email: string | null; taxNumber: string | null }> }>(
          '/partners', { params: { type: 'supplier', search, pageSize: 10 } }).then((r) => r.data.data)))).flat();
        const dups = [...new Map(found.filter((p) => p.name.trim().toLowerCase() === name
          || (!!email && p.email?.trim().toLowerCase() === email)
          || (!!tin && p.taxNumber?.trim().toLowerCase() === tin)).map((p) => [p.id, p])).values()];
        if (dups.length && !confirm(`${tx('Possible duplicate')}: ${dups.map((d) => `${d.code} ${d.name}`).join(', ')}. ${tx('Create anyway?')}`)) return;
      } catch { /* advisory only */ }
    }
    if (opening.wanted) {
      const problem = await opening.check();
      if (problem) {
        setTab('overview');
        notify.error(tx('Check the opening balance'), problem);
        return;
      }
    }
    const clean = cleanProfile(profile);
    const body: Record<string, unknown> = {
      ...generalPayload(general),
      isCustomer,
      isSupplier: !isCustomer,
      paymentTermId: clean.paymentTermId,
    };
    if (contacts.length) {
      body.contacts = contacts.map(({ firstName, lastName, position, email, phone, isPrimary }) =>
        ({ firstName, lastName, position, email, phone, isPrimary }));
    }
    const addr = addresses.filter((a) => a.line1.trim());
    if (addr.length) {
      body.addresses = addr.map((a, i) => ({
        type: a.type, line1: a.line1.trim(), line2: a.line2.trim() || null, city: a.city.trim() || null,
        state: a.state.trim() || null, postalCode: a.postalCode.trim() || null, country: a.country.trim() || null,
        isPrimary: addr.some((x) => x.isPrimary) ? a.isPrimary : i === 0,
      }));
    }
    try {
      const created = await create.mutateAsync(body as any);
      const extra: Partial<PartnerProfile> = {};
      (Object.keys(EMPTY_PROFILE) as (keyof PartnerProfile)[]).forEach((k) => {
        if (k !== 'paymentTermId' && JSON.stringify(clean[k]) !== JSON.stringify(EMPTY_PROFILE[k])) {
          (extra as Record<string, unknown>)[k] = clean[k];
        }
      });
      let refused: string | undefined;
      if (Object.keys(extra).length) {
        try {
          await updateProfile.mutateAsync({ id: created.id, data: extra });
        } catch (e: any) {
          refused = describeApiError(e, tx('Try again.'));
          notify.warning(tx('Partner created, but some settings were not saved'), e?.response?.data?.message ?? e?.message);
        }
      }
      notify.success(isCustomer ? tx('Customer created') : tx('Supplier created'));
      const primary = addr.find((a) => a.isPrimary) ?? addr[0];
      const partner: CreatedPartner = {
        id: created.id,
        name: created.name ?? general.name.trim(),
        email: general.email.trim() || null,
        phone: general.phone.trim() || null,
        address: primary ? [primary.line1, primary.line2, primary.city, primary.state, primary.country]
          .map((x) => x.trim()).filter(Boolean).join(', ') : null,
      };
      // One of those settings is the account an old debt goes to, so the user looks at it before it is posted.
      if (refused && opening.wanted) {
        setUnfinished({ partner, error: `${tx('Some settings were not saved. Check below what would be posted.')} ${refused}` });
      } else {
        await finish(partner);
      }
    } catch (e: any) {
      notify.error(tx('Could not create partner'), e?.response?.data?.message ?? e?.message);
    }
  };

  if (unfinished) {
    return (
      <OpeningBalanceRetry
        name={unfinished.partner.name}
        error={unfinished.error}
        step={opening}
        onRetry={() => void finish(unfinished.partner)}
        onLeave={() => onCreated(unfinished.partner)}
      />
    );
  }

  const Icon = general.isCompany ? Building2 : Users;
  const tabs = [
    { value: 'overview', label: tx('Overview'), icon: FileText },
    { value: 'contacts', label: tx('Contacts'), icon: Users, count: contacts.length },
    { value: 'addresses', label: tx('Addresses'), icon: MapPin, count: addresses.length },
    ...(isCustomer ? [{ value: 'sales-config', label: tx('Sales Config'), icon: SlidersHorizontal }] : []),
    { value: 'accounting', label: tx('Accounting'), icon: Landmark },
  ];

  return (
    <div className="space-y-5">
      <form
        onSubmit={(e) => {
          // A dialog renders in a portal, but React still bubbles its submit to an enclosing form: keep it here.
          e.preventDefault();
          e.stopPropagation();
          void onSave();
        }}
        className="space-y-5"
      >
        <div className="rounded-xl border bg-card px-5 py-4 shadow-sm">
          <div className="flex flex-col gap-4 sm:flex-row sm:items-start sm:justify-between">
            <div className="flex min-w-0 flex-1 items-start gap-4">
              <div className="flex h-12 w-12 flex-shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                <Icon className="h-6 w-6" />
              </div>
              <div className="min-w-0 flex-1 space-y-2">
                <Input
                  autoFocus
                  aria-label={tx('Name')}
                  aria-invalid={nameError}
                  className={`h-10 max-w-xl text-lg font-semibold ${nameError ? 'border-destructive' : ''}`}
                  placeholder={general.isCompany ? tx('e.g. Acme Trading Ltd') : tx('e.g. Jane Doe')}
                  value={general.name}
                  onChange={(e) => { setGeneral({ ...general, name: e.target.value }); setNameError(false); }}
                />
                <div className="flex flex-wrap items-center gap-2">
                  <KindToggle isCompany={general.isCompany} onChange={(v) => setGeneral({ ...general, isCompany: v })} />
                  <Badge variant="outline" className="text-xs">{isCustomer ? tx('Customer') : tx('Supplier')}</Badge>
                </div>
              </div>
            </div>
            <div className="flex flex-shrink-0 gap-2">
              <Button type="button" size="sm" variant="outline" onClick={onCancel}>{tx('Discard')}</Button>
              <Button type="submit" size="sm" disabled={saving}>
                <Save className="mr-1.5 h-4 w-4" /> {saving ? tx('Saving...') : tx('Save')}
              </Button>
            </div>
          </div>
        </div>
      </form>

      <Tabs value={tab} onValueChange={setTab}>
        <div className="overflow-x-auto">
          <TabsList className="bg-muted/50 p-1">
            {tabs.map((t) => (
              <TabsTrigger key={t.value} value={t.value} className="flex items-center gap-1.5 data-[state=active]:bg-background">
                <t.icon className="h-4 w-4" />
                <span>{t.label}</span>
                {'count' in t && t.count ? <span className="rounded-full bg-muted px-1.5 text-[10px] font-semibold">{t.count}</span> : null}
              </TabsTrigger>
            ))}
          </TabsList>
        </div>

        <TabsContent value="overview" className="mt-5">
          <div className="rounded-xl border bg-card p-5">
            <GeneralFields value={general} onChange={(p) => setGeneral({ ...general, ...p })} isCustomer={isCustomer} />
          </div>
          {opening.section && <div className="mt-4 rounded-xl border bg-card p-5">{opening.section}</div>}
        </TabsContent>

        <TabsContent value="contacts" className="mt-5">
          <ContactsTable
            contacts={contacts}
            canEdit
            onAdd={addContact}
            onUpdate={updateContact}
            onDelete={(id) => setContacts((cs) => cs.filter((x) => x.id !== id))}
          />
        </TabsContent>

        <TabsContent value="addresses" className="mt-5">
          <AddressesEditor rows={addresses} onChange={setAddresses} />
        </TabsContent>

        {isCustomer && (
          <TabsContent value="sales-config" className="mt-5">
            <div className="rounded-xl border bg-card p-5">
              <SalesConfigFields value={profile} onChange={(p) => setProfile({ ...profile, ...p })} />
            </div>
          </TabsContent>
        )}

        <TabsContent value="accounting" className="mt-5">
          <div className="rounded-xl border bg-card p-5">
            <AccountingFields value={profile} onChange={(p) => setProfile({ ...profile, ...p })} />
          </div>
        </TabsContent>
      </Tabs>
    </div>
  );
}
