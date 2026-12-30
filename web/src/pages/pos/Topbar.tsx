import React, { useState } from 'react';
import {
  Search,
  Maximize2,
  Minimize2,
  LogOut,
  PowerOff,
  User as UserIcon,
  LayoutGrid,
  ClipboardList,
  PowerCircle,
  PanelLeft,
  PanelLeftClose,
  AlertTriangle,
  Loader2,
  LockKeyhole,
  KeyRound,
  Store,
} from 'lucide-react';
import { useQuery } from '@tanstack/react-query';
import { Camera, ChevronDown } from 'lucide-react';
import { OwnPasswordDialog } from '@/components/change-password-dialog';
import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import { useAuthStore } from '@/stores/auth.store';
import { useSidebarStore } from '@/lib/sidebar.store';
import { api } from '@/lib/api';
import { notify } from '@/lib/notify';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import type { CashSession } from './types';
import { tillUserCan } from './api';
import { PosChangePasswordDialog } from './PosChangePasswordDialog';
import { PosChangePinDialog } from './PosChangePinDialog';
import { UserSwitcher } from './UserSwitcher';
import { LanguageSwitcher } from '@/components/language-switcher';
import { useTranslation } from 'react-i18next';
import { tx } from '@/lib/i18n/tx';

interface Props {
  search: string;
  onSearch: (v: string) => void;
  /** Retail: the search box element (scanner focus) and its key handler (Enter = scan the box text). */
  searchRef?: React.Ref<HTMLInputElement>;
  onSearchKeyDown?: React.KeyboardEventHandler<HTMLInputElement>;
  searchPlaceholder?: string;
  /** Retail: open / close the camera barcode scanner (hidden when the browser cannot scan with a camera). */
  onCameraScan?: () => void;
  cameraScanActive?: boolean;
  /** Retail: the Scanner device menu, shown next to the search box. */
  scannerSlot?: React.ReactNode;
  onOpenShift: () => void;
  onCloseShift: () => void;
  onOpenTableSelector?: () => void;
  activeTableLabel?: string | null;
  staffName?: string;
  staffRole?: string;
  session: CashSession | null;
  /** The server has not said yet whether a shift is open: neither "Open shift" nor "Close shift" is offered. */
  shiftPending?: boolean;
  fullscreen: boolean;
  onToggleFullscreen: () => void;
  onLogout: () => void;
  onUserChanged: () => void;
  onOpenHeldOrders?: () => void;
  /** Odoo-style Orders panel opener + live count for the nav badge. */
  onOpenOrders?: () => void;
  ordersCount?: number;
  /** Dine-in: show the table-selector button; takeaway/delivery: hide it. */
  orderType?: 'dine-in' | 'takeaway' | 'delivery';
  /** Retail: which till this is and who is signed in on it, always in sight. */
  till?: { name: string; person?: string; note?: string; attention?: boolean };
  /** Extra nodes pinned to the right cluster (e.g. the offline indicator). */
  rightExtras?: React.ReactNode;
  /** Logged-in app-level user (first/last/email/role) for the profile menu. */
  user?: { firstName?: string | null; lastName?: string | null; email?: string | null; role?: string | null } | null;
}

const initials = (name?: string) => {
  if (!name) return '?';
  const parts = name.trim().split(/\s+/);
  return (parts[0]?.[0] || '') + (parts[1]?.[0] || '');
};

export const Topbar: React.FC<Props> = ({
  search,
  onSearch,
  searchRef,
  onSearchKeyDown,
  searchPlaceholder,
  onCameraScan,
  cameraScanActive = false,
  scannerSlot,
  onOpenShift,
  onCloseShift,
  onOpenTableSelector,
  activeTableLabel,
  staffName,
  staffRole,
  session,
  shiftPending = false,
  fullscreen,
  onToggleFullscreen,
  onLogout,
  onUserChanged,
  onOpenHeldOrders,
  onOpenOrders,
  ordersCount = 0,
  orderType,
  rightExtras,
  till,
  user,
}) => {
  const { t } = useTranslation();
  const shiftOpen = !!session && session.status === 'open';
  const collapsed = useSidebarStore((s) => s.collapsed);

  // The person at the till (PIN) can be another one than the login of this device; PIN and password are the person's own.
  const tillUser = usePosAuthStore((st) => st.user);
  const loginId = useAuthStore((st) => st.user?.id);
  const colleague = tillUser && tillUser.userId !== loginId ? tillUser : null;
  const [pinOpen, setPinOpen] = useState(false);
  const [passwordOpen, setPasswordOpen] = useState(false);
  const canReadBranches = !!user && tillUserCan('branch:read');

  // App-level branch switcher (mirrors the app-shell header).
  const { currentBranchId, setCurrentBranch } = useAuthStore();
  const { data: branchData } = useQuery<{ data: { id: string; code: string; name: string }[] }>({
    queryKey: ['branches-switch'],
    queryFn: async () => (await api.get('/branches', { params: { pageSize: 200 } })).data,
    enabled: canReadBranches,
  });
  const branches = branchData?.data ?? [];
  const onSelectBranch = async (value: string) => {
    const id = value === '__all__' ? null : value;
    setCurrentBranch(id);
    try {
      await api.patch('/organizations/me/branch', { defaultBranchId: id });
    } catch {
      notify.error(tx('Failed to switch branch'));
    }
  };

  return (
    <div className="pos-topbar-pro">

      {/* Sidebar expand/collapse (shared with AppShell via store) */}
      <button
        type="button"
        className="pos-icon-btn"
        onClick={() => useSidebarStore.getState().toggle()}
        title={collapsed ? tx('Expand sidebar') : tx('Collapse sidebar')}
      >
        {collapsed ? <PanelLeft className="h-4 w-4" /> : <PanelLeftClose className="h-4 w-4" />}
      </button>

      {/* Orders (Odoo-style multi-order panel) */}
      {onOpenOrders && (
        <button
          type="button"
          className="pos-nav-btn"
          onClick={onOpenOrders}
          title={tx('Open orders — resume any order')}
        >
          <ClipboardList className="h-4 w-4" />
          <span>{t('pos.orders')}</span>
          {ordersCount > 0 ? (
            <span className="inline-flex items-center justify-center min-w-[20px] h-5 px-1.5 rounded-full bg-white/90 text-slate-900 text-[11px] font-bold leading-none">
              {ordersCount}
            </span>
          ) : null}
        </button>
      )}

      {/* Held Orders (legacy) */}
      {onOpenHeldOrders && (
        <button
          type="button"
          className="pos-nav-btn"
          onClick={onOpenHeldOrders}
          title={t('pos.hold')}
        >
          <ClipboardList className="h-4 w-4" />
          <span>{t('pos.hold')}</span>
        </button>
      )}

      {/* Table selector (dine-in only) */}
      {onOpenTableSelector && orderType === 'dine-in' && (
        <>
        <button
          type="button"
          className={`pos-nav-btn ${activeTableLabel ? 'pos-nav-btn--open' : ''}`}
          onClick={onOpenTableSelector}
          title={t('pos.tables')}
        >
          <LayoutGrid className="h-4 w-4" />
          <span>{tx('Tables')}</span>
        </button>
        <span className="whitespace-nowrap font-semibold">{activeTableLabel}</span>
                  </>
      )}

      {/* Search */}
      <div className="pos-searchbar-pro ml-2">
        <Search className="pos-search-icon h-4 w-4" />
        <input
          type="text"
          ref={searchRef}
          placeholder={searchPlaceholder ?? tx('Search menu or scan barcode…')}
          value={search}
          onChange={(e) => onSearch(e.target.value)}
          onKeyDown={onSearchKeyDown}
          data-pos-search=""
          autoComplete="off"
          autoFocus
        />
        <span className="pos-search-kbd">/</span>
      </div>
      {scannerSlot}
      {onCameraScan && (
        <button
          type="button"
          className={'pos-camera-btn' + (cameraScanActive ? ' is-active' : '')}
          onClick={onCameraScan}
          aria-pressed={cameraScanActive}
          aria-label={tx('Scan with the camera')}
          title={tx('Scan with the camera')}
        >
          <Camera className="h-4 w-4" />
        </button>
      )}

      <div className="flex-1" />

      {till ? (
        <div
          className={'pos-staff-pill mr-2 hidden min-w-0 max-w-[260px] lg:inline-flex' + (till.attention ? ' !border-amber-300 !bg-amber-400/25' : '')}
          title={till.note} data-testid="till-pill"
        >
          {till.attention ? <AlertTriangle className="h-4 w-4 shrink-0 text-amber-200" /> : <Store className="ml-1 h-4 w-4 shrink-0 opacity-80" />}
          <span className="truncate">{till.person ? `${till.name} · ${till.person}` : till.name}</span>
        </div>
      ) : null}

      {/* Shift open/close — right cluster, just before Log off. W4: only for staff who may do it (a waiter
          neither opens nor closes the shift). */}
      {shiftPending && !shiftOpen ? (
        <span className="mr-2 inline-flex items-center gap-1.5 px-2 text-sm text-white/80" role="status">
          <Loader2 className="h-4 w-4 animate-spin" /> <span>{tx('Checking the shift…')}</span>
        </span>
      ) : tillUserCan(shiftOpen ? 'cash_session:close' : 'cash_session:open') ? (
        <button
          type="button"
          className={`pos-nav-btn mr-2 ${shiftOpen ? 'pos-nav-btn--open' : 'pos-nav-btn--closed'}`}
          onClick={shiftOpen ? onCloseShift : onOpenShift}
          title={shiftOpen ? tx('Close current shift') : tx('Open shift to start selling')}
        >
          {shiftOpen ? <PowerCircle className="h-4 w-4" /> : <PowerOff className="h-4 w-4" />}
          {shiftOpen ? (
            <span>{t('pos.closeShift')}</span>
          ) : (
            <span>{t('pos.openShift')}</span>
          )}
        </button>
      ) : null}

      <LanguageSwitcher className="gap-1 px-2 text-white hover:bg-white/15 hover:text-white" />

      {/* Right-cluster extras (e.g. offline indicator) */}
      {rightExtras ? <div className="flex items-center mr-1">{rightExtras}</div> : null}

      {/* App-level user profile menu (mirrors the app-shell header) */}
      {user && (
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <button
              type="button"
              className="flex items-center gap-1.5 rounded-full px-2.5 py-1.5 outline-none transition-colors hover:bg-white/15 focus-visible:ring-2 focus-visible:ring-white/40"
              title={`${user.firstName ?? ''} ${user.lastName ?? ''}`.trim()}
            >
              <UserIcon className="h-4 w-4 text-white/90" />
              <ChevronDown className="h-4 w-4 text-white/80" />
            </button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" className="w-56">
            <DropdownMenuLabel className="flex flex-col gap-0.5">
              <span className="text-sm font-semibold text-foreground">
                {user.firstName} {user.lastName}
              </span>
              <span className="truncate text-xs font-normal text-muted-foreground">
                {user.email}
              </span>
            </DropdownMenuLabel>
            {canReadBranches && (
              <>
                <DropdownMenuSeparator />
                <div className="px-2 py-1.5">
                  <label className="mb-1 block text-[11px] font-medium uppercase tracking-wide text-muted-foreground">
                    {tx('Active Branch')}
                  </label>
                  <Select value={currentBranchId ?? '__all__'} onValueChange={onSelectBranch}>
                    <SelectTrigger className="h-8 text-xs">
                      <SelectValue placeholder={tx('Select branch')} />
                    </SelectTrigger>
                    <SelectContent>
                      <SelectItem value="__all__">{tx('All branches')}</SelectItem>
                      {branches.map((b) => (
                        <SelectItem key={b.id} value={b.id}>{b.name} ({b.code})</SelectItem>
                      ))}
                    </SelectContent>
                  </Select>
                </div>
              </>
            )}
            <DropdownMenuSeparator />
            {colleague && (
              <DropdownMenuLabel className="text-xs font-normal text-muted-foreground">
                {tx('Signed in at the till')}: {[colleague.firstName, colleague.lastName].filter(Boolean).join(' ')}
              </DropdownMenuLabel>
            )}
            {/* After the menu has closed: two layers at once leave the page unclickable. */}
            <DropdownMenuItem onSelect={() => setTimeout(() => setPinOpen(true), 50)} className="cursor-pointer">
              <LockKeyhole className="mr-2 h-4 w-4" />
              <span>{tx('Change PIN')}</span>
            </DropdownMenuItem>
            <DropdownMenuItem onSelect={() => setTimeout(() => setPasswordOpen(true), 50)} className="cursor-pointer">
              <KeyRound className="mr-2 h-4 w-4" />
              <span>{tx('Change password')}</span>
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={onLogout} className="cursor-pointer text-destructive focus:text-destructive">
              <LogOut className="mr-2 h-4 w-4" />
              <span>{t('auth.signOut')}</span>
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      )}
      <PosChangePinDialog open={pinOpen} onOpenChange={setPinOpen} />
      {colleague
        ? <PosChangePasswordDialog open={passwordOpen} onOpenChange={setPasswordOpen} />
        : <OwnPasswordDialog open={passwordOpen} onOpenChange={setPasswordOpen} />}

      {/* Keep the compact logout icon as a fallback when no app-level user is present */}
      {!user && (
        <>
          {/* Staff badge (POS-only user, no app account) */}
          <div className="pos-staff-pill">
            <UserIcon className="h-3.5 w-3.5" />
            <span className="pos-staff-avatar">{initials(staffName)}</span>
            <span>{staffName || tx('Guest')}</span>
            {staffRole ? <span className="opacity-70">· {staffRole}</span> : null}
          </div>
          <UserSwitcher onUserChanged={onUserChanged} />
        </>
      )}

      <button
        type="button"
        className="pos-icon-btn pos-fullscreen-btn ml-2"
        onClick={onToggleFullscreen}
        title={fullscreen ? tx('Exit fullscreen') : tx('Fullscreen')}
      >
        {fullscreen ? <Minimize2 className="h-4 w-4" /> : <Maximize2 className="h-4 w-4" />}
      </button>
      <button type="button" className="pos-icon-btn ml-1" onClick={onLogout} title={t('auth.signOut')}>
        <LogOut className="h-4 w-4" />
      </button>
    </div>
  );
};