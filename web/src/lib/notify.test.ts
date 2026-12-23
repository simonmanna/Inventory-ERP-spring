import { describe, expect, it } from 'vitest';
import { blobErrorMessage } from './notify';

const refused = (data: unknown) => ({ response: { data } });

describe('why a file was refused', () => {
  it('is read from the answer, which comes as a file', async () => {
    expect(await blobErrorMessage(refused(new Blob([JSON.stringify({ message: 'The period may be 10 years at most' })])), '')).toBe('The period may be 10 years at most');
    expect(await blobErrorMessage(refused(new Blob([JSON.stringify({ message: ['a', 'b'] })])), '')).toBe('a; b');
  });

  it('is the text of the page when the answer says nothing', async () => {
    expect(await blobErrorMessage(refused(new Blob(['<html>502</html>'])), 'Try again')).toBe('Try again');
    expect(await blobErrorMessage(new Error('Network Error'), 'Try again')).toBe('Try again');
    expect(await blobErrorMessage(refused({ message: 'Forbidden' }), '')).toBe('Forbidden');
  });
});
