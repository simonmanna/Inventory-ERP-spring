import { describe, expect, it } from 'vitest';
import { per100, percent } from './risk';

describe('risk formatting', () => {
  it('shows rates per 100 sales', () => {
    expect(per100('0.25')).toBe('25.0');
    expect(per100(undefined)).toBe('–');
  });
  it('shows precision as a percent, or a dash before any adjudication', () => {
    expect(percent('0.1818')).toBe('18 %');
    expect(percent(null)).toBe('–');
  });
});
