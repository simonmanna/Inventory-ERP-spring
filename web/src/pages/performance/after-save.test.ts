import { QueryClient, MutationObserver } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { afterSave } from './after-save';

describe('afterSave', () => {
  it('goes on when the new data has already rebuilt the form that was saved', async () => {
    const client = new QueryClient();
    const dropped = vi.fn();
    const done = vi.fn();
    const form = new MutationObserver<string, unknown, void>(client, { mutationFn: async () => 'saved' });
    const close = form.subscribe(() => {});
    const saving = form.mutate(undefined, { onSuccess: dropped });
    close(); // the form is taken off the page before the answer arrives
    await afterSave(saving, done, vi.fn());
    expect(dropped).not.toHaveBeenCalled(); // why the callbacks of mutate() are not enough
    expect(done).toHaveBeenCalledWith('saved');
  });

  it('reports a refusal once and does not go on', async () => {
    const done = vi.fn();
    const failed = vi.fn();
    await afterSave(Promise.reject(new Error('changed by someone else')), done, failed);
    expect(done).not.toHaveBeenCalled();
    expect(failed).toHaveBeenCalledTimes(1);
  });
});
