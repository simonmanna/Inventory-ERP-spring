// R-series retail line dialogs: serial capture for serial-tracked products and the price override (price + reason).
import React, { useEffect, useRef, useState } from 'react';
import { Barcode, StickyNote, Tag } from 'lucide-react';
import { Dialog, DialogContent, DialogHeader, DialogTitle, DialogDescription, DialogFooter } from '@/components/ui/dialog';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { tx } from '@/lib/i18n/tx';

interface SerialProps {
  /** The line to capture serials for; null closes the dialog. */
  request: { name: string; count: number; required: boolean; existing?: string[] } | null;
  onDone: (serials: string[]) => void;
  /** Skip (prompt mode only) or cancel (required mode: the units are not added). */
  onCancel: () => void;
}

/** One serial per unit: scan or type each, Enter moves to the next. */
export const SerialCaptureDialog: React.FC<SerialProps> = ({ request, onDone, onCancel }) => {
  const [serials, setSerials] = useState<string[]>([]);
  const [value, setValue] = useState('');
  const [err, setErr] = useState<string | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => { setSerials([]); setValue(''); setErr(null); }, [request]);

  if (!request) return null;
  const remaining = request.count - serials.length;

  const add = () => {
    const v = value.trim();
    if (!v) return;
    if (serials.includes(v) || request.existing?.includes(v)) { setErr(tx('Serial {{v}} is already on this sale', { v })); return; }
    const next = [...serials, v];
    setSerials(next); setValue(''); setErr(null);
    if (next.length >= request.count) onDone(next);
    else inputRef.current?.focus();
  };

  return (
    <Dialog open onOpenChange={(o) => !o && onCancel()}>
      <DialogContent className="sm:max-w-[420px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><Barcode className="h-4 w-4" /> {tx('Serial numbers')}</DialogTitle>
          <DialogDescription>
            {tx('Scan the serial of each unit of {{name}} ({{n}} left).', { name: request.name, n: remaining })}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-2">
          <Label htmlFor="serial-input">{tx('Serial')} {serials.length + 1} / {request.count}</Label>
          <Input
            id="serial-input" ref={inputRef} autoFocus value={value} className="font-mono"
            onChange={(e) => setValue(e.target.value)}
            onKeyDown={(e) => { if (e.key === 'Enter' || e.key === 'Tab') { e.preventDefault(); add(); } }}
          />
          {serials.length ? <div className="text-xs font-mono text-slate-600 break-all">{serials.join(', ')}</div> : null}
          {err ? <p className="text-sm text-rose-600">{err}</p> : null}
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={onCancel}>
            {request.required ? tx('Cancel') : tx('Skip')}
          </Button>
          {!request.required && serials.length > 0 ? (
            <Button variant="outline" onClick={() => onDone(serials)}>{tx('Keep these')}</Button>
          ) : null}
          <Button onClick={add} disabled={!value.trim()}>{tx('Add serial')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};

/** A note on a cart line, printed on the receipt. */
export const LineNoteDialog: React.FC<{
  line: { lineId: string; name: string; note?: string } | null;
  onClose: () => void;
  onApply: (lineId: string, note: string) => void;
}> = ({ line, onClose, onApply }) => {
  const [note, setNote] = useState('');
  useEffect(() => { setNote(line?.note ?? ''); }, [line]);
  if (!line) return null;
  const save = () => { onApply(line.lineId, note.trim()); onClose(); };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[420px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><StickyNote className="h-4 w-4 text-amber-600" /> {tx('Note')}</DialogTitle>
          <DialogDescription>{line.name}</DialogDescription>
        </DialogHeader>
        <Input autoFocus maxLength={200} value={note} aria-label={tx('Note')} onChange={(e) => setNote(e.target.value)}
          onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); save(); } }} />
        <DialogFooter>
          <Button variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
          <Button onClick={save}>{tx('Save')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};

const priceReasons = () => [tx('Damaged item'), tx('Price match'), tx('Shelf price differs'), tx('Clearance')];

interface PriceProps {
  line: { lineId: string; name: string; unitPrice: number } | null;
  onClose: () => void;
  onApply: (lineId: string, price: number, reason: string) => void;
}

/** Override one line's unit price; a reason is always required (the server may ask a manager to approve). */
export const PriceOverrideDialog: React.FC<PriceProps> = ({ line, onClose, onApply }) => {
  const [price, setPrice] = useState('');
  const [reason, setReason] = useState('');
  useEffect(() => { setPrice(line ? String(line.unitPrice) : ''); setReason(''); }, [line]);
  if (!line) return null;
  const num = Number(price);
  const valid = price.trim() !== '' && Number.isFinite(num) && num >= 0 && reason.trim().length > 0;
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent className="sm:max-w-[420px]">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2"><Tag className="h-4 w-4" /> {tx('Change price')}</DialogTitle>
          <DialogDescription>{tx('New unit price for {{name}}. A reason is required.', { name: line.name })}</DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <div>
            <Label htmlFor="override-price">{tx('Unit price')}</Label>
            <Input id="override-price" type="number" min={0} autoFocus value={price} className="text-right font-mono"
              onChange={(e) => setPrice(e.target.value)} />
          </div>
          <div>
            <Label htmlFor="override-reason">{tx('Reason')}</Label>
            <div className="flex flex-wrap gap-1.5 mb-1.5">
              {priceReasons().map((r) => (
                <button key={r} type="button" className="rounded-full border px-2.5 py-1 text-xs hover:bg-slate-50"
                  onClick={() => setReason(r)}>{r}</button>
              ))}
            </div>
            <Input id="override-reason" value={reason} maxLength={200} onChange={(e) => setReason(e.target.value)}
              onKeyDown={(e) => { if (e.key === 'Enter' && valid) onApply(line.lineId, num, reason.trim()); }} />
          </div>
        </div>
        <DialogFooter>
          <Button variant="ghost" onClick={onClose}>{tx('Cancel')}</Button>
          <Button disabled={!valid} onClick={() => onApply(line.lineId, num, reason.trim())}>{tx('Apply price')}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
};
