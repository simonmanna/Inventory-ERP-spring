import { afterEach, describe, expect, it } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { rateLine, showReportsIn } from '../report-currency';
import { fmt, num, qtyNum } from '../report-ui';

const usd = { code: 'USD', name: 'US Dollar', decimals: 2, rate: '7600', current: false };

describe('POS reports in another currency', () => {
  afterEach(() => showReportsIn(null));

  it('shows the company\'s money as it is until a currency is chosen', () => {
    useAuthStore.setState({ organization: { currencyCode: 'UGX' } as never });
    expect(fmt('7600')).toBe('UGX 7,600');
    expect(num('7600')).toBe('7600.00');
  });

  it('converts amounts for the screen and the files, never quantities', () => {
    useAuthStore.setState({ organization: { currencyCode: 'UGX' } as never });
    showReportsIn(usd);
    expect(fmt('19000')).toBe('USD 2.50');
    expect(fmt('-1')).toBe('USD 0.00');
    expect(num('-19000')).toBe('-2.50');
    expect(qtyNum('3')).toBe('3.00');
    showReportsIn(null);
    expect(fmt('19000')).toBe('UGX 19,000');
  });

  it('names the rate the way people say it', () => {
    expect(rateLine(usd, 'SSP')).toBe('USD 1 = SSP 7,600');
    expect(rateLine({ ...usd, code: 'SSP', rate: '0.8' }, 'UGX')).toBe('UGX 1 = SSP 1.25');
  });
});
