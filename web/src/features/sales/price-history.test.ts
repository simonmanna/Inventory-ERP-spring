import { describe, expect, it } from 'vitest';
import { priceChangePlace, priceTermsText } from './price-history';

describe('price history in words', () => {
  it('names the place of the price', () => {
    expect(priceChangePlace({ system: 'product', listName: null })).toBe('Normal price');
    expect(priceChangePlace({ system: 'variant_pack', listName: null })).toBe('Pack price');
    expect(priceChangePlace({ system: 'pricelist', listName: 'Wholesale' })).toBe('Wholesale');
  });

  it('says a price, a surcharge and the terms of a rule', () => {
    expect(priceTermsText(null)).toBe('—');
    expect(priceTermsText({ price: 8.4 }, 'USD')).toContain('8.40');
    expect(priceTermsText({ extra: 2 }, 'USD')).toContain('on top of the normal price');
    expect(priceTermsText({ compute: 'discount', value: 10, minQuantity: 12 })).toBe('10% off, from 12');
    expect(priceTermsText({ compute: 'cost_plus', value: 25, minQuantity: 0 })).toBe('Cost + 25%');
    expect(priceTermsText({ compute: 'fixed', value: 7, partnerId: 'x' }, 'USD')).toContain('only for some customers');
  });
});
