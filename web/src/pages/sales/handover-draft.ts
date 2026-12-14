import { api } from '@/lib/api';

/** Editable handover (delivery & fulfilment) fields, shared by the live tab and the new-document draft. */
export type HandoverForm = {
  method: 'pickup' | 'delivery' | 'transfer' | 'courier'; locationId: string; address: string; contactName: string; contactPhone: string;
  scheduledDate: string; driver: string; vehicle: string; receivedBy: string; notes: string;
  /** Site details of a delivery: GPS pin / landmark, loading site, full or partial delivery, offloading equipment. */
  landmark: string; loadingSite: string; deliveryScope: '' | 'full' | 'partial'; offloadingEquipment: '' | 'yes' | 'no';
  /** Sales orders only: GPS pin, offloading point, destination warehouse (transfer) and courier company. */
  gpsCoordinates?: string; offloadingSite?: string; destinationLocationId?: string; courierName?: string;
  /** Date the goods must reach the customer by (yyyy-MM-dd). */
  deadline?: string;
};

/** Delivery-only fields: dropped when the customer collects. */
export const DELIVERY_ONLY: Array<keyof HandoverForm> = ['driver', 'vehicle', 'address', 'landmark', 'offloadingEquipment'];

export const emptyHandover = (method: HandoverForm['method'] = 'pickup'): HandoverForm => ({
  method, locationId: '', address: '', contactName: '', contactPhone: '', scheduledDate: '', driver: '', vehicle: '',
  receivedBy: '', notes: '', landmark: '', loadingSite: '', deliveryScope: '', offloadingEquipment: '',
});

/** The form values of a saved handover (`GET …/handover`), e.g. to show the delivery details of a sale again. */
export function handoverFromSaved(h: Record<string, unknown>): HandoverForm {
  const f = emptyHandover((h.method as HandoverForm['method']) ?? 'pickup');
  for (const k of [...Object.keys(f), 'gpsCoordinates', 'offloadingSite', 'destinationLocationId', 'courierName', 'deadline'] as Array<keyof HandoverForm>) {
    if (k === 'method') continue;
    const v = h[k] == null ? '' : String(h[k]);
    (f as Record<string, string>)[k] = k === 'scheduledDate' || k === 'deadline' ? v.slice(0, 10) : v;
  }
  return f;
}

/**
 * The request body of the delivery details. Only filled fields are sent, so the server keeps its defaults (customer
 * name / phone) for the rest.
 */
export function handoverDraftBody(f: HandoverForm): Record<string, unknown> {
  const body: Record<string, unknown> = { method: f.method };
  (Object.keys(f) as Array<keyof HandoverForm>).forEach((k) => {
    if (k === 'method' || !f[k]) return;
    if (f.method === 'pickup' && DELIVERY_ONLY.includes(k)) return;
    body[k] = f[k];
  });
  return body;
}

/** Save the delivery details captured on a new order / invoice once the document exists. Status stays pending. */
export async function saveHandoverDraft(path: string, f: HandoverForm) {
  await api.patch(path, handoverDraftBody(f));
}
