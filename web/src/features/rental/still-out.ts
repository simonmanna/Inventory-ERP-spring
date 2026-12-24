import type { RentalReturn } from './api';

/**
 * What is still with the customer on one agreement line, as the server counts it: the quantity handed out less what
 * physically came back. A unit reported missing is still out, so it can come back later.
 */
export function stillOut(line: { id: string; quantity: number | string }, returns: Pick<RentalReturn, 'lines'>[]): number {
  const out = Number(line.quantity) || 1;
  const back = returns.flatMap((r) => r.lines).filter((l) => l.agreementLineId === line.id && !l.isMissing)
    .reduce((sum, l) => sum + Math.max(0, Number(l.quantity) - Number(l.quantityMissing || 0)), 0);
  return Math.max(0, out - back);
}
