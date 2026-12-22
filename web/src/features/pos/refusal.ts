/**
 * Did the server turn a money request down without booking anything? It says so itself (`safeToRetry`) once it has begun
 * to work on the request. The checks before that (sign-in, licence, permission, too many requests) do not say it, and a
 * request they stopped was never carried out: that holds for the first attempt. After an attempt without an answer they
 * prove nothing about that one. A conflict, a server error or no answer leaves the outcome open.
 */
const STOPPED_AT_THE_DOOR = new Set([401, 402, 403, 429]);

export function nothingBooked(error: any, firstAttempt: boolean): boolean {
  const response = error?.response;
  return !!response?.data?.safeToRetry || (firstAttempt && STOPPED_AT_THE_DOOR.has(response?.status));
}
