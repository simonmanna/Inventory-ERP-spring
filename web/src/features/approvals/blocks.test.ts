import { describe, expect, it } from 'vitest';
import { type ApprovalBlock, blockText } from './blocks';

/** The codes of the server's `ApprovalBlock` (ADR-S061, amendment 2026-12-19; ADR-S104). */
const CODES: Record<ApprovalBlock, true> = {
  no_rule: true,
  rule_deleted: true,
  stage_missing: true,
  no_department_head: true,
  no_line_manager: true,
  no_assigned_user: true,
  no_role_holder: true,
  rule_unreadable: true,
};

describe('blockText', () => {
  it('says something different for every reason', () => {
    const texts = Object.keys(CODES).map(blockText);
    expect(new Set([...texts, blockText(null)]).size).toBe(texts.length + 1);
  });

  it('a reason this version does not know still reads as blocked, never as approved', () => {
    expect(blockText('something_new')).toBe('Nobody can approve this request.');
    expect(blockText(undefined)).toBe('Nobody can approve this request.');
  });
});
