import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';

vi.mock('@/lib/i18n/direction', () => ({ pageDirection: () => 'ltr' }));

import { OptionalSelect } from './fleet-ui';

const select = (value: string, noneLabel?: string) => renderToStaticMarkup(createElement(OptionalSelect, {
  value, onChange: () => {}, options: [{ value: 'a', label: 'Tank A' }], placeholder: 'Choose a tank', noneLabel,
}));

describe('a choice nobody has made yet', () => {
  it('says what to choose, unless "none" is a choice of its own', () => {
    expect(select('')).toContain('Choose a tank');
    expect(select('a')).not.toContain('Choose a tank');
    expect(select('', 'No tank')).not.toContain('Choose a tank');
  });
});
