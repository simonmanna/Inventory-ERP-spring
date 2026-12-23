/** IIP E1 — a product's serial numbers and the "where is serial X" lookup (GET /inventory/.../serials). */
import { useQuery } from '@tanstack/react-query';
import { api } from '@/lib/api';

export interface SerialMovement {
  id: string;
  ledgerCode: string;
  type: string;
  quantityChange: string | number;
  unitCost: string | number | null;
  referenceType: string | null;
  referenceId: string | null;
  notes: string | null;
  createdAt: string;
  locationCode: string | null;
  locationName: string | null;
}

export interface SerialRow {
  id: string;
  serialNumber: string;
  status: 'in_stock' | 'issued' | 'returned' | 'scrapped';
  productId: string;
  variantId: string | null;
  product: { id: string; code: string; name: string };
  locationId: string;
  location: { id: string; code: string | null; name: string | null };
  batch: { id: string; batchNumber: string; expiryDate: string | null } | null;
  unitCost: string | number | null;
  receivedAt: string;
  issuedAt: string | null;
  receiptRef: string | null;
  issueRef: string | null;
  movements?: SerialMovement[];
}

export function useProductSerials(productId: string | undefined, status?: string, locationId?: string) {
  return useQuery<SerialRow[]>({
    queryKey: ['inventory-serials', productId, status ?? '', locationId ?? ''],
    queryFn: async () => (await api.get(`/inventory/items/${productId}/serials`,
      { params: { ...(status ? { status } : {}), ...(locationId ? { locationId } : {}) } })).data,
    enabled: !!productId,
  });
}

export function useSerialLookup(serial: string) {
  return useQuery<SerialRow[]>({
    queryKey: ['inventory-serial-lookup', serial],
    queryFn: async () => (await api.get('/inventory/serials/lookup', { params: { serial } })).data,
    enabled: serial.trim().length > 0,
  });
}

export const SERIAL_STATUS_LABEL: Record<SerialRow['status'], string> = {
  in_stock: 'In stock',
  issued: 'Issued',
  returned: 'Returned',
  scrapped: 'Scrapped',
};
