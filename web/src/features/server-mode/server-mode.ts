export interface ServerMode {
  readOnly: boolean;
  dataAsOf: string | null;
}

/** From this age on the figures are called old (the server's own limit, ADR-S118). */
const BEHIND_MS = 15 * 60_000;

export function isBehind(mode: ServerMode, now = Date.now()): boolean {
  return !mode.dataAsOf || now - Date.parse(mode.dataAsOf) > BEHIND_MS;
}
