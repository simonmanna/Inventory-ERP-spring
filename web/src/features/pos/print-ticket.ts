import { toast } from 'sonner';
import { printHtml } from '@/lib/print-html';
import { tx } from '@/lib/i18n/tx';

/** The server's answer to a print request. `html` is the paper itself, sent along when the server did not print it. */
export interface PrintAnswer { ok?: boolean; backend?: string; message?: string; html?: string }

/** The ticket came out of the shop's network printer. `console`: the server has no printer, it only wrote a log line. */
export const printedByServer = (a: PrintAnswer | null | undefined): boolean => !!a && a.ok !== false && a.backend !== 'console';

/** The server prints an original once; after that it is a copy, which a manager asks for. */
export const isAlreadyPrinted = (e: any): boolean =>
  e?.response?.status === 403 && /already printed/i.test(String(e?.response?.data?.message ?? ''));

/** The same paper marked as a copy, the way the server marks its own reprints. */
export const asCopy = (html: string): string => html.replace('<body>', '<body>*** REPRINT COPY ***<br>');

/**
 * Ends a print request with paper. Where the server has no printer (it runs in the cloud and the printer hangs on this
 * computer), or its printer does not answer, the browser prints the same ticket here. Null when nothing was printed.
 */
export async function finishPrint(answer: PrintAnswer | null | undefined, html?: string, failed?: string): Promise<'server' | 'here' | null> {
  if (printedByServer(answer)) return 'server';
  const paper = answer?.html || html;
  if (!paper || !(await printHtml(paper))) {
    toast.error(failed ?? tx('This browser could not print. Download the receipt and print it from there.'));
    return null;
  }
  if (answer?.ok === false) toast.warning(tx('The receipt printer does not answer, so this computer prints the receipt.'));
  return 'here';
}
