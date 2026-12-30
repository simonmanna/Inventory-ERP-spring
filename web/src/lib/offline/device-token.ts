/**
 * The token of this registered till, for the requests that show the server which device they come from. The engine keeps it
 * encrypted and reads it slowly; a request cannot wait for that, so the last one read stands here, in memory only.
 */
let token: string | null = null;

export const holdDeviceToken = (value: string | null | undefined): void => { token = value ?? null; };
export const heldDeviceToken = (): string | null => token;

/** Whether a request shows it: the writes of the till. */
export const showsDevice = (method: string, url: string): boolean =>
  ['post', 'put', 'patch', 'delete'].includes(method) && /^\/?pos\//.test(url);
