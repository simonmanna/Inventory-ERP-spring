// Category strip — horizontal scrollable pills for the menu grid filter.
// `variant="retail"`: pill cards with a thumbnail (or monogram), the name and the item count.
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { ChefHat, ChevronLeft, ChevronRight, LayoutGrid } from 'lucide-react';
import type { Category } from './types';
import { tx } from '@/lib/i18n/tx';
import { monogram, softTint } from './retail-tiles';

interface Props {
  categories: Category[];
  activeId: string | null;
  onSelect: (id: string | null) => void;
  /** Retail look: pill cards with thumbnail + count. */
  variant?: 'retail';
  /** Retail: products per category id. */
  counts?: Record<string, number>;
  /** Retail: one product photo per category id, used as the pill's thumbnail. */
  thumbs?: Record<string, string>;
  /** Retail: count shown on "All items". */
  totalCount?: number;
}

export const CategoryStrip: React.FC<Props> = (props) => {
  if (props.variant === 'retail') return <RetailCategoryStrip {...props} />;
  const { categories, activeId, onSelect } = props;
  return (
    <div className="pos-cats-pro">
      <button
        type="button"
        className={'pos-cat-pill-pro' + (activeId === null ? ' active' : '')}
        onClick={() => onSelect(null)}
      >
        <ChefHat className="h-4 w-4" /> {tx('All menu')}
      </button>
      {categories.map((c) => (
        <button
          key={c.id}
          type="button"
          className={'pos-cat-pill-pro' + (activeId === c.id ? ' active' : '')}
          onClick={() => onSelect(c.id)}
          style={activeId === c.id ? { background: c.color || '#3b82f6', borderColor: c.color || '#3b82f6' } : {}}
        >
          {c.name}
        </button>
      ))}
    </div>
  );
};

const RetailCategoryStrip: React.FC<Props> = ({ categories, activeId, onSelect, counts = {}, thumbs = {}, totalCount }) => {
  const scroller = useRef<HTMLDivElement>(null);
  const [edges, setEdges] = useState({ left: false, right: false });

  const measure = useCallback(() => {
    const el = scroller.current;
    if (!el) return;
    setEdges({ left: el.scrollLeft > 4, right: el.scrollLeft + el.clientWidth < el.scrollWidth - 4 });
  }, []);

  useEffect(() => {
    measure();
    const el = scroller.current;
    if (!el || typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, [measure, categories.length]);

  const scrollBy = (dir: 1 | -1) => {
    const el = scroller.current;
    if (el) el.scrollBy({ left: dir * Math.max(240, el.clientWidth * 0.7), behavior: 'smooth' });
  };

  return (
    <div className="pos-rcats">
      {edges.left ? (
        <button type="button" className="pos-rcats-nav left" onClick={() => scrollBy(-1)} aria-label={tx('Scroll categories left')}>
          <ChevronLeft className="h-4 w-4" />
        </button>
      ) : null}
      <div className="pos-rcats-track" ref={scroller} onScroll={measure}>
        <button
          type="button"
          className={'pos-rcat all' + (activeId === null ? ' active' : '')}
          onClick={() => onSelect(null)}
          aria-pressed={activeId === null}
        >
          <span className="pos-rcat-icon"><LayoutGrid className="h-5 w-5" /></span>
          <span className="pos-rcat-text">
            <span className="pos-rcat-name">{tx('All items')}</span>
            {totalCount != null ? <span className="pos-rcat-count">({totalCount})</span> : null}
          </span>
        </button>
        {categories.map((c) => {
          const thumb = thumbs[c.id];
          const tint = softTint(c.id);
          return (
            <button
              key={c.id}
              type="button"
              className={'pos-rcat' + (activeId === c.id ? ' active' : '')}
              onClick={() => onSelect(c.id)}
              aria-pressed={activeId === c.id}
              title={c.name}
            >
              <span className="pos-rcat-icon" style={{ background: tint.bg, color: tint.fg }}>
                {thumb ? (
                  <img src={thumb} alt="" loading="lazy"
                    onError={(e) => { e.currentTarget.style.display = 'none'; (e.currentTarget.nextElementSibling as HTMLElement).style.display = ''; }} />
                ) : null}
                <span style={{ display: thumb ? 'none' : undefined }}>{monogram(c.name)}</span>
              </span>
              <span className="pos-rcat-text">
                <span className="pos-rcat-name">{c.name}</span>
                <span className="pos-rcat-count">({counts[c.id] ?? 0})</span>
              </span>
            </button>
          );
        })}
      </div>
      {edges.right ? (
        <button type="button" className="pos-rcats-nav right" onClick={() => scrollBy(1)} aria-label={tx('Scroll categories right')}>
          <ChevronRight className="h-4 w-4" />
        </button>
      ) : null}
    </div>
  );
};
