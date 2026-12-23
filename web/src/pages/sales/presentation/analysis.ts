import type { ReportSlide, SlideCard } from './report';
import type { PresentationData } from './types';

/**
 * Analysis slides of the weekly report (owner decision 2026-12-08): live numbers from the sales analytics endpoint,
 * each with a chart and a written reading of the figures, ordered from the overall picture to the detail.
 * The weekly report builder places them around the owner's hand-made slides.
 */

const nf2 = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const nf0 = new Intl.NumberFormat('en-US', { maximumFractionDigits: 0 });
const MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC'];
const ymd = (iso: string) => { const [y, m, d] = iso.split('-').map(Number); return { y, m, d }; };
const dm = (iso: string) => { const p = ymd(iso); return `${String(p.d).padStart(2, '0')} ${MONTHS[p.m - 1]}`; };
const mon = (iso: string) => { const p = ymd(iso); return `${MONTHS[p.m - 1]} ${p.y}`; };

/** "UGX 12.4M" — short money for tiles and bullets. */
export function compact(v: number, cur: string): string {
  const a = Math.abs(v);
  const [d, u] = a >= 1e9 ? [1e9, 'B'] : a >= 1e6 ? [1e6, 'M'] : a >= 1e4 ? [1e3, 'K'] : [1, ''];
  const n = v / d;
  return `${cur} ${u ? n.toFixed(Math.abs(n) >= 100 ? 0 : 1) : nf0.format(n)}${u}`;
}
const money = (v: number, cur: string) => `${cur} ${nf2.format(v)}`;
const pct = (v: number | null | undefined, digits = 1) => (v == null ? '—' : `${v.toFixed(digits)}%`);
const changePct = (cur: number, prev: number): number | null => (prev ? ((cur - prev) / Math.abs(prev)) * 100 : null);
/** "▲ 12.3%" / "▼ 4.0%" / "new" / "no change". */
export function arrow(change: number | null, current = 1): string {
  if (change == null) return current ? 'new' : 'no change';
  if (Math.abs(change) < 0.05) return 'no change';
  return `${change > 0 ? '▲' : '▼'} ${Math.abs(change).toFixed(1)}%`;
}
const moved = (change: number | null) => (change == null ? 'started' : change >= 0 ? 'rose' : 'fell');
const plural = (n: number, one: string, many = `${one}s`) => `${nf0.format(n)} ${n === 1 ? one : many}`;
const sum = (xs: number[]) => xs.reduce((a, b) => a + b, 0);

const monthIndex = (iso: string) => { const p = ymd(iso); return p.y * 12 + p.m; };
/** What the deck calls its period; the same spans the server compares with the one before. */
export function periodWord({ from, to, days }: { from: string; to: string; days: number }): 'day' | 'week' | 'month' | 'quarter' | 'year' | 'period' {
  const a = ymd(from);
  const monday = new Date(a.y, a.m - 1, a.d).getDay() === 1;
  if (days === 1) return 'day';
  if (days === 7 || (days < 7 && monday)) return 'week';
  if (a.d !== 1) return 'period';
  const span = monthIndex(to) - monthIndex(from) + 1;
  if (span === 1) return 'month';
  if (span <= 3 && a.m % 3 === 1) return 'quarter';
  return span === 12 || (span < 12 && a.m === 1) ? 'year' : 'period';
}

/** "Branch: Kampala · Sales team: Retail", or nothing for the whole company. */
export const filterLine = (data: Pick<PresentationData, 'applied'>) => data.applied.map((a) => `${a.label}: ${a.values.map((v) => v.name).join(', ')}`).join(' · ');

type Base = (id: string, kind: ReportSlide['kind'], label: string, on?: boolean) => ReportSlide;

export interface AnalysisSlides {
  exec: ReportSlide; trend: ReportSlide; mix: ReportSlide; customers: ReportSlide; team: ReportSlide;
  pipeline: ReportSlide; receivables: ReportSlide; forecast: ReportSlide; risks: ReportSlide;
}

export function buildAnalysis(data: PresentationData, base: Base): AnalysisSlides {
  const cur = data.organization.currencyCode;
  const k = data.kpis;
  const period = `${dm(data.period.from)} – ${dm(data.period.to)} ${ymd(data.period.to).y}`;
  const only = filterLine(data);
  const versus = `compared with ${dm(data.previousPeriod.from)} – ${dm(data.previousPeriod.to)}${only && ` · ${only}`}`;
  const margins = !!k.margin;
  const cats = data.categories.filter((c) => c.revenue > 0 || c.previousRevenue > 0);
  const top5Share = sum(data.topCustomers.slice(0, 5).map((c) => c.sharePercent ?? 0));
  const ar = data.receivables;
  const overdueShare = ar.total ? (ar.overdue / ar.total) * 100 : 0;
  const marginPct = k.marginPercent?.current ?? null;
  const marginPts = marginPct != null && k.marginPercent?.previous != null ? marginPct - k.marginPercent.previous : null;

  // ---- 1. executive summary: KPI tiles + key messages
  const tile = (title: string, value: string, change: string): SlideCard => ({ title, body: `${value}\n${change}` });
  const cards: SlideCard[] = [
    tile('Revenue', compact(k.revenue.current, cur), `${arrow(k.revenue.changePercent, k.revenue.current)} vs previous`),
    k.margin
      ? tile('Gross margin', `${compact(k.margin.current, cur)} · ${pct(marginPct)}`, `${arrow(k.margin.changePercent, k.margin.current)} vs previous`)
      : tile('Orders confirmed', compact(k.ordersConfirmed.value, cur), `${plural(k.ordersConfirmed.count, 'order')}`),
    tile('Invoices', nf0.format(k.invoices.current), `${arrow(changePct(k.invoices.current, k.invoices.previous), k.invoices.current)} vs previous`),
    tile('Average invoice', compact(k.averageInvoice.current, cur), `${arrow(k.averageInvoice.changePercent, k.averageInvoice.current)} vs previous`),
    tile('Active customers', nf0.format(k.activeCustomers.current), `${plural(k.newCustomers, 'new customer')}`),
    tile('Collections', compact(k.collections.current, cur), `${arrow(k.collections.changePercent, k.collections.current)} vs previous`),
  ];
  const messages: string[] = [];
  messages.push(`Revenue ${moved(k.revenue.changePercent)}${k.revenue.changePercent == null ? '' : ` ${Math.abs(k.revenue.changePercent).toFixed(1)}%`} to ${money(k.revenue.current, cur)} (previous ${money(k.revenue.previous, cur)}).`);
  if (marginPct != null) {
    messages.push(`Gross margin ${pct(marginPct)}${marginPts == null ? '' : `, ${Math.abs(marginPts) < 0.05 ? 'unchanged' : `${marginPts > 0 ? 'up' : 'down'} ${Math.abs(marginPts).toFixed(1)} pts`} on the previous period`}.`);
  }
  if (cats[0]) messages.push(`${cats[0].label} leads the mix with ${pct(cats[0].sharePercent)} of revenue.`);
  if (data.topCustomers.length) {
    const who = data.topCustomers.length === 1 ? data.topCustomers[0].name : `The top ${Math.min(5, data.topCustomers.length)} customers`;
    messages.push(`${who} made ${pct(top5Share)} of revenue${top5Share >= 60 ? ' — a high concentration to manage' : ''}.`);
  }
  if (k.quotationsIssued.count) messages.push(`${plural(k.quotationsIssued.count, 'quotation')} issued worth ${compact(k.quotationsIssued.value, cur)}; ${pct(k.quotationsIssued.conversionPercent)} converted to orders.`);
  if (ar.overdue > 0) messages.push(`${money(ar.overdue, cur)} overdue (${pct(overdueShare)} of receivables) across ${plural(ar.overdueCustomers, 'customer')}.`);
  const exec: ReportSlide = {
    ...base('exec', 'exec', 'Executive summary'),
    title: 'EXECUTIVE SUMMARY', subtitle: `${period}, ${versus}`, heading: 'KEY MESSAGES',
    cards, list: messages.slice(0, 6), note: `Revenue = invoiced sales net of returns, before tax.${margins ? ' Margin = revenue less cost of goods sold.' : ''}`,
  };

  // ---- 2. revenue and margin trend
  const buckets = data.trend.buckets;
  const bucketLabel = (b: { from: string; to: string }) => (data.trend.granularity === 'month' ? mon(b.from) : `${dm(b.from)}–${dm(b.to)}`);
  const revs = buckets.map((b) => b.revenue);
  const last = revs[revs.length - 1] ?? 0;
  const prior = revs.slice(0, -1);
  const avgPrior = prior.length ? sum(prior) / prior.length : 0;
  const bestIdx = revs.length ? revs.indexOf(Math.max(...revs)) : -1;
  const ups = revs.slice(1).filter((v, i) => v > revs[i]).length;
  const trend: ReportSlide = {
    ...base('trend', 'analysis', margins ? 'Revenue & margin trend' : 'Revenue trend', buckets.length > 1),
    title: margins ? 'REVENUE & MARGIN TREND' : 'REVENUE TREND',
    subtitle: `${margins ? 'Revenue and gross margin' : 'Revenue'} ${data.trend.granularity === 'month' ? 'per month' : `over the last ${buckets.length} ${periodWord(data.period)}s`}`,
    heading: 'ANALYSIS',
    text: buckets.length > 1
      ? `The latest period brought ${money(last, cur)}, ${avgPrior ? `${Math.abs(changePct(last, avgPrior) ?? 0).toFixed(1)}% ${last >= avgPrior ? 'above' : 'below'} the average of the earlier periods (${money(avgPrior, cur)})` : 'the first sales in the window'}.`
      : 'Not enough history yet for a trend.',
    list: [
      ...(bestIdx >= 0 ? [`Best period: ${bucketLabel(buckets[bestIdx])} with ${compact(revs[bestIdx], cur)}.`] : []),
      `Revenue grew in ${ups} of ${Math.max(0, revs.length - 1)} period-to-period steps.`,
      ...(margins ? [`Margin held at ${pct(sum(revs) ? (sum(buckets.map((b) => b.margin ?? 0)) / sum(revs)) * 100 : null)} of revenue across the window.`] : []),
    ],
    chart: {
      type: 'bar', title: '', xTitle: '', yTitle: `Amount (${cur})`, series: `Revenue (${cur})`, labels: buckets.map(bucketLabel), values: revs,
      ...(margins ? { series2: `Gross margin (${cur})`, values2: buckets.map((b) => b.margin ?? 0) } : {}),
    },
  };

  // ---- 3. sales mix by category
  const mixCats = cats.slice(0, 6);
  const other = sum(cats.slice(6).map((c) => c.revenue));
  const growing = cats.filter((c) => c.changePercent != null && c.revenue > 0).sort((a, b) => (b.changePercent ?? 0) - (a.changePercent ?? 0));
  const best = growing[0];
  const worst = growing.length > 1 ? growing[growing.length - 1] : undefined;
  const mix: ReportSlide = {
    ...base('mix', 'analysis', 'Sales mix by category', cats.length > 0),
    title: 'SALES MIX BY CATEGORY', subtitle: 'Share of revenue and change on the previous period', heading: 'ANALYSIS',
    text: cats[0]
      ? `${cats[0].label} is the largest category with ${money(cats[0].revenue, cur)} (${pct(cats[0].sharePercent)} of revenue).`
        + (best && (best.changePercent ?? 0) > 0 ? ` ${best.label} grew fastest (${arrow(best.changePercent)}).` : '')
        + (worst && (worst.changePercent ?? 0) < 0 ? ` ${worst.label} declined (${arrow(worst.changePercent)}) and needs attention.` : '')
      : 'No category sales in this period.',
    list: cats.slice(0, 5).map((c) => `${c.label}: ${compact(c.revenue, cur)} · ${pct(c.sharePercent)} · ${arrow(c.changePercent, c.revenue)}${margins ? ` · margin ${pct(c.marginPercent)}` : ''}`),
    chart: {
      type: 'doughnut', title: '', xTitle: '', yTitle: '', series: `Revenue (${cur})`,
      labels: [...mixCats.map((c) => c.label), ...(other > 0 ? ['Other'] : [])], values: [...mixCats.map((c) => c.revenue), ...(other > 0 ? [other] : [])],
    },
  };

  // ---- 4. customers
  const top = data.topCustomers.slice(0, 8);
  const risers = data.topCustomers.filter((c) => (c.changePercent ?? 0) > 0).length;
  const fallers = data.topCustomers.filter((c) => c.changePercent != null && c.changePercent < 0);
  const customers: ReportSlide = {
    ...base('customers', 'analysis', 'Top customers', top.length > 0),
    title: 'TOP CUSTOMERS', subtitle: `Revenue by customer · ${plural(k.activeCustomers.current, 'active customer')}, ${nf0.format(k.newCustomers)} new`, heading: 'ANALYSIS',
    text: top[0]
      ? `${top[0].name} is the largest customer with ${money(top[0].revenue, cur)} (${pct(top[0].sharePercent)} of revenue).`
        + (top.length > 1 ? ` The top ${Math.min(5, top.length)} together made ${pct(top5Share)}.` : '')
        + (top5Share >= 60 ? ' Revenue depends on a few accounts: widen the customer base.' : '')
      : 'No invoiced customers in this period.',
    list: [
      risers ? `${plural(risers, 'top customer')} bought more than in the previous period.` : 'None of the top customers bought more than in the previous period.',
      ...fallers.slice(0, 2).map((c) => `${c.name} bought less (${arrow(c.changePercent)}): follow up.`),
      `Average invoice ${money(k.averageInvoice.current, cur)} (${arrow(k.averageInvoice.changePercent, k.averageInvoice.current)}).`,
    ],
    chart: { type: 'barH', title: '', xTitle: '', yTitle: '', series: `Revenue (${cur})`, labels: top.map((c) => c.name), values: top.map((c) => c.revenue) },
  };

  // ---- 5. sales team
  const people = data.salespeople.slice(0, 8);
  const lead = people[0];
  const bestMargin = [...people].filter((p) => p.marginPercent != null).sort((a, b) => (b.marginPercent ?? 0) - (a.marginPercent ?? 0))[0];
  const team: ReportSlide = {
    ...base('team', 'analysis', 'Sales team performance', people.length > 0),
    title: 'SALES TEAM PERFORMANCE', subtitle: margins ? 'Revenue and gross margin by salesperson' : 'Revenue by salesperson', heading: 'ANALYSIS',
    text: lead
      ? `${lead.name} led the team with ${money(lead.revenue, cur)} from ${plural(lead.invoices, 'invoice')} to ${plural(lead.customers, 'customer')}.`
        + (bestMargin && bestMargin !== lead ? ` ${bestMargin.name} kept the best margin (${pct(bestMargin.marginPercent)}).` : '')
      : 'No sales recorded by salesperson in this period.',
    list: people.slice(0, 5).map((p) => `${p.name}: ${compact(p.revenue, cur)}${margins ? ` · margin ${pct(p.marginPercent)}` : ''} · ${plural(p.customers, 'customer')}`),
    chart: {
      type: 'bar', title: '', xTitle: '', yTitle: `Amount (${cur})`, series: `Revenue (${cur})`, labels: people.map((p) => p.name), values: people.map((p) => p.revenue),
      ...(margins ? { series2: `Gross margin (${cur})`, values2: people.map((p) => p.margin ?? 0) } : {}),
    },
  };

  // ---- 6. pipeline and conversion
  const pl = data.pipeline;
  const pipeline: ReportSlide = {
    ...base('pipeline', 'analysis', 'Pipeline & conversion', !!pl && pl.open.count + pl.won.count + pl.lost.count + k.quotationsIssued.count > 0),
    title: 'PIPELINE & CONVERSION', subtitle: 'Open opportunities by stage, quotations and orders', heading: 'ANALYSIS',
    text: !pl ? 'Opportunities belong to no branch, so this deck leaves them out.' : `${plural(pl.open.count, 'open opportunity', 'open opportunities')} worth ${money(pl.open.value, cur)} (${money(pl.open.weighted, cur)} weighted by probability).`
      + ` Win rate ${pct(pl.winRatePercent)}: ${pl.won.count} won (${compact(pl.won.value, cur)}), ${pl.lost.count} lost (${compact(pl.lost.value, cur)}).`,
    list: [
      `${plural(k.quotationsIssued.count, 'quotation')} issued (${compact(k.quotationsIssued.value, cur)}), ${pct(k.quotationsIssued.conversionPercent)} converted.`,
      `${plural(k.ordersConfirmed.count, 'order')} confirmed worth ${compact(k.ordersConfirmed.value, cur)} (previous ${k.ordersConfirmed.previousCount}).`,
      ...(pl ? [`${plural(pl.newLeads, 'new lead')} and ${plural(pl.newOpportunities, 'new opportunity', 'new opportunities')} this period.`] : []),
      ...(pl?.topOpen ?? []).slice(0, 2).map((o) => `${o.customer ?? o.name}: ${compact(o.amount, cur)} at ${o.probability}% (${o.stage}).`),
    ],
    chart: { type: 'bar', title: '', xTitle: '', yTitle: `Value (${cur})`, series: `Open value (${cur})`, labels: (pl?.byStage ?? []).map((st) => st.stage), values: (pl?.byStage ?? []).map((st) => st.value) },
  };

  // ---- 7. receivables and collections
  const receivables: ReportSlide = {
    ...base('receivables', 'analysis', 'Receivables & collections', ar.total > 0 || k.collections.current > 0),
    title: 'RECEIVABLES & COLLECTIONS', subtitle: 'Open customer balances by age and cash collected', heading: 'ANALYSIS',
    text: ar.overdue > 0
      ? `Customers owe ${money(ar.total, cur)}; ${money(ar.overdue, cur)} (${pct(overdueShare)}) is overdue across ${plural(ar.overdueCustomers, 'customer')}.`
      : `Customers owe ${money(ar.total, cur)}; nothing is overdue.`,
    list: [
      `Collected ${money(k.collections.current, cur)} this period (${arrow(k.collections.changePercent, k.collections.current)}).`,
      `Collections were ${pct(k.revenue.current ? (k.collections.current / k.revenue.current) * 100 : null)} of revenue invoiced in the period.`,
      ...(overdueShare >= 30 ? ['More than 30% of receivables is overdue: prioritise collection calls.'] : []),
    ],
    chart: { type: 'bar', title: '', xTitle: '', yTitle: `Amount (${cur})`, series: `Open balance (${cur})`, labels: ar.aging.map((a) => a.bucket), values: ar.aging.map((a) => a.amount) },
  };

  // ---- 8. forecast
  const fm = data.forecast.months;
  const forecast: ReportSlide = {
    ...base('forecast', 'analysis', 'Outlook', fm.length > 0),
    title: 'OUTLOOK — NEXT MONTHS', subtitle: 'Expected revenue from the run rate, open orders, weighted quotations and agreements', heading: 'ANALYSIS',
    text: fm.length
      ? `We expect about ${money(sum(fm.map((m) => m.expected)), cur)} over the next ${plural(fm.length, 'month')}, ${compact(fm[0].expected, cur)} of it in ${mon(`${fm[0].month}-01`.slice(0, 10))}.`
      : 'No forecast available.',
    list: fm.map((m) => `${mon(`${m.month}-01`.slice(0, 10))}: ${compact(m.expected, cur)} (${m.invoiced ? `${compact(m.invoiced, cur)} already invoiced, ` : ''}run rate ${compact(m.runRate, cur)}, open orders ${compact(m.openOrders, cur)})`),
    note: `Quotations are weighted by the recent conversion rate (${pct(data.forecast.conversionRate)}).`,
    chart: {
      type: 'bar', title: '', xTitle: '', yTitle: `Amount (${cur})`, series: `Expected (${cur})`, series2: `Run rate (${cur})`,
      labels: fm.map((m) => mon(`${m.month}-01`.slice(0, 10))), values: fm.map((m) => m.expected), values2: fm.map((m) => m.runRate),
    },
  };

  // ---- 9. risks
  const sev = { critical: 'CRITICAL', warning: 'WARNING', info: 'NOTE' } as const;
  const advice = data.advisories ?? [];
  const risks: ReportSlide = {
    ...base('risks', 'analysis', 'Risks & recommended actions', !!data.advisories),
    title: 'RISKS & RECOMMENDED ACTIONS', subtitle: 'Flagged by the sales advisor from the live data', heading: 'WHAT NEEDS ATTENTION',
    text: !data.advisories ? 'The sales advisor looks at the whole company, so a filtered deck leaves its advice out.' : advice.length ? '' : 'No risks were flagged this period.',
    list: advice.slice(0, 6).map((a) => `${sev[a.severity] ?? a.severity.toUpperCase()} — ${a.title}: ${a.detail}`),
  };

  return { exec, trend, mix, customers, team, pipeline, receivables, forecast, risks };
}
