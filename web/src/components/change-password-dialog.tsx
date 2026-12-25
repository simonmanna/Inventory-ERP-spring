import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { api, wasNotified } from '@/lib/api';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';
import { useAuthStore } from '@/stores/auth.store';

interface Props {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  /** Sends the change and says so when it went through; a refusal is shown here and keeps the window open. */
  save: (input: { currentPassword: string; newPassword: string }) => Promise<unknown>;
}

/** The own password: one window for the user menu, the settings page and the till. */
export function ChangePasswordDialog({ open, onOpenChange, save }: Props) {
  const [currentPassword, setCurrentPassword] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [saving, setSaving] = useState(false);

  const handleOpenChange = (v: boolean) => {
    if (!v) { setCurrentPassword(''); setNewPassword(''); setConfirmPassword(''); }
    onOpenChange(v);
  };

  const mismatch = newPassword !== confirmPassword;
  const canSubmit = currentPassword.length >= 1 && newPassword.length >= 8 && !mismatch && !saving;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!canSubmit) return;
    setSaving(true);
    try {
      await save({ currentPassword, newPassword });
      handleOpenChange(false);
    } catch (e: any) {
      if (!wasNotified(e)) notify.error(e?.response?.data?.message ?? tx('Could not change the password'));
    } finally {
      setSaving(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{tx('Change Password')}</DialogTitle>
          <DialogDescription>{tx('Confirm with your current login password, then set a new one. Changing it signs other devices out.')}</DialogDescription>
        </DialogHeader>
        <form onSubmit={submit} className="space-y-4">
          <div className="space-y-3">
            <div className="space-y-1.5">
              <Label htmlFor="currentPassword">{tx('Current password')}</Label>
              <Input
                id="currentPassword"
                type="password"
                autoComplete="current-password"
                value={currentPassword}
                onChange={(e) => setCurrentPassword(e.target.value)}
                placeholder={tx('Your login password')}
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="newPassword">{tx('New password')}</Label>
              <Input
                id="newPassword"
                type="password"
                autoComplete="new-password"
                value={newPassword}
                onChange={(e) => setNewPassword(e.target.value)}
                placeholder={tx('At least 8 characters')}
              />
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="confirmPassword">{tx('Confirm password')}</Label>
              <Input
                id="confirmPassword"
                type="password"
                autoComplete="new-password"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                placeholder={tx('Re-enter new password')}
              />
              {mismatch && confirmPassword.length > 0 && (
                <p className="text-xs text-destructive">{tx('Passwords do not match')}</p>
              )}
            </div>
          </div>
          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => handleOpenChange(false)}>{tx('Cancel')}</Button>
            <Button type="submit" disabled={!canSubmit}>{saving ? tx('Saving…') : tx('Change Password')}</Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

/**
 * The password of the login whose name the user menu shows, also while a colleague is signed in at the till with a PIN.
 * The change ends every session of the login, this one too, so it asks to sign in again.
 */
export function OwnPasswordDialog({ open, onOpenChange }: Omit<Props, 'save'>) {
  const clear = useAuthStore((s) => s.clear);
  const navigate = useNavigate();
  return (
    <ChangePasswordDialog
      open={open}
      onOpenChange={onOpenChange}
      save={async (input) => {
        await api.post('/auth/change-password', input, { headers: { 'X-Pos-User': false } });
        notify.success(tx('Password changed — please sign in again'));
        clear();
        navigate('/login', { replace: true });
      }}
    />
  );
}
