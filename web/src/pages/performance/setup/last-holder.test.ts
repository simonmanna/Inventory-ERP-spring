import { describe, expect, it } from 'vitest';
import type { RolePermissions } from '@/features/performance/api';
import { lastHolder } from './last-holder';

const role = (id: string, users: number, ...permissions: string[]): RolePermissions => ({ id, name: id, isSystem: false, users, permissions });

describe('last holder of a permission (SEC-9)', () => {
  it('warns when the only role with people would lose it', () => {
    const roles = [role('admin', 2, 'x', 'y'), role('empty', 0, 'x'), role('other', 5, 'y')];
    expect(lastHolder(roles, 'admin', 'x', ['y'])).toBe(true);
    expect(lastHolder(roles, 'admin', 'x', ['x'])).toBe(false);
    expect(lastHolder(roles, 'admin', 'y', ['x'])).toBe(false);
  });

  it('is silent about roles that never had it or that nobody has', () => {
    const roles = [role('admin', 1), role('empty', 0, 'x')];
    expect(lastHolder(roles, 'admin', 'x', [])).toBe(false);
    expect(lastHolder(roles, 'empty', 'x', [])).toBe(false);
  });
});
