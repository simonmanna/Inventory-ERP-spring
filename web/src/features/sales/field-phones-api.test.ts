import { describe, expect, it } from 'vitest';
import { phoneState, type FieldPhone } from './field-phones-api';

const phone = (p: Partial<FieldPhone>): FieldPhone => ({
  id: 'p', label: null, appVersion: null, userId: 'u', userName: null, userActive: true, unsentJobs: 0, lastSeenAt: null, createdAt: '', revokedAt: null,
  revokeReason: null, decision: null, recoveredAt: null, wipedAt: null, toReview: 0, ...p,
});

describe('phoneState', () => {
  it('asks for a decision only while a blocked phone holds unsent jobs', () => {
    const revokedAt = '2026-12-25T10:00:00Z';
    expect(phoneState(phone({ unsentJobs: 2 })).tone).toBe('success');
    expect(phoneState(phone({ revokedAt, unsentJobs: 2 })).tone).toBe('danger');
    expect(phoneState(phone({ revokedAt })).tone).toBe('warning');
    expect(phoneState(phone({ revokedAt, unsentJobs: 2, decision: 'recover' })).tone).toBe('info');
    expect(phoneState(phone({ revokedAt, decision: 'wipe', wipedAt: revokedAt })).tone).toBe('neutral');
  });
});
