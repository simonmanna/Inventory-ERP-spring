import type { RolePermissions } from '@/features/performance/api';

/**
 * Whether the last people with a permission would lose it: the role holds it, it is no longer among the chosen ones, and
 * no other role that somebody has holds it.
 */
export const lastHolder = (roles: RolePermissions[], roleId: string, permission: string, chosen: string[]): boolean =>
  !chosen.includes(permission)
  && roles.some((r) => r.id === roleId && r.users > 0 && r.permissions.includes(permission))
  && !roles.some((r) => r.id !== roleId && r.users > 0 && r.permissions.includes(permission));
