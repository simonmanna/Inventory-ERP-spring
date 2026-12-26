/**
 * POS Terminal Login Screen — select a staff member and enter a PIN.
 *
 * Shown full-screen when the terminal opens and no POS user is logged in.
 * After successful PIN verification, the store is hydrated and the terminal
 * unlocks.
 */
import React, { useEffect, useRef, useState } from 'react';
import { Coffee, Loader2, AlertCircle, Store } from 'lucide-react';
import { api } from '@/lib/api';
import { useOnline } from '@/lib/offline/reachability';
import { useAuthStore } from '@/stores/auth.store';
import { usePosSettings } from '@/features/pos/api';
import { counterShop } from '@/features/pos/capabilities';
import { usePosAuthStore } from '@/features/pos/pos-auth.store';
import { offlineStaff } from '@/features/pos/pos-sync';
import { tillName } from '@/features/pos/staff-name';
import { tx } from '@/lib/i18n/tx';

const MIN_PIN = 4;
const MAX_PIN = 8;
/**
 * A PIN has 4 to 8 digits, so the screen cannot tell from the count that it is complete. It signs in by itself once the
 * typing stops for this long; Enter and OK do it at once. It used to try at every digit from the fourth on: someone
 * with a longer PIN was refused on the way, and each try counted towards the lock.
 */
const TYPING_STOPPED_MS = 700;

interface Props {
  onLoggedIn: () => void;
  onBeforeSubmit?: () => void;
  /** When provided, shows a "Back to Home" button that leaves the terminal. */
  onExit?: () => void;
}

const PosLoginScreen: React.FC<Props> = ({ onLoggedIn, onBeforeSubmit, onExit }) => {
  const login = usePosAuthStore((s) => s.login);
  const loading = usePosAuthStore((s) => s.loading);
  const error = usePosAuthStore((s) => s.error);
  const shopName = useAuthStore((s) => s.organization?.name);
  const retail = counterShop(usePosSettings().data?.posMode);

  const [step, setStep] = useState<'select' | 'pin'>('select');
  const [selectedUserId, setSelectedUserId] = useState<string>('');
  const [pin, setPin] = useState('');
  const [localError, setLocalError] = useState<string | null>(null);
  const [staff, setStaff] = useState<any[]>([]);
  const [staffLoading, setStaffLoading] = useState(true);
  const [offlineLogin, setOfflineLogin] = useState(false);
  /** The list could not be read, which is not the same as "nobody has a PIN": a till opened while the server started
   * said so, and stayed that way until somebody reloaded the page. */
  const [notLoaded, setNotLoaded] = useState(false);
  const [asked, setAsked] = useState(0);
  const online = useOnline();

  // Asked for again when the connection is back, and with "Try again".
  useEffect(() => {
    let left = false;
    (async () => {
      let list: any[] | null = null;
      let fromDevice = false;
      try {
        list = (await api.get('/pos/auth/staff')).data;
      } catch (e: any) {
        // ADR-S083 O2: no answer on a registered device → the synced staff list; the PIN is checked on the device.
        list = e?.response ? null : await offlineStaff();
        fromDevice = !!list;
      }
      if (left) return;
      if (list) setStaff(list);
      setOfflineLogin(fromDevice);
      setNotLoaded(!list);
      setStaffLoading(false);
    })();
    return () => { left = true; };
  }, [online, asked]);

  const activeUsers = staff.filter((u: any) => u.hasPin);

  const selectedUser = activeUsers.find((u: any) => u.id === selectedUserId);

  // Reset when component mounts
  useEffect(() => {
    setStep('select');
    setSelectedUserId('');
    setPin('');
    setLocalError(null);
  }, []);

  const handleSelectUser = (userId: string) => {
    setSelectedUserId(userId);
    setPin('');
    setLocalError(null);
    setStep('pin');
  };

  const handlePinDigit = (digit: string) => {
    setLocalError(null);
    setPin((p) => (p.length >= MAX_PIN ? p : p + digit));
  };

  const handleClearPin = () => {
    setPin('');
    setLocalError(null);
  };

  const handleBackspace = () => {
    setPin((p) => p.slice(0, -1));
  };

  const handleBack = () => {
    setStep('select');
    setPin('');
    setLocalError(null);
  };

  /** One sign-in at a time: Enter just before the typing pause ends sent the PIN twice. */
  const sending = useRef(false);
  const submitLogin = async () => {
    if (sending.current) return;
    if (!selectedUserId || pin.length < MIN_PIN) {
      setLocalError(tx('Enter at least {{n}} digits', { n: MIN_PIN }));
      return;
    }
    sending.current = true;
    onBeforeSubmit?.();
    try {
      await login(selectedUserId, pin);
      onLoggedIn();
    } catch {
      // error is in the store
      setPin('');
    } finally {
      sending.current = false;
    }
  };
  const submitRef = useRef(submitLogin);
  submitRef.current = submitLogin;
  useEffect(() => {
    if (step !== 'pin' || pin.length < MIN_PIN) return;
    const t = setTimeout(() => { void submitRef.current(); }, pin.length >= MAX_PIN ? 0 : TYPING_STOPPED_MS);
    return () => clearTimeout(t);
  }, [step, pin]);

  // Physical keyboard: type the PIN, Backspace to correct, Enter to sign in.
  useEffect(() => {
    if (step !== 'pin') return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key >= '0' && e.key <= '9') { e.preventDefault(); handlePinDigit(e.key); }
      else if (e.key === 'Backspace') { e.preventDefault(); handleBackspace(); }
      else if (e.key === 'Enter') { e.preventDefault(); void submitRef.current(); }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [step]);

  const displayError = localError || error;

  if (step === 'select') {
    return (
      <div className="fixed inset-0 z-[100] bg-gradient-to-b from-slate-900 to-slate-800 flex flex-col items-center justify-center">
        {onExit && (
          <button
            onClick={onExit}
            className="absolute top-6 left-6 text-slate-400 hover:text-white text-sm flex items-center gap-1"
          >
            {tx('← Back')}
          </button>
        )}

        <div className="mb-8 text-center">
          <div className="inline-flex items-center justify-center w-16 h-16 rounded-2xl bg-white/10 mb-4">
            {retail ? <Store className="h-8 w-8 text-white" /> : <Coffee className="h-8 w-8 text-white" />}
          </div>
          <h1 className="text-2xl font-bold text-white">{shopName || tx('POS Terminal')}</h1>
          <p className="text-slate-400 text-sm mt-1">{tx('Select your name to start')}</p>
          {offlineLogin && (
            <p className="text-amber-300 text-xs mt-2">{tx('Offline — signing in with the PIN saved on this device')}</p>
          )}
        </div>

        {staffLoading ? (
          <div className="flex items-center gap-2 text-slate-400">
            <Loader2 className="h-4 w-4 animate-spin" /> {tx('Loading staff…')}
          </div>
        ) : activeUsers.length === 0 && notLoaded ? (
          <div className="text-slate-300 text-center max-w-sm" role="alert">
            <AlertCircle className="h-8 w-8 mx-auto mb-2 text-amber-300" />
            <p>{tx('The staff list could not be loaded.')}</p>
            {!online && <p className="text-xs mt-1">{tx('No connection to the server. The list appears as soon as it is back.')}</p>}
            <button type="button" onClick={() => { setStaffLoading(true); setAsked((n) => n + 1); }}
              className="mt-4 h-11 px-6 rounded-xl bg-white/10 hover:bg-white/20 border border-white/20 text-white font-semibold">
              {tx('Try again')}
            </button>
          </div>
        ) : activeUsers.length === 0 ? (
          <div className="text-slate-400 text-center max-w-sm">
            <AlertCircle className="h-8 w-8 mx-auto mb-2 opacity-50" />
            <p>{tx('No active staff found.')}</p>
            <p className="text-xs mt-1">{tx('Ask a manager to create staff accounts with POS PINs.')}</p>
          </div>
        ) : (
          <div className="grid grid-cols-2 sm:grid-cols-3 gap-3 max-w-lg w-full px-4">
            {activeUsers.map((u: any) => (
              <button
                key={u.id}
                onClick={() => handleSelectUser(u.id)}
                className="flex flex-col items-center gap-2 p-4 rounded-xl bg-white/10 hover:bg-white/20 border border-white/10 hover:border-white/30 transition-all text-white"
              >
                <div className="w-12 h-12 rounded-full bg-gradient-to-br from-blue-400 to-purple-500 flex items-center justify-center text-lg font-bold">
                  {(u.firstName?.[0] || '?').toUpperCase()}
                </div>
                <span className="text-sm font-semibold text-center leading-tight">
                  {tillName(u, activeUsers)}
                </span>
              </button>
            ))}
          </div>
        )}
      </div>
    );
  }

  // PIN entry step
  return (
    <div className="fixed inset-0 z-[100] bg-gradient-to-b from-slate-900 to-slate-800 flex flex-col items-center justify-center">
      <button
        onClick={handleBack}
        className="absolute top-6 left-6 text-slate-400 hover:text-white text-sm flex items-center gap-1"
      >
        {tx('← Back')}
      </button>

      <div className="mb-6 text-center">
        <div className="w-16 h-16 rounded-full bg-gradient-to-br from-blue-400 to-purple-500 flex items-center justify-center text-2xl font-bold text-white mx-auto mb-3">
          {(selectedUser?.firstName?.[0] || '?').toUpperCase()}
        </div>
        <h2 className="text-xl font-bold text-white">
          {selectedUser ? tillName(selectedUser, activeUsers) : null}
        </h2>
        <p className="text-slate-400 text-sm mt-1">{tx('Enter your POS PIN')}</p>
      </div>

      {/* PIN dots — grow from MIN_PIN up to MAX_PIN as the cashier types */}
      <div className="flex gap-3 mb-6">
        {Array.from({ length: Math.min(MAX_PIN, Math.max(MIN_PIN, pin.length)) }).map((_, i) => (
          <div
            key={i}
            className={`w-4 h-4 rounded-full border-2 transition-all ${
              pin.length > i
                ? 'bg-emerald-400 border-emerald-400'
                : 'border-slate-500'
            }`}
          />
        ))}
      </div>

      {displayError && (
        <div className="text-rose-400 text-sm mb-4 flex items-center gap-1">
          <AlertCircle className="h-3.5 w-3.5" /> {displayError}
        </div>
      )}

      {/* PIN pad */}
      <div className="grid grid-cols-3 gap-3 max-w-[260px]">
        {[1, 2, 3, 4, 5, 6, 7, 8, 9].map((d) => (
          <button
            key={d}
            onClick={() => handlePinDigit(String(d))}
            disabled={loading}
            className="w-20 h-16 rounded-xl bg-white/10 hover:bg-white/20 text-white text-2xl font-bold border border-white/10 hover:border-white/30 transition-all disabled:opacity-40"
          >
            {d}
          </button>
        ))}
        <button
          onClick={handleClearPin}
          disabled={loading}
          className="w-20 h-16 rounded-xl bg-white/5 text-slate-400 text-xs font-semibold border border-white/10 hover:bg-white/10 disabled:opacity-40"
        >
          {tx('Clear')}
        </button>
        <button
          onClick={() => handlePinDigit('0')}
          disabled={loading}
          className="w-20 h-16 rounded-xl bg-white/10 hover:bg-white/20 text-white text-2xl font-bold border border-white/10 hover:border-white/30 transition-all disabled:opacity-40"
        >
          0
        </button>
        <button
          onClick={handleBackspace}
          disabled={loading}
          className="w-20 h-16 rounded-xl bg-white/5 text-slate-400 text-xs font-semibold border border-white/10 hover:bg-white/10 disabled:opacity-40"
        >
          ⌫
        </button>
      </div>
      <button
        type="button"
        onClick={() => { void submitLogin(); }}
        disabled={loading || pin.length < MIN_PIN}
        className="mt-3 h-14 w-[260px] rounded-xl bg-emerald-500 text-lg font-bold text-white transition-all hover:bg-emerald-400 disabled:opacity-40"
      >
        {tx('Sign in')}
      </button>

      {loading && (
        <div className="mt-4 flex items-center gap-2 text-slate-400">
          <Loader2 className="h-4 w-4 animate-spin" /> {tx('Verifying…')}
        </div>
      )}
    </div>
  );
};

export default PosLoginScreen;
