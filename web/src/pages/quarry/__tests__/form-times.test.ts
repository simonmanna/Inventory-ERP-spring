import { afterEach, expect, it } from 'vitest';
import { useAuthStore } from '@/stores/auth.store';
import { bodyOf, initialValues, type FieldSpec } from '../quarry-ui';

const FIELDS = [{ name: 'plannedAt', label: 'Planned for', type: 'datetime' }, { name: 'runDate', label: 'Date', type: 'date' }] as FieldSpec[];

afterEach(() => useAuthStore.setState({ organization: null }));

it.each([['Africa/Juba', '08:30'], ['Africa/Kampala', '09:30'], ['UTC', '06:30']])(
  'a form opened and saved unchanged keeps its time (%s)', (timezone, shown) => {
    useAuthStore.setState({ organization: { id: 'o', code: 'DEMO', name: 'Demo', currencyCode: 'USD', timezone } });
    const row = { plannedAt: '2026-12-19T06:30:00.000Z', runDate: '2026-12-19T00:00:00.000Z' };
    const values = initialValues(FIELDS, row);
    expect(values).toEqual({ plannedAt: `2026-12-19T${shown}`, runDate: '2026-12-19' });
    expect(bodyOf(FIELDS, values)).toEqual({ plannedAt: row.plannedAt, runDate: '2026-12-19' });
  });
