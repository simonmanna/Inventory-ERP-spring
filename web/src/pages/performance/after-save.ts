/**
 * What follows a save: a message, the next step, another page. The new data may rebuild the very form that was saved, and
 * the callbacks given to mutate() are dropped with the old form. A promise is not, so every form of the module uses this.
 */
export async function afterSave<T>(saving: Promise<T>, done: (saved: T) => unknown, failed: (err: unknown) => void): Promise<void> {
  let saved: T;
  try {
    saved = await saving;
  } catch (err) {
    failed(err);
    return;
  }
  await done(saved);
}
