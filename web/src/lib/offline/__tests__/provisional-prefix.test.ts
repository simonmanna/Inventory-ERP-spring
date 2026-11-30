import { describe, expect, it } from 'vitest';
import { provisionalNumber } from '@/features/pos/pos-ops';

// W5: provisional receipt numbers never collide between devices.
describe('provisionalNumber', () => {
  it('uses the server-issued prefix', () => {
    expect(provisionalNumber({ id: 'abcd1234-0000-0000-0000-000000000000', prefix: 'd7' }, 12)).toBe('OFF-D7-000012');
  });
  it('without a prefix uses the whole device id — two ids sharing the first 4 hex no longer collide', () => {
    const a = provisionalNumber({ id: 'abcd1111-0000-0000-0000-000000000000' }, 1);
    const b = provisionalNumber({ id: 'abcd2222-0000-0000-0000-000000000000' }, 1);
    expect(a).not.toBe(b);
  });
  it('the fallback stays short enough for a 58 mm receipt (12 hex of the id)', () => {
    expect(provisionalNumber({ id: 'abcd1234-5678-9abc-def0-000000000000' }, 1)).toBe('OFF-ABCD12345678-000001');
  });
});
