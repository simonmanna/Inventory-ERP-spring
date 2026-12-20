import { describe, expect, it } from 'vitest';
import type { RolePermissions } from '@/features/performance/api';
import { changeOf, lastHolder } from './rights';

const role = (id: string, users: number, ...permissions: string[]): RolePermissions => ({ id, name: id, isSystem: false, users, permissions });

describe('what is sent for a role (SEC-9)', () => {
  it('names only what was ticked or unticked', () => {
    expect(changeOf(role('a', 1, 'x', 'y'), ['y', 'z'])).toEqual({ id: 'a', add: ['z'], remove: ['x'] });
    expect(changeOf(role('a', 1, 'x', 'y'), ['y', 'x'])).toEqual({ id: 'a', add: [], remove: [] });
  });
});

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
