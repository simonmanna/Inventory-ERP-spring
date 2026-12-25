package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.BusinessState.AccountLine;
import com.inventoryerp.decision.application.BusinessState.OpenItem;
import com.inventoryerp.decision.application.PlanningModel.CashFlowAssumptions;
import com.inventoryerp.decision.application.PlanningModel.Delay;
import com.inventoryerp.decision.application.PlanningModel.Item;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Cash-flow projection (ADR-S107 DC-CF): month by month from today's cash, open receivables and payables by due date,
 * the projected P&L (with optional business drivers) turned into cash by collection and payment days, and cash items
 * outside the P&L. Pure: no database, no clock.
 */
public final class CashFlowEngine {

    public static final String NAME = "cashflow";
    public static final String VERSION = "cashflow-3";

    private static final MathContext MC = new MathContext(20, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    /** DC-CF-4: days are turned into months on a 30-day month. */
    static final BigDecimal DAYS_PER_MONTH = BigDecimal.valueOf(30);

    private CashFlowEngine() {}

    public record MonthRow(String month, BigDecimal opening, BigDecimal collectionsOpen, BigDecimal collectionsNew,
            BigDecimal otherIncome, BigDecimal paymentsOpen, BigDecimal purchases, BigDecimal operating,
            BigDecimal items, BigDecimal net, BigDecimal closing, boolean belowMinimum) {}

    public record Summary(BigDecimal openingCash, BigDecimal closingCash, BigDecimal minimumBalance,
            String minimumMonth, int deficitMonths, String firstDeficitMonth, String recoveryMonth,
            BigDecimal collectionsAfterHorizon, BigDecimal paymentsAfterHorizon, BigDecimal doubtfulReceivables,
            BigDecimal nonCashCosts, BigDecimal nonCashIncome) {}

    public record Result(String kind, String engine, String engineVersion, String currency, String firstMonth,
            int horizonMonths, BigDecimal minimumCash, BigDecimal collectionDays, BigDecimal paymentDays,
            List<String> baseMonths, List<MonthRow> months, Summary summary, List<String> warnings) {}

    /** DC-CF-5: depreciation and amortisation are costs without cash (as {@code mgmt.ratios} finds them). */
    /** DC-CF-5: words in an account name that mark a book entry without cash (gain or cost). */
    static final List<String> NON_CASH_WORDS = List.of("depreciation", "amortisation", "amortization",
            "stock adjustment", "overhead absorbed", "exchange gain", "exchange loss", "revaluation", "disposal",
            "write-off", "write off", "written off");

    static boolean nonCash(AccountLine l) {
        if ("5600".equals(l.code())) {
            return true;
        }
        String n = l.name() == null ? "" : l.name().toLowerCase(Locale.ROOT);
        return NON_CASH_WORDS.stream().anyMatch(n::contains);
    }

    public static Result run(BusinessState s, CashFlowAssumptions a, BigDecimal companyMinimumCash) {
        PlanningModel.validate(a, s);
        int h = a.horizon();
        ScenarioEngine.Projection p = ScenarioEngine.project(s, PlanningModel.withHorizon(a.business(), h));
        List<String> warnings = new ArrayList<>(p.warnings());

        WorkingCapitalEngine.Ratios r = WorkingCapitalEngine.ratios(s, 12);
        BigDecimal collectionDays = a.collectionDays();
        if (collectionDays == null) {
            collectionDays = r.dso() == null ? BigDecimal.ZERO : r.dso().max(BigDecimal.ZERO);
            if (r.dso() == null) {
                warnings.add("NO_DSO");
            }
        }
        BigDecimal paymentDays = a.paymentDays();
        if (paymentDays == null) {
            paymentDays = r.dpo() == null ? BigDecimal.ZERO : r.dpo().max(BigDecimal.ZERO);
            if (r.dpo() == null) {
                warnings.add("NO_DPO");
            }
        }
        BigDecimal minimum = a.minimumCash() != null ? a.minimumCash()
                : companyMinimumCash == null ? BigDecimal.ZERO : companyMinimumCash;
        Delay delay = a.delay();

        Flow collectOpen = new Flow(h);
        Flow collectNew = new Flow(h);
        Flow payOpen = new Flow(h);
        Flow purchases = new Flow(h);
        BigDecimal[] operating = zeros(h);
        BigDecimal[] otherIncome = zeros(h);
        BigDecimal[] items = zeros(h);
        BigDecimal nonCash = BigDecimal.ZERO;
        BigDecimal nonCashIncome = BigDecimal.ZERO;

        // DC-CF-3: the P&L month by month
        for (AccountLine l : s.accounts()) {
            BigDecimal[] v = p.accounts().get(l.id());
            for (int i = 0; i < h; i++) {
                BigDecimal x = v[i];
                switch (l.section()) {
                    case "revenue", "contra_revenue" -> collect(collectNew, i, x, collectionDays, delay);
                    case "cogs" -> purchases.add(i, x, paymentDays);
                    case "other_income" -> {
                        if (nonCash(l)) {
                            nonCashIncome = nonCashIncome.add(x);
                        } else {
                            otherIncome[i] = otherIncome[i].add(x);
                        }
                    }
                    case "operating_expense", "other_expense" -> {
                        if (nonCash(l)) {
                            nonCash = nonCash.add(x);
                        } else {
                            operating[i] = operating[i].add(x);
                        }
                    }
                    default -> { }
                }
            }
        }
        for (int i = 0; i < h; i++) {
            collect(collectNew, i, p.deductions()[i], collectionDays, delay);
            operating[i] = operating[i].add(p.newFixed()[i]);
            otherIncome[i] = otherIncome[i].add(p.newIncome()[i]);
        }

        // DC-CF-2: open items by due date
        YearMonth first = YearMonth.from(s.asOf()).plusMonths(1);
        BigDecimal doubtful = BigDecimal.ZERO;
        boolean anyOver90 = false;
        for (OpenItem o : s.receivables().items()) {
            // no due date: a balance from other books, open but never overdue (ADR-S108); counted as due now
            LocalDate due = o.dueDate();
            BigDecimal amount = o.baseResidual();
            if (due == null || !due.isAfter(s.asOf())) {
                long age = due == null ? 0 : ChronoUnit.DAYS.between(due, s.asOf());
                BigDecimal pct = age > 90 ? a.over90Pct() : a.overduePct();
                anyOver90 |= age > 90;
                BigDecimal collected = amount.multiply(pct, MC).divide(HUNDRED, MC);
                doubtful = doubtful.add(amount.subtract(collected));
                collect(collectOpen, 0, collected, BigDecimal.ZERO, delay);
            } else {
                collect(collectOpen, index(first, due), amount, BigDecimal.ZERO, delay);
            }
        }
        if (doubtful.signum() != 0) {
            warnings.add(anyOver90 ? "DOUBTFUL_EXCLUDED" : "OVERDUE_PARTLY_EXCLUDED");
        }
        for (OpenItem o : s.payables().items()) {
            LocalDate due = o.dueDate();
            int i = due == null || !due.isAfter(s.asOf()) ? 0 : index(first, due);
            payOpen.add(i, o.baseResidual(), BigDecimal.ZERO);
        }

        // DC-CF-7: items outside the P&L
        for (Item it : a.itemsOrEmpty()) {
            int end = it.endMonth() == null ? it.month() : it.endMonth();
            for (int m = it.month(); m <= end; m++) {
                items[m - 1] = items[m - 1].add(it.amount());
            }
        }

        // DC-CF-8: roll the balance; each column is rounded per month, the net is the sum of the rounded columns
        List<MonthRow> rows = new ArrayList<>();
        BigDecimal opening = m(s.cash().balance());
        BigDecimal low = null;
        String lowMonth = null;
        String firstDeficit = null;
        int lastDeficit = -1;
        int deficits = 0;
        for (int i = 0; i < h; i++) {
            BigDecimal ca = m(collectOpen.v[i]);
            BigDecimal cn = m(collectNew.v[i]);
            BigDecimal oi = m(otherIncome[i]);
            BigDecimal po = m(payOpen.v[i]);
            BigDecimal pu = m(purchases.v[i]);
            BigDecimal op = m(operating[i]);
            BigDecimal it = m(items[i]);
            BigDecimal net = ca.add(cn).add(oi).subtract(po).subtract(pu).subtract(op).add(it);
            BigDecimal closing = opening.add(net);
            boolean below = closing.compareTo(minimum) < 0;
            String month = first.plusMonths(i).toString();
            if (below) {
                deficits++;
                lastDeficit = i;
                if (firstDeficit == null) {
                    firstDeficit = month;
                }
            }
            if (low == null || closing.compareTo(low) < 0) {
                low = closing;
                lowMonth = month;
            }
            rows.add(new MonthRow(month, opening, ca, cn, oi, po, pu, op, it, net, closing, below));
            opening = closing;
        }
        // DC-CF-9: back at or above the minimum after the last month below it; none when the horizon ends below
        String recovery = lastDeficit >= 0 && lastDeficit + 1 < h ? rows.get(lastDeficit + 1).month() : null;
        Summary sum = new Summary(m(s.cash().balance()), opening, low, lowMonth, deficits, firstDeficit, recovery,
                m(collectOpen.after.add(collectNew.after)), m(payOpen.after.add(purchases.after)), m(doubtful),
                m(nonCash), m(nonCashIncome));
        return new Result("simulated", NAME, VERSION, s.currency(), first.toString(), h, m(minimum),
                collectionDays, paymentDays, p.baseMonths(), rows, sum, warnings);
    }

    /** Month index (0 = first projected month) of a date; dates in or before the as-of month count as the first. */
    static int index(YearMonth first, LocalDate date) {
        long k = ChronoUnit.MONTHS.between(first, YearMonth.from(date));
        return (int) Math.max(0, Math.min(k, Integer.MAX_VALUE));
    }

    /** DC-CF-6: a collection, of which the delayed share arrives {@code delay.days} later. */
    private static void collect(Flow f, int i, BigDecimal amount, BigDecimal lagDays, Delay delay) {
        if (delay == null || delay.sharePct().signum() == 0) {
            f.add(i, amount, lagDays);
            return;
        }
        BigDecimal late = amount.multiply(delay.sharePct(), MC).divide(HUNDRED, MC);
        f.add(i, amount.subtract(late), lagDays);
        f.add(i, late, lagDays.add(BigDecimal.valueOf(delay.days())));
    }

    /** A cash flow spread over months; what falls beyond the horizon is kept apart. */
    static final class Flow {
        final BigDecimal[] v;
        BigDecimal after = BigDecimal.ZERO;

        Flow(int h) {
            v = zeros(h);
        }

        /**
         * DC-CF-4: an amount of month {@code i} paid {@code lagDays} later: λ = lag ÷ 30 months; (1 − frac λ) lands
         * ⌊λ⌋ months later and frac λ one month after that.
         */
        void add(int i, BigDecimal amount, BigDecimal lagDays) {
            if (amount.signum() == 0) {
                return;
            }
            BigDecimal lambda = lagDays.divide(DAYS_PER_MONTH, MC);
            int k = lambda.setScale(0, RoundingMode.FLOOR).intValueExact();
            BigDecimal frac = lambda.subtract(BigDecimal.valueOf(k));
            put(i + k, amount.multiply(BigDecimal.ONE.subtract(frac), MC));
            if (frac.signum() != 0) {
                put(i + k + 1, amount.multiply(frac, MC));
            }
        }

        private void put(int j, BigDecimal x) {
            if (j < v.length) {
                v[j] = v[j].add(x);
            } else {
                after = after.add(x);
            }
        }
    }

    private static BigDecimal[] zeros(int n) {
        BigDecimal[] z = new BigDecimal[n];
        java.util.Arrays.fill(z, BigDecimal.ZERO);
        return z;
    }

    static BigDecimal m(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
