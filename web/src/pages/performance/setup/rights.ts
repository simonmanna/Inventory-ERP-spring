import type { RoleChange, RolePermissions } from '@/features/performance/api';

/**
 * What changes between the role as it was opened and the ticks. Only this is sent: what somebody else changed in the
 * meantime stays.
 */
export const changeOf = (role: RolePermissions, chosen: string[]): RoleChange => ({
  id: role.id,
  add: chosen.filter((k) => !role.permissions.includes(k)),
  remove: role.permissions.filter((k) => !chosen.includes(k)),
});

/**
 * Whether the last people with a permission would lose it: the role holds it, it is no longer among the chosen ones, and
 * no other role that somebody has holds it.
 */
export const lastHolder = (roles: RolePermissions[], roleId: string, permission: string, chosen: string[]): boolean =>
  !chosen.includes(permission)
  && roles.some((r) => r.id === roleId && r.users > 0 && r.permissions.includes(permission))
  && !roles.some((r) => r.id !== roleId && r.users > 0 && r.permissions.includes(permission));
