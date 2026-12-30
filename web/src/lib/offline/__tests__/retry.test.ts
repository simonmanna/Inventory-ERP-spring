import { describe, expect, it } from 'vitest';
import { applyResult, applyTransientFailure, backoffMs, BUSY_WAIT_MS, dueOps, isRetryable, MAX_BACKOFF_MS, MAX_REFUSALS,
  NO_ANSWER_WAIT_MS } from '../retry';
import type { SyncOp } from '../types';

const op = (seq: number, over: Partial<SyncOp> = {}): SyncOp => ({ opId: `o${seq}`, deviceSeq: seq, type: 't',
  actorUserId: 'u', occurredAt: '', payload: {}, status: 'queued', attempts: 0, nextAttemptAt: 0, createdAt: 0,
  updatedAt: 0, ...over });

describe('S1 retry rules', () => {
  it('backoff grows and is capped', () => {
    expect(backoffMs(1, () => 1)).toBe(2000);
    expect(backoffMs(3, () => 1)).toBe(8000);
    expect(backoffMs(50, () => 1)).toBe(MAX_BACKOFF_MS);
    expect(backoffMs(3, () => 0)).toBe(1000);
  });

  it('retryability follows the server flag, else the code, else the status (pre-S083 servers)', () => {
    const base = { opId: 'o', status: 'failed' as const, error: 'x' };
    expect(isRetryable({ ...base, httpStatus: 500, retryable: false })).toBe(false);
    expect(isRetryable({ ...base, httpStatus: 400, retryable: true })).toBe(true);
    expect(isRetryable({ ...base, httpStatus: 409, code: 'OPERATION_PENDING' })).toBe(true);
    expect(isRetryable({ ...base, httpStatus: 503 })).toBe(true);
    expect(isRetryable({ ...base, httpStatus: 400 })).toBe(false);
  });

  it('maps results to op states, keeping the opId', () => {
    const o = op(1);
    expect(applyResult(o, { opId: 'o1', status: 'replayed', httpStatus: 201, error: null, mapping: { a: 'b' } }, 5))
      .toMatchObject({ opId: 'o1', status: 'applied', result: { mapping: { a: 'b' } } });
    expect(applyResult(o, { opId: 'o1', status: 'failed', httpStatus: 403, error: 'r', code: 'DEVICE_REVOKED',
      retryable: false }, 5).status).toBe('held');
    expect(applyResult(o, { opId: 'o1', status: 'failed', httpStatus: 400, error: 'r', code: 'BUSINESS_RULE',
      retryable: false }, 5).status).toBe('rejected');
    const r = applyResult(o, { opId: 'o1', status: 'failed', httpStatus: 500, error: 'r', code: 'SERVER_ERROR',
      retryable: true }, 5, () => 1);
    expect(r).toMatchObject({ opId: 'o1', status: 'queued', attempts: 1, nextAttemptAt: 2005 });
  });

  it('asks again soon for an op the server is still working on', () => {
    const r = applyResult(op(1, { attempts: 9 }), { opId: 'o1', status: 'failed', httpStatus: 409, error: 'r',
      code: 'OPERATION_PENDING', retryable: true }, 5, () => 1);
    expect(r).toMatchObject({ opId: 'o1', status: 'queued', attempts: 10, nextAttemptAt: 5 + BUSY_WAIT_MS });
  });

  it('stops asking after so many refusals, and the ops behind it go on', () => {
    const refused = { opId: 'o1', status: 'failed' as const, httpStatus: 424, error: 'r', code: 'DEPENDENCY_FAILED', retryable: true };
    let o = op(1);
    for (let i = 1; i < MAX_REFUSALS; i++) o = applyResult(o, refused, 5);
    expect(o).toMatchObject({ status: 'queued', refusals: MAX_REFUSALS - 1 });
    o = applyResult(o, refused, 5);
    expect(o).toMatchObject({ opId: 'o1', status: 'rejected', lastError: 'r' });
    expect(dueOps([o, op(2)], 50, 10).map((x) => x.deviceSeq)).toEqual([2]);
  });

  it('no answer, and a server still working on it, never count as a refusal', () => {
    let o = op(1);
    for (let i = 0; i < 30; i++) {
      o = applyTransientFailure(o, 'HTTP 503', 5);
      o = applyResult(o, { opId: 'o1', status: 'failed', httpStatus: 409, error: 'r', code: 'OPERATION_PENDING', retryable: true }, 5);
    }
    expect(o).toMatchObject({ status: 'queued', refusals: 0 });
  });

  it('waits longer and longer for a server in trouble, but not after no answer at all', () => {
    const o = op(1, { attempts: 40 });
    expect(applyTransientFailure(o, 'HTTP 503', 5, () => 1)).toMatchObject({ status: 'queued', attempts: 41,
      nextAttemptAt: 5 + MAX_BACKOFF_MS });
    expect(applyTransientFailure(o, 'Failed to fetch', 5, () => 1, NO_ANSWER_WAIT_MS)).toMatchObject({ status: 'queued',
      attempts: 41, nextAttemptAt: 5 + NO_ANSWER_WAIT_MS });
    expect(NO_ANSWER_WAIT_MS).toBeLessThan(30_000); // a pass every 30 s finds it due
  });

  it('due ops go in device order and stop at the first op that is not due', () => {
    const ops = [op(3), op(1, { status: 'in_flight' }), op(2, { nextAttemptAt: 100 }), op(4, { status: 'rejected' })];
    expect(dueOps(ops, 50, 10).map((o) => o.deviceSeq)).toEqual([1]);
    expect(dueOps(ops, 150, 10).map((o) => o.deviceSeq)).toEqual([1, 2, 3]);
    expect(dueOps(ops, 150, 2).map((o) => o.deviceSeq)).toEqual([1, 2]);
  });
});
