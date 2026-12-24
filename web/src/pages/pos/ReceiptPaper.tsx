import { useRef, useState } from 'react';

/** The least height on the screen (px): a very short bill still looks like a receipt. */
const PAPER_MIN_H = 320;

/**
 * A receipt as it will be printed. The paper is as long as its text; what the window has no room for scrolls, so the
 * buttons under it stay on the screen. It is only looked at and never takes the focus: a scan or a key typed into the
 * frame would not reach the till.
 */
export function ReceiptPaper({ html, title }: { html: string; title: string }) {
  const frame = useRef<HTMLIFrameElement>(null);
  const [height, setHeight] = useState(PAPER_MIN_H);
  const fit = () => {
    const text = frame.current?.contentDocument?.body?.scrollHeight ?? 0;
    if (text > 0) setHeight(Math.max(PAPER_MIN_H, Math.ceil(text) + 2));
  };
  return (
    <div className="flex min-h-0 justify-center overflow-y-auto bg-slate-200 p-4">
      <iframe ref={frame} srcDoc={html} title={title} tabIndex={-1} onLoad={fit}
        className="pointer-events-none shrink-0 bg-white shadow-md" style={{ width: 340, height }} />
    </div>
  );
}
