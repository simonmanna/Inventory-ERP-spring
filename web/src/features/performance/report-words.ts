import { dateAs, wallDay } from '@/lib/format';
import { currentLang, tx } from '@/lib/i18n/tx';

/**
 * The report centre gets its texts in English, ready for Excel and PDF. On screen the fixed words among them are shown in the
 * reader's language; names and typed texts stay as they are.
 */

/** Columns that hold words of the module, not names or typed text. */
const WORDS = new Set(['level', 'state', 'status', 'trend', 'kpi', 'unit', 'period', 'reason', 'rating']);

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const month = (name: string) => MONTHS.indexOf(name.slice(0, 3));
const day = (year: string, name: string, of = '1') => wallDay(`${year}-${String(month(name) + 1).padStart(2, '0')}-${of.padStart(2, '0')}`);

/** "November 2026", "Nov 2026", "Week of 2 Nov 2026" and "Jan – Mar 2026" in the reader's language; null for anything else. */
export function periodWord(text: string, lang: string): string | null {
  const week = /^Week of (\d{1,2}) ([A-Z][a-z]{2}) (\d{4})$/.exec(text);
  if (week && month(week[2]) >= 0) {
    return tx('Week of {{day}}', { day: dateAs(day(week[3], week[2], week[1]), { day: 'numeric', month: 'short', year: 'numeric' }, lang) });
  }
  const quarter = /^([A-Z][a-z]{2}) – ([A-Z][a-z]{2}) (\d{4})$/.exec(text);
  if (quarter && month(quarter[1]) >= 0 && month(quarter[2]) >= 0) {
    return `${dateAs(day(quarter[3], quarter[1]), { month: 'short' }, lang)} – ${dateAs(day(quarter[3], quarter[2]), { month: 'short', year: 'numeric' }, lang)}`;
  }
  const one = /^([A-Z][a-z]+) (\d{4})$/.exec(text);
  return one && month(one[1]) >= 0 ? dateAs(day(one[2], one[1]), { month: one[1].length > 3 ? 'long' : 'short', year: 'numeric' }, lang) : null;
}

function word(text: string): string {
  const known = tx(text);
  if (known !== text) return known;
  // a KPI with what it is limited to: "Net sales (Kampala, whole company)"
  const limited = /^(.+) \((.+)\)$/.exec(text);
  if (limited) return `${tx(limited[1])} (${limited[2].split(', ').map((l) => tx(l)).join(', ')})`;
  return periodWord(text, currentLang()) ?? text;
}

/** A cell of a performance report as the screen shows it. */
export const reportWord = (column: string, text: string) => (WORDS.has(column) ? word(text) : text);

/** The head of a column: a fixed word, or a period of the trend report. */
export const reportHead = (label: string) => word(label);

/** Every fixed text the server sends, so that the translations are complete (checked by scripts/i18n-phrases.cjs). */
export const REPORT_TEXTS = () => [
  tx('Target vs Actual'), tx('Scorecard Summary'), tx('Missed Targets and Reasons'), tx('Corrective Actions'), tx('Performance Trend'),
  tx('Every goal with its target, its figure and the difference. Scorecards whose period begins in the chosen dates.'),
  tx('The result of every scorecard with its rating and the goals met and missed. Scorecards whose period begins in the chosen dates.'),
  tx('The goals that closed scorecards missed, why, and what is done about it. Scorecards whose period begins in the chosen dates.'),
  tx('What was agreed about missed targets, by whom and until when. Actions due in the chosen dates.'),
  tx('The achievement of every closed period side by side, and whether it is improving or declining. Periods that were over on the chosen date.'),
  tx('Length of the period'), tx('Number of periods'), tx('State'), tx('Level'), tx('Department'), tx('Team'), tx('Employee'), tx('KPI'),
  tx('approved'), tx('active'), tx('to be evaluated'), tx('evaluation waits for approval'), tx('closed'), tx('waiting for approval'), tx('draft'),
  tx('open'), tx('overdue'), tx('done'), tx('cancelled'),
  tx('week'), tx('month'), tx('quarter'), tx('year'), tx('company'), tx('department'), tx('team'), tx('employee'),
  tx('Owner'), tx('Period'), tx('Unit'), tx('Target'), tx('Actual'), tx('Variance'), tx('Achievement'), tx('Weight'), tx('Status'), tx('Figures until'),
  tx('Overall result'), tx('Rating'), tx('Goals'), tx('Goals met'), tx('Goals missed'), tx('Reason'), tx('Explanation'), tx('Corrective action'),
  tx('Action'), tx('Responsible'), tx('Due date'), tx('Days late'), tx('Result'), tx('Scorecard of'), tx('Change in points'), tx('Trend'),
  tx('Company'), tx('Draft'), tx('Waiting for approval'), tx('Active'), tx('To be evaluated'), tx('Evaluation waits for approval'), tx('Closed'), tx('Cancelled'),
  tx('Met'), tx('Missed'), tx('Ahead'), tx('On track'), tx('At risk'), tx('Behind'), tx('No data'), tx('Too early'), tx('Open'), tx('Overdue'), tx('Done'),
  tx('Improving'), tx('Declining'), tx('Steady'), tx('Consistently under target'),
  tx('Improving, Consistently under target'), tx('Declining, Consistently under target'), tx('Steady, Consistently under target'),
  tx('days'), tx('whole company'), tx('All rows are shown'),
];
