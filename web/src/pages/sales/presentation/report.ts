import { buildAnalysis, filterLine, periodWord } from './analysis';
import type { PresentationCategory, PresentationData } from './types';
import { companyClock } from '@/lib/dates';

/**
 * Weekly sales & marketing report deck — a faithful replica of the owner's hand-made
 * `presentation/presentation-real.pptx`, pre-filled from the sales analytics endpoint.
 * Every slide is plain data so the page can preview it, edit it in a dialog and export it to PPTX.
 */

export type SlideKind =
  | 'cover' | 'exec' | 'summary' | 'analysis' | 'catTable' | 'catChart' | 'catCompare' | 'lost' | 'visits'
  | 'market' | 'progress' | 'digital' | 'results' | 'objectives' | 'plan' | 'custom';

/** Arrangement of a user-added ('custom') slide. */
export type CustomLayout = 'bullets' | 'textImage' | 'imageText' | 'image' | 'table' | 'chart' | 'chartText' | 'cards';

export const CUSTOM_LAYOUTS: Array<{ key: CustomLayout; label: string }> = [
  { key: 'bullets', label: 'Title + bullet points' },
  { key: 'textImage', label: 'Text left, image right' },
  { key: 'imageText', label: 'Image left, text right' },
  { key: 'image', label: 'Full-slide image with caption' },
  { key: 'table', label: 'Table' },
  { key: 'chart', label: 'Chart' },
  { key: 'chartText', label: 'Chart + commentary' },
  { key: 'cards', label: 'Four cards' },
];

export interface SlideTable { header: string[]; rows: string[][]; total?: string[] }
/** How a chart draws: columns (default), horizontal bars, a line or a doughnut. */
export type ChartType = 'bar' | 'barH' | 'line' | 'doughnut';
export interface SlideChart {
  title: string; xTitle: string; yTitle: string; series: string; labels: string[]; values: number[];
  type?: ChartType;
  /** Optional second series drawn next to the first (same labels). */
  series2?: string; values2?: number[];
}
export interface SlideCard { title: string; body: string }

export interface ReportSlide {
  id: string;
  kind: SlideKind;
  /** Short caption under the thumbnail. */
  label: string;
  on: boolean;
  title: string;
  /** Sub-heading / strap line under the title. */
  subtitle: string;
  /** Second panel heading (e.g. "KEY OBSERVATION", "GRANITE SALES UPDATE"). */
  heading: string;
  /** Main free text (observation, update, response). */
  text: string;
  /** Footer / caption line. */
  note: string;
  table?: SlideTable;
  chart?: SlideChart;
  cards?: SlideCard[];
  list?: string[];
  /** Image data URLs or public paths; slot meaning depends on the kind. */
  images?: string[];
  /** Cover / header key-value fields. */
  meta?: Record<string, string>;
  /** Only for kind 'custom'. */
  layout?: CustomLayout;
}

/** A slide the presenter added; it sits after the generated slide `after` ('' = at the end). */
export interface ExtraSlide extends ReportSlide {
  kind: 'custom'; after: string;
  /** The deck it was written for, by name: what somebody typed on it does not follow the period. */
  made?: string;
}

let seq = 0;
/** New blank user slide with sensible placeholder content for its layout. */
export function newCustomSlide(layout: CustomLayout, after: string): ExtraSlide {
  const id = `custom-${Date.now().toString(36)}-${(seq++).toString(36)}`;
  const s: ExtraSlide = { id, kind: 'custom', layout, after, label: 'Custom slide', on: true, title: 'New slide', subtitle: '', heading: '', text: '', note: '' };
  if (layout === 'bullets' || layout === 'textImage' || layout === 'imageText' || layout === 'chartText') s.list = ['First point', 'Second point', 'Third point'];
  if (layout === 'textImage' || layout === 'imageText' || layout === 'image') s.images = [''];
  if (layout === 'table') s.table = { header: ['Item', 'Value', 'Comment'], rows: [['', '', ''], ['', '', '']] };
  if (layout === 'chart' || layout === 'chartText') s.chart = { title: '', xTitle: '', yTitle: '', series: 'Value', labels: ['A', 'B', 'C'], values: [10, 20, 15] };
  if (layout === 'cards') s.cards = [1, 2, 3, 4].map((i) => ({ title: `Card ${i}`, body: '' }));
  return s;
}

/** Fills in the fields a layout needs when the presenter switches layout on an existing custom slide. */
export function relayout(s: ReportSlide, layout: CustomLayout): SlideEdit {
  const blank = newCustomSlide(layout, '');
  return {
    layout,
    list: s.list ?? blank.list, images: s.images?.length ? s.images : blank.images,
    table: s.table ?? blank.table, chart: s.chart ?? blank.chart, cards: s.cards ?? blank.cards,
  };
}

/** Places the presenter's extra slides after their anchor slide (unknown anchors go to the end). */
export function mergeExtras(slides: ReportSlide[], extras: ExtraSlide[]): ReportSlide[] {
  const ids = new Set(slides.map((s) => s.id));
  const out: ReportSlide[] = [];
  const chainAfter = (id: string) => {
    for (const x of extras.filter((e) => e.after === id)) { out.push(x); chainAfter(x.id); }
  };
  chainAfter('');
  const head = out.splice(0);
  for (const s of slides) { out.push(s); chainAfter(s.id); }
  const placed = new Set(out.map((s) => s.id));
  const orphans = extras.filter((e) => !placed.has(e.id) && !head.some((h) => h.id === e.id) && !ids.has(e.after));
  return [...out, ...head, ...orphans];
}

/** Fields a user may override; ids are stable across data reloads so edits survive a date change. */
export type SlideEdit = Partial<Omit<ReportSlide, 'id' | 'kind'>>;

export interface ReportInput {
  data: PresentationData;
  /** The period before the previous one, for the comparison of three; without it two are compared. */
  older: PresentationData | null;
  /** The month up to the end of a shorter period, for its "Month" column. */
  month: PresentationData | null;
  presenter: string;
}

// ---------------------------------------------------------------- formatting

const MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MAY', 'JUN', 'JUL', 'AUG', 'SEP', 'OCT', 'NOV', 'DEC'];
const nf2 = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const nfq = new Intl.NumberFormat('en-US', { maximumFractionDigits: 2 });
const nfShare = (v: number | null | undefined) => (v == null ? '0.0%' : `${v.toFixed(1)}%`);
export const money2 = (v: number) => nf2.format(v);
export const quantity = (v: number | null | undefined) => (v == null ? '0.0' : v === 0 ? '0.0' : nfq.format(v));

const parts = (iso: string) => { const [y, m, d] = iso.split('-').map(Number); return { y, m, d }; };
/** "2026-10-19" → "19 OCT". */
export const dayMon = (iso: string) => { const p = parts(iso); return `${String(p.d).padStart(2, '0')} ${MONTHS[p.m - 1]}`; };
/** Cover range: "19oct–23oct 2026". */
export function coverRange(from: string, to: string): string {
  const a = parts(from); const b = parts(to);
  const f = (p: { d: number; m: number }) => `${p.d}${MONTHS[p.m - 1].toLowerCase()}`;
  return a.y === b.y ? `${f(a)}–${f(b)} ${b.y}` : `${f(a)} ${a.y}–${f(b)} ${b.y}`;
}
/** Report date "02-NOV-2026". */
export const reportDate = (d = companyClock()) => `${String(d.getDate()).padStart(2, '0')}-${MONTHS[d.getMonth()]}-${d.getFullYear()}`;
const periodLabel = (from: string, to: string) => (parts(from).y === parts(to).y ? `${dayMon(from)} - ${dayMon(to)}` : `${dayMon(from)} ${parts(from).y} - ${dayMon(to)} ${parts(to).y}`);

/** The month up to the end of a period shorter than one; null for a longer period, which is compared with the one before instead. */
export function monthToDate(data: PresentationData): { from: string; to: string } | null {
  if (!['day', 'week'].includes(periodWord(data.period))) return null;
  const p = parts(data.period.to);
  return { from: `${p.y}-${String(p.m).padStart(2, '0')}-01`, to: data.period.to };
}

/** "WEEKLY ACTIVITY REPORT", "MONTHLY …"; any other days have no name. */
const ACTIVITY = { day: 'DAILY ', week: 'WEEKLY ', month: 'MONTHLY ', quarter: 'QUARTERLY ', year: 'ANNUAL ', period: '' };

const first = (name: string) => name.split(/\s+/)[0] ?? name;
const title = (s: string) => s.replace(/\b\w/g, (c) => c.toUpperCase());
const UNIT: Record<string, string> = { 'm²': 'M²', m2: 'M²', t: 'TON', ton: 'TON', pc: 'PCS', pcs: 'PCS', rm: 'M', m: 'M', trip: 'TRIPS' };
const unitLabel = (u: string | null) => (u ? UNIT[u.toLowerCase()] ?? u.toUpperCase() : 'QTY');
/** Strip a "Granite slab - " style prefix so product rows read like the hand-made deck. */
const productName = (label: string) => (label.includes(' - ') ? label.split(' - ').slice(1).join(' - ') : label).toUpperCase();

/** Categories that get the 3-slide treatment (table, chart, comparison), largest first. */
export const deckCategories = (data: PresentationData) =>
  data.categories.filter((c) => c.key !== '__other' && c.products.length > 0).slice(0, 6);

// ---------------------------------------------------------------- builder

/**
 * Builds the weekly report with live numbers: the hand-made report's slides (19 for three categories) with the
 * analysis slides (executive summary, trend, mix, customers, team, pipeline, receivables, outlook, risks) merged in.
 */
export function buildReport({ data, older, month, presenter }: ReportInput): ReportSlide[] {
  const cur = data.organization.currencyCode;
  const org = data.organization.name;
  const short = title(first(org).toLowerCase());
  const k = data.kpis;
  const slides: ReportSlide[] = [];
  const word = periodWord(data.period);
  const only = filterLine(data);
  const base = (id: string, kind: SlideKind, label: string, on = true): ReportSlide =>
    ({ id, kind, label, on, title: '', subtitle: '', heading: '', text: '', note: '' });

  // 1 — cover
  slides.push({
    ...base('cover', 'cover', 'Cover'),
    title: `${short}  Sales & Marketing overview|  ${coverRange(data.period.from, data.period.to)}${only && `\n${only}`}`,
    meta: { logoText: org.toUpperCase(), logoSub: 'GROUP' },
    images: ['', '/presentation/cover.jpg'],
  });

  // analysis slides (live data, general → detailed) are placed between the hand-made report slides
  const an = buildAnalysis(data, base);
  slides.push(an.exec);

  // 2 — weekly activity report + commercial summary
  const visits = (d: PresentationData | null) => (d?.activities ? Object.values(d.activities.counts).reduce((a, b) => a + Number(b), 0) : null);
  const meetings = (d: PresentationData | null) => (d?.activities ? Number(d.activities.counts.meeting ?? 0) : null);
  const m = month;
  const upcoming = data.activities?.upcoming ?? [];
  const reasons = [...new Set(data.lostBusiness.map((l) => l.reason).filter(Boolean) as string[])];
  const s = (v: number | null | undefined) => (v == null ? '' : String(v));
  const monthly = monthToDate(data) !== null;
  const activity = `${ACTIVITY[word]}ACTIVITY REPORT`;
  slides.push({
    ...base('summary', 'summary', activity.charAt(0) + activity.slice(1).toLowerCase()),
    title: `${activity} — ${org.toUpperCase()}`,
    heading: '1.COMMERCIAL SUMMARY',
    meta: { submittedBy: presenter, role: 'Acting Sales & Marketing', reportDate: reportDate() },
    table: {
      header: ['Metric', `This ${title(word)}`, monthly ? 'Month' : `Previous ${title(word)}`, 'Comment'],
      rows: [
        ['Visitors', s(visits(data)), s(visits(m)), ''],
        ['Site visits completed', s(meetings(data)), s(meetings(m)), ''],
        ['Quotes issued', s(k.quotationsIssued.count), s(monthly ? m?.kpis.quotationsIssued.count : k.quotationsIssued.previousCount), ''],
        ['Orders confirmed', s(k.ordersConfirmed.count), s(monthly ? m?.kpis.ordersConfirmed.count : k.ordersConfirmed.previousCount), ''],
        ['Orders lost', s(k.ordersLost.count), s(m?.kpis.ordersLost.count), reasons.join('\n')],
        [`Revenue confirmed (${cur})`, money2(k.revenue.current), monthly ? (m ? money2(m.kpis.revenue.current) : '') : money2(k.revenue.previous), 'Invoiced sales, net of returns'],
        ['', '', '', ''], ['', '', '', ''], ['', '', '', ''],
      ],
    },
  });

  slides.push(an.trend, an.mix);

  // 3.. — per category: performance table, revenue breakdown chart, 3-period comparison
  const cats = deckCategories(data);
  let n = 1;
  cats.forEach((c, i) => {
    const on = i < 3;
    const id = c.key ?? 'uncat';
    const L = c.label.toUpperCase();
    const others = c.productCount - c.products.length;
    const rest = c.revenue - c.products.reduce((a, p) => a + p.revenue, 0);
    const restQty = c.quantity == null ? null : c.quantity - c.products.reduce((a, p) => a + p.quantity, 0);
    // products in different units are not added up; each then names its own
    const qty = (p: { quantity: number; unit: string | null }) => (c.quantity == null && p.unit ? `${quantity(p.quantity)} ${unitLabel(p.unit)}` : quantity(p.quantity));
    const share = (v: number) => nfShare(c.revenue ? (v / c.revenue) * 100 : 0);
    slides.push({
      ...base(`cat-table-${id}`, 'catTable', `${c.label} — performance`, on),
      title: `${n++}.${L} SALES PERFORMANCE`,
      subtitle: 'Product volume, revenue and revenue contribution',
      note: 'Revenue % = Product revenue ÷ Total revenue × 100',
      table: {
        header: [`${L} / PRODUCT ITEM`, `${c.unit === 'pc' ? 'QUANTITY' : 'VOLUME'} (${unitLabel(c.unit)})`, `TOTAL REVENUE (${cur})`, '(%) share'],
        rows: [
          ...c.products.map((p) => [productName(p.label), qty(p), money2(p.revenue), share(p.revenue)]),
          ...(others > 0 ? [[`${others} OTHER PRODUCT${others === 1 ? '' : 'S'}`, restQty == null ? '' : quantity(restQty), money2(rest), share(rest)]] : []),
        ],
        total: ['TOTAL', c.quantity == null ? '' : quantity(c.quantity), money2(c.revenue), '100%'],
      },
    });
    slides.push({
      ...base(`cat-chart-${id}`, 'catChart', `${c.label} — revenue chart`, on),
      title: `${n++}.${L} PRODUCT REVENUE COMPARISON`,
      subtitle: c.products.map((p) => productName(p.label)).join('  •  '),
      heading: 'KEY OBSERVATION',
      text: observation(c, cur),
      chart: {
        title: `${c.label} Product Revenue Breakdown (${cur})`, xTitle: `${c.label} Item / Specification`, yTitle: `Revenue (${cur})`,
        series: `Total Revenue (${cur})`, labels: c.products.map((p) => productName(p.label)), values: c.products.map((p) => p.revenue),
      },
    });
    const olderCat = older?.categories.find((x) => x.key === c.key);
    const spans = [
      ...(older ? [{ label: periodLabel(older.period.from, older.period.to), value: olderCat?.revenue ?? 0 }] : []),
      { label: periodLabel(data.previousPeriod.from, data.previousPeriod.to), value: c.previousRevenue },
      { label: periodLabel(data.period.from, data.period.to), value: c.revenue },
    ];
    slides.push({
      ...base(`cat-compare-${id}`, 'catCompare', `${c.label} — ${spans.length}-${word} comparison`, on),
      title: `${n++}. ${L} SALES COMPARISON`,
      heading: `${L} SALES UPDATE`,
      text: comparisonText(c, older ? olderCat?.revenue ?? 0 : null, cur, word, before(data)),
      note: `LAST ${spans.length} ${word.toUpperCase()}S GRAPH`,
      chart: { title: '', xTitle: '', yTitle: '', series: 'SALES', labels: spans.map((w) => w.label), values: spans.map((w) => w.value) },
    });
  });

  slides.push(an.customers, an.team, an.pipeline);

  // lost sales opportunities
  const lostRows = data.lostBusiness.map((l) => [
    l.customer ?? '—',
    `${l.kind === 'order' ? 'Sales order' : 'Quotation'} ${l.number} — ${cur} ${money2(l.value)}`,
    l.reason ?? (l.kind === 'order' ? 'Order cancelled' : 'Quotation not accepted'),
  ]);
  for (const r of data.pipeline?.lostReasons ?? []) lostRows.push(['CRM opportunities', `${r.count} opportunit${r.count === 1 ? 'y' : 'ies'} worth ${cur} ${money2(r.value)}`, r.reason]);
  slides.push({
    ...base('lost', 'lost', 'Lost sales opportunities'),
    title: 'LOST SALES OPPORTUNITIES',
    subtitle: 'Summary of customers and products not secured',
    table: { header: ['Customer', 'Lost Product(s)', 'Reason / Remarks'], rows: lostRows.length ? lostRows.slice(0, 6) : [['No lost orders this period', '', '']] },
  });

  slides.push(an.receivables, an.forecast, an.risks);

  // marketing update — sites visited
  const visited = [...new Set([...(data.activities?.highlights ?? []), ...upcoming].map((a) => a.subject).filter(Boolean) as string[])];
  slides.push({
    ...base('visits', 'visits', 'Marketing update — visits', !!data.activities),
    title: `${3 * Math.min(3, cats.length) + 2}. Marketing update`,
    heading: 'Visiting the following office & Sites',
    list: visited.slice(0, 5).map((v) => v.toUpperCase()),
    images: ['', '', '', ''],
  });

  // market update — open pipeline
  const nextFor = (customer: string | null) => upcoming.find((a) => a.subject && a.subject === customer);
  slides.push({
    ...base('market', 'market', 'Market update', !!data.pipeline),
    title: 'MARKET UPDATE',
    subtitle: 'Sales pipeline – customer engagement, quotations and follow-up',
    note: 'Priority: Maintain customer contact and follow up on all submitted quotations.',
    table: {
      header: ['Customer', 'Market Update', 'Current Status / Next Action'],
      rows: (data.pipeline?.topOpen ?? []).slice(0, 4).map((o) => {
        const next = nextFor(o.customer);
        return [
          o.customer ?? o.name,
          `${o.name}. Estimated value ${cur} ${money2(o.amount)} (${o.probability}% probability).`,
          `${o.stage}. ${next ? `${next.title}${next.date ? ` (${dayMon(next.date)})` : ''}.` : 'Follow-up ongoing.'}${o.expectedClose ? ` Expected close ${dayMon(o.expectedClose)}.` : ''}`,
        ];
      }),
    },
  });

  // market update — sales progress
  const won = data.topCustomers.slice(0, 2);
  const progressRows = 3; // keeps the table clear of the key-achievement box
  slides.push({
    ...base('progress', 'progress', 'Sales progress'),
    title: 'MARKET UPDATE – SALES PROGRESS',
    subtitle: 'Confirmed agreement and upcoming customer engagement',
    heading: 'KEY ACHIEVEMENT',
    text: `${k.ordersConfirmed.count} order${k.ordersConfirmed.count === 1 ? '' : 's'} confirmed  •  ${cur} ${money2(k.ordersConfirmed.value)} order value  •  ${cur} ${money2(k.collections.current)} collected`,
    note: 'Next focus: Convert pending quotations into confirmed orders and progress the scheduled discussions.',
    table: {
      header: ['Customer', 'Opportunity / Progress', 'Status / Next Action'],
      rows: [
        ...won.map((c) => [c.name, `Invoiced ${cur} ${money2(c.revenue)} across ${c.invoices} invoice${c.invoices === 1 ? '' : 's'} (${nfShare(c.sharePercent)} of revenue).`, 'Delivery in progress. Keep the account active with follow-up orders.']),
        ...upcoming.filter((a) => a.subject && !won.some((c) => c.name === a.subject)).slice(0, 2)
          .map((a) => [a.subject ?? '', a.title, `Scheduled${a.date ? ` for ${dayMon(a.date)}` : ''}.`]),
      ].slice(0, progressRows),
    },
  });

  // digital marketing (commentary — defaults mirror the reference deck, edit freely)
  slides.push({
    ...base('digital', 'digital', 'Digital marketing update'),
    title: 'DIGITAL MARKETING UPDATE',
    subtitle: 'Marketing activities, platform development and customer response',
    note: 'Focus: Build consistent online visibility and present our construction materials to a wider audience.',
    cards: [
      { title: '1. Previous activity', body: 'A new marketing flyer was prepared as part of our earlier marketing activities.' },
      { title: '2. Tik Tok activation', body: 'We have continued our digital marketing efforts by starting product promotion on Tik Tok.' },
      { title: '3. Content development', body: 'We have begun publishing selected product videos supported by AI-assisted posts. The initiative is still at an early stage.' },
      { title: '4. Expansion plan', body: 'We plan to strengthen our digital marketing and expand our activities on Facebook and Instagram.' },
    ],
    images: [''],
  });
  slides.push({
    ...base('results', 'results', 'Digital marketing — results'),
    title: 'DIGITAL MARKETING – RESULTS & NEXT STEPS',
    subtitle: 'Early response from TikTok and planned follow-up',
    heading: 'EARLY POSITIVE RESPONSE',
    text: 'Tik Tok has started generating positive engagement.\nWe are receiving inquiries, particularly from resellers interested in our products.',
    note: 'Management comment: Digital marketing is beginning to create visibility, engagement and potential reseller opportunities.',
    list: [
      'Continue publishing product videos and AI-supported posts.',
      'Strengthen consistency on Tik Tok.',
      'Expand product promotion on Facebook and Instagram.',
      'Follow up on reseller inquiries and convert interest into sales.',
    ],
  });
  slides.push({
    ...base('objectives', 'objectives', 'Marketing objectives'),
    title: 'MARKETING OBJECTIVES',
    subtitle: 'Customer service, quotation follow-up and sales conversion',
    note: 'Overall objective: Build customer confidence, strengthen relationships and increase sales conversion.',
    cards: [
      { title: '1. Strengthen customer relationships', body: 'Maintain regular contact with all customers we have visited and engaged, and understand their requirements.' },
      { title: '2. Deliver excellent service', body: 'Continue improving the quality, efficiency and speed of our customer service.' },
      { title: '3. Follow up on quotations', body: 'Closely follow up with customers who have received quotations and respond promptly to their questions.' },
      { title: '4. Convert opportunities into sales', body: 'Make every reasonable effort to secure orders and turn customer interest into confirmed business.' },
    ],
  });
  slides.push({
    ...base('plan', 'plan', 'Marketing action plan'),
    title: 'MARKETING ACTION PLAN',
    subtitle: 'Key priorities to achieve our marketing objectives',
    note: 'Management focus: Deliver reliable service and turn submitted quotations into confirmed orders.',
    table: {
      header: ['Priority', 'Planned Action', 'Expected Outcome'],
      rows: [
        ['Customer engagement', 'Maintain regular communication with visited and existing customers.', 'Stronger customer relationships'],
        ['Service quality', 'Provide timely, efficient and professional service.', 'Higher customer satisfaction'],
        ['Quotation follow-up', 'Contact customers who received quotations and address their feedback.', 'Faster customer decisions'],
        ['Sales conversion', 'Negotiate, resolve concerns and follow up until a decision is reached.', 'More confirmed orders'],
      ],
    },
  });
  return slides;
}

function observation(c: PresentationCategory, cur: string): string {
  const [top, ...rest] = c.products;
  if (!top || c.revenue <= 0) return `No ${c.label.toLowerCase()} sales were invoiced in this period.`;
  const share = c.revenue ? ((top.revenue / c.revenue) * 100).toFixed(1) : '0';
  const low = rest.filter((p) => c.revenue && p.revenue / c.revenue < 0.05).map((p) => productName(p.label).toLowerCase());
  return `${title(productName(top.label).toLowerCase())} is our leading ${c.label.toLowerCase()} product with ${share}% of category revenue (${cur} ${money2(top.revenue)}).`
    + (low.length ? ` Sales of ${low.slice(0, 3).join(', ')} remain low and need attention.` : '');
}

/** What the figures are compared with, in words: a period still running has the same days of the one before beside it. */
export function before(data: Pick<PresentationData, 'period' | 'previousPeriod'>): string {
  const word = periodWord(data.period);
  if (word === 'day') return 'the day before';
  const a = parts(data.previousPeriod.to);
  const next = new Date(a.y, a.m - 1, a.d + 1);
  const p = parts(data.period.from);
  const whole = next.getFullYear() === p.y && next.getMonth() + 1 === p.m && next.getDate() === p.d;
  if (data.period.span === 'months') {
    const last = parts(data.period.to);
    return `the ${(last.y - p.y) * 12 + last.m - p.m + 1} months before`;
  }
  if (word === 'period') return `the ${data.period.days} days before`;
  return whole ? `last ${word}` : `the same days of last ${word}`;
}

/** `olderRevenue` is null when the period before the previous one is not known. */
function comparisonText(c: PresentationCategory, olderRevenue: number | null, cur: string, word: string, versus: string): string {
  const prev = c.previousRevenue;
  const now = c.revenue;
  if (prev === 0 && olderRevenue === 0) return `${c.label} recorded ${cur} ${money2(now)} in sales this ${word} — the first sales in the three-${word} window.`;
  const pct = prev ? ((now - prev) / prev) * 100 : null;
  const same = Math.abs(now - prev) < 0.005;
  const dir = same ? 'stayed' : now > prev ? 'rose' : 'dropped';
  return `${c.label} sales ${dir}${pct == null || same ? '' : ` ${Math.abs(pct).toFixed(1)}%`} ${same ? 'at' : 'to'} ${cur} ${money2(now)} compared with ${versus} (${cur} ${money2(prev)}). We are following up with our main clients to keep orders moving.`;
}

/** Applies stored edits on top of freshly built slides; of the key-value fields only the changed ones are stored. */
export function applyEdits(slides: ReportSlide[], edits: Record<string, SlideEdit>): ReportSlide[] {
  return slides.map((s) => {
    const e = edits[s.id];
    return e ? { ...s, ...e, ...(e.meta ? { meta: { ...s.meta, ...e.meta } } : {}) } : s;
  });
}

/** Display number for slide `index` among included slides (1-based), or null if excluded. */
export const slideNumbers = (slides: ReportSlide[]) => {
  let i = 0;
  return slides.map((s) => (s.on ? ++i : null));
};
