import {
  AlertTriangle, ArrowDownToLine, ArrowRightLeft, ArrowUpFromLine, CalendarClock, Coins, HeartPulse, LineChart, type LucideIcon, PackageX,
  ScrollText, ShoppingCart, SlidersHorizontal,
} from 'lucide-react';
import { tx } from '@/lib/i18n/tx';

/** Every inventory report: its tab in the address, its name and the question it answers. */
export interface InventoryReport { value: string; label: string; description: string; icon: LucideIcon; group: 'now' | 'moved' | 'act' }

export const INVENTORY_REPORT_GROUPS: { key: InventoryReport['group']; title: string; description: string }[] = [
  { key: 'now', title: tx('What do I have?'), description: tx('Stock on hand and what it is worth') },
  { key: 'moved', title: tx('What came in and went out?'), description: tx('Movements in the period you choose') },
  { key: 'act', title: tx('What needs attention?'), description: tx('Items to order, use up or correct') },
];

export const INVENTORY_REPORTS: InventoryReport[] = [
  { value: 'valuation', group: 'now', icon: Coins, label: tx('Stock Valuation'), description: tx('What your stock is worth: quantity and value at average cost, by status and category.') },
  { value: 'health', group: 'now', icon: HeartPulse, label: tx('Stock Health'), description: tx('Aging, turnover, days of cover and slow-moving / dead stock per item and location.') },
  { value: 'movements', group: 'moved', icon: ScrollText, label: tx('Stock Movement'), description: tx('Opening, in, out and closing per item — quantity and value.') },
  { value: 'stock_in', group: 'moved', icon: ArrowDownToLine, label: tx('Stock In'), description: tx('Everything received — purchases, direct stock-in, returns, production — with trends and sources.') },
  { value: 'stock_out', group: 'moved', icon: ArrowUpFromLine, label: tx('Stock Out'), description: tx('Everything issued — POS sales, recipe consumption, internal use, supplier returns.') },
  { value: 'damages', group: 'moved', icon: PackageX, label: tx('Damages'), description: tx('Waste, breakage, expiry write-offs and damage/theft adjustments — cost of loss and root causes.') },
  { value: 'adjustments', group: 'moved', icon: SlidersHorizontal, label: tx('Adjustments'), description: tx('Count corrections: gains vs losses, reasons, and who adjusted what.') },
  { value: 'transfers', group: 'moved', icon: ArrowRightLeft, label: tx('Stock Transfers'), description: tx('Stock moved between locations — routes, items and value in transit.') },
  { value: 'analysis', group: 'moved', icon: LineChart, label: tx('Movement Analysis'), description: tx('Flow by movement type, daily trend, top consumed / wasted / received.') },
  { value: 'reorder', group: 'act', icon: ShoppingCart, label: tx('Reorder'), description: tx('Items at or below par with suggested purchase quantities.') },
  { value: 'expiring', group: 'act', icon: CalendarClock, label: tx('Expiring Batches'), description: tx('Batch-tracked stock nearing or past expiry.') },
  { value: 'negative', group: 'act', icon: AlertTriangle, label: tx('Negative Stock'), description: tx('Items sold before being received, and the valuation exposure.') },
];

export const inventoryReportHref = (value: string) => `/inventory/reports?tab=${value}`;
