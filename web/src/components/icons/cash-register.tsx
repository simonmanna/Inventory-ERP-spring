import { createLucideIcon } from 'lucide-react';

/** A cash register, drawn in the style of the other menu icons: lucide has none. */
export const CashRegister = createLucideIcon('CashRegister', [
  ['rect', { x: '5', y: '3', width: '9', height: '4', rx: '1', key: 'screen' }],
  ['path', { d: 'M9.5 7v3', key: 'stand' }],
  ['path', { d: 'M5.5 10h13l2.5 7H3z', key: 'body' }],
  ['path', { d: 'M8.5 13.5h.01M12 13.5h.01M15.5 13.5h.01', key: 'keys' }],
  ['rect', { x: '3', y: '17', width: '18', height: '4', rx: '1', key: 'drawer' }],
]);
