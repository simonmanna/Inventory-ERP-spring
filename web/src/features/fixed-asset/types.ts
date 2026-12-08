export interface AssetCategory {
  id: string;
  name: string;
  description: string | null;
  parentId: string | null;
  depreciationMethod: string;
  defaultUsefulLife: number;
  defaultResidualValue: string;
  /** Declining-balance factor (annual rate = factor / years); default 2. */
  decliningFactor?: string;
  isActive: boolean;
  /** ADR-S103: the category's own GL accounts; absent = the organization's account mappings. */
  assetAccountId?: string | null;
  accumulatedDepreciationAccountId?: string | null;
  depreciationExpenseAccountId?: string | null;
  parent?: AssetCategory | null;
  children?: AssetCategory[];
  _count?: { assets: number };
}

export interface Asset {
  id: string;
  assetCode: string;
  barcode: string | null;
  name: string;
  description: string | null;
  serialNumber: string | null;
  brand: string | null;
  model: string | null;
  manufacturer: string | null;
  categoryId: string | null;
  category?: AssetCategory | null;
  department: string | null;
  branchId: string | null;
  location: string | null;
  assignedToId: string | null;
  assignedToType: string | null;
  purchaseDate: string | null;
  supplierId: string | null;
  invoiceNumber: string | null;
  purchaseCost: string | null;
  currentValue: string | null;
  salvageValue: string;
  usefulLife: number;
  acquisitionMethod: string;
  capitalizedCost: string | null;
  /** Total units over the asset's life (units-of-production depreciation). */
  totalUnits?: string | null;
  /** ADR-S103: on the books (an acquisition, a capitalised project or an opening balance posted it). */
  capitalised?: boolean;
  /** First month depreciation charges (YYYY-MM-DD); absent = the capitalisation date. */
  inServiceDate?: string | null;
  image: string | null;
  status: string;
  notes: string | null;
  createdAt: string;
}

export interface AssetAcquisition {
  id: string;
  assetId: string;
  vendor: string | null;
  vendorId: string | null;
  purchaseOrderId: string | null;
  invoiceId: string | null;
  taxes: string | null;
  freight: string | null;
  installationCost: string | null;
  otherCosts: string | null;
  capitalizedCost: string | null;
  acquisitionDate: string | null;
  notes: string | null;
  currencyId?: string | null;
  exchangeRate?: string | null;
  /** The cost was already posted elsewhere (a supplier bill): the acquisition only records it. */
  costAlreadyPosted?: boolean;
  journalEntryId?: string | null;
}

export interface AssetAssignment {
  id: string;
  assetId: string;
  assignedToId: string | null;
  assignedToType: string | null;
  assignedToName: string | null;
  assignedDate: string;
  returnedDate: string | null;
  conditionBefore: string | null;
  conditionAfter: string | null;
  responsiblePerson: string | null;
  notes: string | null;
}

export interface AssetTransfer {
  id: string;
  assetId: string;
  fromLocation: string | null;
  toLocation: string | null;
  fromBranchId: string | null;
  toBranchId: string | null;
  reason: string | null;
  approvedBy: string | null;
  transferDate: string;
  notes: string | null;
}

export interface AssetDepreciation {
  id: string;
  assetId: string;
  period: string;
  method: string;
  assetCost: string;
  salvageValue: string;
  usefulLife: number;
  depreciationAmount: string;
  accumulatedDepr: string;
  bookValue: string;
  isPosted: boolean;
  journalEntryId: string | null;
  postedAt: string | null;
}


export interface AssetUsage {
  id: string;
  assetId: string;
  period: string;
  units: string;
  notes: string | null;
  createdAt: string;
}

export interface AssetMaintenance {
  id: string;
  assetId: string;
  maintenanceType: string;
  title: string;
  description: string | null;
  technician: string | null;
  vendor: string | null;
  scheduledDate: string | null;
  completedDate: string | null;
  cost: string | null;
  nextMaintenanceDate: string | null;
  status: string;
  notes: string | null;
}

export interface AssetWarranty {
  id: string;
  assetId: string;
  warrantyStart: string;
  warrantyEnd: string;
  vendor: string | null;
  contactPerson: string | null;
  contactPhone: string | null;
  contactEmail: string | null;
  coverage: string | null;
  notes: string | null;
  asset?: { name: string; assetCode: string };
}

export interface AssetDisposal {
  id: string;
  assetId: string;
  disposalMethod: string;
  disposalDate: string;
  disposalValue: string | null;
  bookValueAtDisposal: string | null;
  gainLoss: string | null;
  approvedBy: string | null;
  reason: string | null;
  /** D3: `cash` = proceeds to a bank / cash account; `invoice` = a draft invoice to the buyer. */
  proceedsMode?: 'cash' | 'invoice' | null;
  proceedsAccountId?: string | null;
  buyerId?: string | null;
  taxId?: string | null;
  invoiceId?: string | null;
  journalEntryId?: string | null;
  reversedAt?: string | null;
}

/** ADR-S103: one movement of the asset ledger. */
export interface AssetBookEntry {
  id: string;
  kind: 'capitalisation' | 'cost_adjustment' | 'opening' | 'depreciation' | 'impairment' | 'impairment_reversal' | 'revaluation' | 'disposal' | 'reversal';
  entryDate: string;
  period: string | null;
  gross: string;
  depreciation: string;
  impairment: string;
  surplus: string;
  lossInProfit: string;
  months: number;
  units: string;
  sourceType: string | null;
  sourceId: string | null;
  journalEntryId: string | null;
  entryNumber: string | null;
  reversalOfId: string | null;
  reversedAt: string | null;
  notes: string | null;
}

/** ADR-S103: where the asset stands on the books (`GET /fixed-assets/:id` → `book`). */
export interface AssetBook {
  gross: string;
  accumulatedDepreciation: string;
  accumulatedImpairment: string;
  bookValue: string;
  revaluationSurplus: string;
  monthsDepreciated: number;
  unitsUsed: string;
  depreciatedThrough: string | null;
  capitalised: boolean;
  method: string;
  usefulLifeMonths: number;
  remainingLifeMonths: number;
  nextDueMonth: string | null;
  inServiceDate: string | null;
  entries: AssetBookEntry[];
}

export interface AssetRevaluation {
  id: string;
  assetId: string;
  previousValue: string | null;
  newValue: string;
  revaluationDate: string;
  reason: string | null;
  approvedBy: string | null;
  notes: string | null;
  journalEntryId?: string | null;
  reversedAt?: string | null;
}

export interface AssetRepair {
  id: string;
  assetId: string;
  breakdownDate: string;
  repairDate: string | null;
  description: string | null;
  vendor: string | null;
  sparePartsCost: string | null;
  laborCost: string | null;
  totalCost: string | null;
  downtimeHours: string | null;
  vendorInvoiceRef: string | null;
  status: string | null;
  notes: string | null;
}

export interface AssetInspection {
  id: string;
  assetId: string;
  inspector: string | null;
  inspectionDate: string;
  condition: string | null;
  isWorking: boolean | null;
  isDamaged: boolean | null;
  isMissing: boolean | null;
  requiresRepair: boolean | null;
  notes: string | null;
}

export interface AssetInsurance {
  id: string;
  assetId: string;
  policyNumber: string | null;
  company: string | null;
  premium: string | null;
  coverageAmount: string | null;
  startDate: string | null;
  renewalDate: string | null;
  contactPerson: string | null;
  contactPhone: string | null;
  notes: string | null;
}

export interface AssetCheckInOut {
  id: string;
  assetId: string;
  checkedOutTo: string | null;
  checkedOutToType: string | null;
  checkoutDate: string;
  expectedReturnDate: string | null;
  returnDate: string | null;
  conditionBefore: string | null;
  conditionAfter: string | null;
  notes: string | null;
}

/** `POST /fixed-assets/depreciation/preview`. */
export interface DepreciationPreview {
  period: string;
  amount: string;
  postableAmount: string;
  registerOnlyAssets: number;
  assets: Array<{
    assetId: string;
    assetCode: string;
    name: string;
    method: string;
    amount: string;
    postableAmount: string;
    months: Array<{ period: string; amount: string; units: string | null; accumulatedDepr: string; bookValue: string; postable: boolean }>;
  }>;
  skipped: Array<{ assetId: string; assetCode?: string; name?: string; reason: string }>;
}

/** `POST /fixed-assets/depreciation/run`. */
export interface DepreciationRunResult {
  period: string;
  postEntries: boolean;
  entries: AssetDepreciation[];
  skipped: Array<{ assetId: string; reason: string }>;
  postedAmount: string;
  draftAmount: string;
}

/** One row of a go-live import file (`POST /fixed-assets/import/preview`). */
export interface AssetImportRow {
  assetCode?: string;
  name?: string;
  category?: string;
  cost?: number;
  accumulatedDepreciation?: number;
  inServiceDate?: string;
  usefulLife?: number;
  salvageValue?: number;
  monthsUsed?: number;
  totalUnits?: number;
  unitsUsed?: number;
  serialNumber?: string;
  location?: string;
  branchId?: string;
  description?: string;
}

export interface AssetImportPreview {
  valid: boolean;
  errors: string[];
  openingDate: string;
  depreciatedThrough: string;
  costAlreadyPosted: boolean;
  previewToken: string;
  rows: Array<{
    line: number;
    assetCode: string | null;
    name: string | null;
    categoryId: string | null;
    categoryName: string | null;
    cost: string | null;
    accumulatedDepreciation: string | null;
    bookValue: string | null;
    inServiceDate: string | null;
    usefulLife: number | null;
    monthsUsed: number | null;
    salvageValue: string | null;
    errors: string[];
  }>;
  totals: Record<string, string | number>;
  journal: Array<{ accountId: string; accountCode: string; accountName: string; branchId: string | null; debit: string; credit: string }>;
}

export interface AssetImportBatch {
  id: string;
  assets: number;
  openingDate: string | null;
  depreciatedThrough: string | null;
  journalEntryId: string | null;
  entryNumber: string | null;
  cost: string;
  accumulatedDepreciation: string;
  createdAt: string;
  reversed: boolean;
}
