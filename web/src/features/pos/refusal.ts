import { tx } from '@/lib/i18n/tx';
import { isRecordedOffline } from './pos-ops';

/**
 * Did the server turn a money request down without booking anything? It says so itself (`safeToRetry`) once it has begun
 * to work on the request. The checks before that (sign-in, licence, permission, too many requests) do not say it, and a
 * request they stopped, or that never left the device, was not carried out: that holds for the first attempt. After an
 * attempt without an answer they prove nothing about that one. A conflict, a server error or no answer leaves the outcome open.
 */
const STOPPED_AT_THE_DOOR = new Set([401, 402, 403, 429]);

export function nothingBooked(error: any, firstAttempt: boolean): boolean {
  const response = error?.response;
  return !!response?.data?.safeToRetry
    || (firstAttempt && (error?.needsConnection === true || STOPPED_AT_THE_DOOR.has(response?.status)));
}

/**
 * The payment is safe on this device and goes out again by itself: it was recorded offline, or it was sent and got no
 * answer. Only then may a till finish the sale. Every other failure has left nothing behind, also one without an answer:
 * the order could not be saved first, a manager's PIN could not be checked, the device is full.
 */
export function keptOnDevice(error: any): boolean {
  return isRecordedOffline(error) || error?.keptOnDevice === true;
}

/** The server is still working on an earlier attempt of the same request: its result comes with the next one. */
export function stillRunning(error: any): boolean {
  const { status, data } = error?.response ?? {};
  return status === 409 && (data?.code === 'OPERATION_PENDING' || /being processed concurrently/i.test(String(data?.message ?? '')));
}

/** Whether the payment was booked is open. It is asked for again by itself (`PendingSaleRecovery`), and its receipt opens then. */
export const stillConfirming = (): Error =>
  new Error(tx('A payment is still being confirmed. Its cart stays until the server answers — do not ring it up again.'));

/** A refusal by the device itself, in the shape of a server's: the till keeps the cart and shows the reason. */
export function refusedHere(message: string): Error {
  return Object.assign(new Error(message), { response: { status: 409, data: { statusCode: 409, message } } });
}
