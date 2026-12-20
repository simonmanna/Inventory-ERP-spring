import { tx } from '@/lib/i18n/tx';

/** Why nobody can approve a request. The server sends the code, `blockText` says it. */
export type ApprovalBlock =
  | 'no_rule'
  | 'rule_deleted'
  | 'stage_missing'
  | 'no_department_head'
  | 'no_line_manager'
  | 'no_assigned_user'
  | 'no_role_holder'
  | 'rule_unreadable';

/** The reason in plain words; a code this version does not know still reads as "nobody". */
export function blockText(reason: string | null | undefined): string {
  switch (reason) {
    case 'no_rule':
      return tx('No approval rule covers this document.');
    case 'rule_deleted':
      return tx('The approval rule was deleted.');
    case 'stage_missing':
      return tx('The approval rule has no stage for this request.');
    case 'no_department_head':
      return tx('The department has no head who can decide.');
    case 'no_line_manager':
      return tx('Whoever asks for it has no line manager who can decide.');
    case 'no_assigned_user':
      return tx('None of the assigned users can decide.');
    case 'no_role_holder':
      return tx('Nobody else holds the assigned role.');
    case 'rule_unreadable':
      return tx('The approval rule cannot be read.');
    default:
      return tx('Nobody can approve this request.');
  }
}
