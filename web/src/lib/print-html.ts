/**
 * Print an HTML document by itself, through a hidden frame, so the page around it stays out of the print. The page is made
 * as long as its content: one ticket, one cut. (`size: 80mm auto` is not valid CSS and left the length to the driver.)
 *
 * Answers false when the browser cannot do it.
 */
export function printHtml(html: string): Promise<boolean> {
  return new Promise((resolve) => {
    const frame = document.createElement('iframe');
    frame.style.cssText = 'position:fixed;right:0;bottom:0;width:80mm;height:0;border:0;visibility:hidden';
    frame.onload = () => {
      try {
        const doc = frame.contentDocument;
        if (!doc?.body || !frame.contentWindow) throw new Error('no document');
        const mm = Math.max(40, Math.ceil((doc.body.scrollHeight * 25.4) / 96) + 4);
        const style = doc.createElement('style');
        style.textContent = `@page { size:72mm ${mm}mm; margin:0; }`;
        doc.head.appendChild(style);
        frame.contentWindow.focus();
        frame.contentWindow.print();
        window.focus(); // the page hears the keyboard again: at a till the next thing is a scan
        resolve(true);
      } catch {
        resolve(false);
      }
      setTimeout(() => frame.remove(), 60_000);
    };
    frame.srcdoc = html;
    document.body.appendChild(frame);
  });
}
