import { describe, expect, it } from 'vitest';
import { PERMISSIONS } from '@erp/shared';
import { landingPage } from './landing-page';

const holding = (...own: string[]) => (p: string) => own.includes(p);

describe('where a person starts after signing in', () => {
  it('sends a cashier to the till', () => {
    expect(landingPage(holding(PERMISSIONS.pos.read, PERMISSIONS.pos.checkout, PERMISSIONS.cashSession.open))).toBe('/pos/terminal');
  });

  it('keeps the dashboard for whoever reads the figures or runs the shop, and for staff without a till', () => {
    expect(landingPage(holding(PERMISSIONS.pos.checkout, PERMISSIONS.pos.reports))).toBe('/');
    expect(landingPage(holding(PERMISSIONS.pos.checkout, PERMISSIONS.report.accounting))).toBe('/');
    expect(landingPage(holding(PERMISSIONS.pos.checkout, PERMISSIONS.setting.update))).toBe('/');
    expect(landingPage(holding(PERMISSIONS.inventory.read))).toBe('/');
  });
});
