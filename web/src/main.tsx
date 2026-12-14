// First: later modules mint ids with crypto.randomUUID (absent over plain http).
import '@/lib/crypto-polyfill';
import { currentLang, loadPhrases } from '@/lib/i18n/tx';
import { installChunkReload } from '@/lib/chunk-reload';
import './index.css';

// A tab opened before a deploy asks for page chunks that no longer exist;
// reload once onto the new build instead of showing a blank page.
installChunkReload();

// The phrases come before the app: labels declared at module level are translated while their module loads.
void loadPhrases(currentLang()).then(() => import('./boot'));
