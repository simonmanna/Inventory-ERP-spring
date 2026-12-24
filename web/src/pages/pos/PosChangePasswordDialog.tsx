import { ChangePasswordDialog } from '@/components/change-password-dialog';
import { usePosChangePassword } from '@/features/pos/api';
import { tx } from '@/lib/i18n/tx';
import { notify } from '@/lib/notify';

interface Props {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

export function PosChangePasswordDialog({ open, onOpenChange }: Props) {
  const changePassword = usePosChangePassword();
  return (
    <ChangePasswordDialog
      open={open}
      onOpenChange={onOpenChange}
      save={async (input) => {
        await changePassword.mutateAsync(input);
        notify.success(tx('Password changed'));
      }}
    />
  );
}
