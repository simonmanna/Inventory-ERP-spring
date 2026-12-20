import { orgCur } from '@/features/pos/currency';
// Menu grid — professional, photo-card style layout with gradient tiles,
// clear pricing, and one-tap "Add item" action. Column count is set
// explicitly in pos-pro.css (2 → 3 → 4 → 5 as the pane widens) so you
// reliably get 4–5 cards per row instead of leaving it to auto-fill.
import React from 'react';
import { Plus } from 'lucide-react';
import { getFoodEmoji } from './food-images';
import { monogram, softTint } from './retail-tiles';
import type { Product } from './types';
import { tx } from '@/lib/i18n/tx';
import { stockBadge } from '@/features/pos/stock-badge';

interface Props {
  products: Product[];
  locked: boolean;
  onPick: (p: Product) => void;
  /** Retail look: white card, contained photo (or monogram), centred name, price + "Add" pill. */
  variant?: 'retail';
  /** W3: units (or servings) the till can still sell of a tile; undefined = not stock-tracked, no badge. */
  stockOf?: (p: Product) => number | undefined;
}

/** W3: the stock badge of a tile (bottom-left of its picture). */
const StockPill: React.FC<{ available: number | undefined }> = ({ available }) => {
  const badge = stockBadge(available);
  return badge ? <span className={'pos-stock-pill pos-stock-' + badge.tone}>{badge.text}</span> : null;
};

const fmt = (n: number | string | null) => `${orgCur()} ${Number(n || 0).toLocaleString()}`;

const TILE_GRADIENTS = [
  'linear-gradient(135deg, #FDE9C8 0%, #FBCB8B 100%)',
  'linear-gradient(135deg, #CFE8FF 0%, #A9D2FA 100%)',
  'linear-gradient(135deg, #D9F2E1 0%, #A9E2C0 100%)',
  'linear-gradient(135deg, #FCE1EC 0%, #F7B8D3 100%)',
  'linear-gradient(135deg, #FBDADA 0%, #F5AEAE 100%)',
  'linear-gradient(135deg, #E7E0FB 0%, #CBB9F5 100%)',
  'linear-gradient(135deg, #D3F4F5 0%, #A0E4E8 100%)',
  'linear-gradient(135deg, #FFF3C4 0%, #FCE187 100%)',
];

function tileFor(seed: string): string {
  let h = 0;
  for (let i = 0; i < seed.length; i++) h = (h * 31 + seed.charCodeAt(i)) | 0;
  return TILE_GRADIENTS[Math.abs(h) % TILE_GRADIENTS.length];
}

export const MenuGrid: React.FC<Props> = ({ products, locked, onPick, variant, stockOf }) => {
  if (products.length === 0) {
    return (
      <div className="pos-menu-empty-pro">
        <div className="pos-menu-empty-icon">🔍</div>
        <p className="pos-menu-empty-title">{tx('No items found')}</p>
        <p className="pos-menu-empty-sub">{tx('Try a different category or clear the search.')}</p>
      </div>
    );
  }
  if (variant === 'retail') return <RetailGrid products={products} locked={locked} onPick={onPick} stockOf={stockOf} />;
  return (
    <div className="pos-menus-grid-pro">
      {products.map((p) => {
        const isCombo = Boolean(p.isCombo);
        const emoji = isCombo ? '🍱' : getFoodEmoji(p.name, p.category?.name);
        const price = Number(p.salesPrice || 0);
        return (
          <button
            key={p.id}
            type="button"
            className={'pos-menu-card-pro' + (locked ? ' locked' : '')}
            onClick={() => !locked && onPick(p)}
            title={locked ? tx('Open your shift first') : `${p.name} — ${fmt(price)}`}
            style={{ textDecoration: 'none', color: 'inherit' }}
          >
            <div className="pos-menu-media-pro" style={{ background: tileFor(String(p.id ?? p.name)), position: 'relative' }}>
              {isCombo ? (
                <span
                  style={{
                    position: 'absolute', top: 6, left: 6, zIndex: 2,
                    background: '#7c3aed', color: '#fff', fontSize: 10, fontWeight: 700,
                    letterSpacing: '0.04em', padding: '2px 6px', borderRadius: 6,
                    boxShadow: '0 1px 2px rgba(0,0,0,.25)',
                  }}
                >
                  {tx('🍱 COMBO')}
                </span>
              ) : null}
              {p.image ? (
                <img
                  src={p.image}
                  alt={p.name}
                  className="pos-menu-photo-pro"
                  loading="lazy"
                  // If the signed URL fails, fall back to the emoji tile.
                  onError={(e) => {
                    const img = e.currentTarget as HTMLImageElement;
                    img.style.display = 'none';
                    const fallback = img.nextElementSibling as HTMLElement | null;
                    if (fallback) fallback.style.display = '';
                  }}
                />
              ) : null}
              <span className="pos-menu-emoji-pro" style={{ display: p.image ? 'none' : undefined }}>{emoji}</span>
              {!isCombo && stockOf ? <StockPill available={stockOf(p)} /> : null}
            </div>
            <div className="pos-menu-info-pro">
              <div className="pos-menu-text">
                <div className="pos-menu-name-pro">{p.name}</div>
                {isCombo && p.comboSummary ? (
                  <div
                    style={{
                      fontSize: 11, opacity: 0.7, lineHeight: 1.2, marginTop: 2,
                      overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap',
                    }}
                    title={p.comboSummary}
                  >
                    {p.comboSummary}
                  </div>
                ) : null}
                <div className="pos-menu-price-pro">{fmt(price)}</div>
              </div>
            </div>
          </button>
        );
      })}
    </div>
  );
};

/** Hide a failed photo and show the monogram that follows it. */
const showFallback = (e: React.SyntheticEvent<HTMLImageElement>) => {
  const img = e.currentTarget;
  img.style.display = 'none';
  const fallback = img.nextElementSibling as HTMLElement | null;
  if (fallback) fallback.style.display = '';
};

const RetailGrid: React.FC<Omit<Props, 'variant'>> = ({ products, locked, onPick, stockOf }) => (
  <div className="pos-menus-grid-pro pos-rgrid">
    {products.map((p) => {
      const isCombo = Boolean(p.isCombo);
      const price = Number(p.salesPrice || 0);
      const tint = softTint(String(p.id ?? p.name));
      return (
        <button
          key={p.id}
          type="button"
          className={'pos-rcard' + (locked ? ' locked' : '')}
          onClick={() => !locked && onPick(p)}
          title={locked ? tx('Open your shift first') : `${p.name} — ${fmt(price)}`}
        >
          {isCombo ? <span className="pos-rcard-badge">{tx('Combo')}</span> : null}
          <span className="pos-rcard-media" style={p.image ? undefined : { background: tint.bg }}>
            {p.image ? <img src={p.image} alt="" loading="lazy" onError={showFallback} /> : null}
            <span className="pos-rcard-mono" style={{ color: tint.fg, display: p.image ? 'none' : undefined }}>
              {monogram(p.name)}
            </span>
            {!isCombo && stockOf ? <StockPill available={stockOf(p)} /> : null}
          </span>
          <span className="pos-rcard-name">{p.name}</span>
          {isCombo && p.comboSummary ? <span className="pos-rcard-sub" title={p.comboSummary}>{p.comboSummary}</span> : null}
          <span className="pos-rcard-foot">
            <span className="pos-rcard-price">
              <span className="pos-rcard-cur">{orgCur()}</span> {price.toLocaleString()}
            </span>
            <span className="pos-rcard-add" aria-hidden="true">
              <span className="pos-rcard-add-label">{tx('Add')}</span> <Plus className="h-3.5 w-3.5" strokeWidth={3} />
            </span>
          </span>
        </button>
      );
    })}
  </div>
);
