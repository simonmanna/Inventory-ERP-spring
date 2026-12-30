import { useState } from 'react';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { usePosChangePin } from '@/features/pos/api';
import { wasNotified } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';

interface Props {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

export function PosChangePinDialog({ open, onOpenChange }: Props) {
  const [currentPin, setCurrentPin] = useState('');
  const [newPin, setNewPin] = useState('');
  const changePin = usePosChangePin();

  const reset = () => { setCurrentPin(''); setNewPin(''); };

  const handleOpenChange = (v: boolean) => {
    if (!v) reset();
    onOpenChange(v);
  };

  const canSubmit = currentPin.length >= 4 && newPin.length >= 4 && currentPin !== newPin;

  const handleSubmit = async () => {
    try {
      await changePin.mutateAsync({ currentPin, newPin });
      notify.success(tx('PIN changed'));
      reset();
      onOpenChange(false);
    } catch (e: any) {
      if (!wasNotified(e)) notify.error(e?.response?.data?.message ?? tx('Failed'));
    }
  };

  return (
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{tx('Change PIN')}</DialogTitle>
          <DialogDescription>{tx('Enter your current PIN and choose a new 4-8 digit PIN for the terminal.')}</DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <div className="space-y-1.5">
            <Label htmlFor="currentPin">{tx('Current PIN')}</Label>
            <Input
              id="currentPin"
              type="password"
              autoComplete="one-time-code"
              inputMode="numeric"
              maxLength={8}
              value={currentPin}
              onChange={(e) => setCurrentPin(e.target.value.replace(/\D/g, '').slice(0, 8))}
              placeholder={tx('4-8 digits')}
            />
          </div>
          <div className="space-y-1.5">
            <Label htmlFor="newPin">{tx('New PIN')}</Label>
            <Input
              id="newPin"
              type="password"
              autoComplete="one-time-code"
              inputMode="numeric"
              maxLength={8}
              value={newPin}
              onChange={(e) => setNewPin(e.target.value.replace(/\D/g, '').slice(0, 8))}
              placeholder={tx('4-8 digits')}
            />
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={() => handleOpenChange(false)}>{tx('Cancel')}</Button>
          <Button onClick={handleSubmit} disabled={!canSubmit || changePin.isPending}>
            {changePin.isPending ? tx('Saving…') : tx('Change PIN')}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
