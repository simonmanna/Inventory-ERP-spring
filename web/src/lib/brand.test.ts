import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { APP_NAME, DRIVER_APP_NAME } from './brand';

const file = (path: string) => readFileSync(new URL(path, import.meta.url), 'utf8');

describe('product name', () => {
  it('is the same on the browser tab and on the installed app', () => {
    expect(file('../../index.html')).toContain(`<title>${APP_NAME}</title>`);
    const manifest = file('../../vite.config.ts');
    expect(manifest).toContain(`name: '${APP_NAME}'`);
    expect(manifest).toContain(`short_name: '${APP_NAME}'`);
  });

  it('is the same on the installed driver app', () => {
    const { name, short_name } = JSON.parse(file('../../public/driver.webmanifest'));
    expect([name, short_name]).toEqual([DRIVER_APP_NAME, DRIVER_APP_NAME]);
  });
});
