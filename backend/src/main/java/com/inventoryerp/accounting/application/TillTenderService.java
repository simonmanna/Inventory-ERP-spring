package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.common.KeptPayment;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * ADR-S106 (MC-2): the currency side of a till payment. It turns what a till sent (a tender in a till currency, the
 * legs of the change, a refund pay-out policy) into what the payment posts: currency, amount, the rate row and its
 * rate, the functional value and the account of every leg. It writes nothing; {@code PaymentService} posts the result.
 *
 * <p>Three currencies are kept apart (ADR-S106 rule 1): the tender currency (what the customer hands over or gets
 * back), the functional currency ({@code Payment.amount}, the invoice) and the account currency (what a drawer holds).
 * In this release a leg's tender currency is its account's currency.
 */
@Service
public class TillTenderService {

    private static final BigDecimal EPS = new BigDecimal("0.000001");

    /** Names the journal line of {@link Side#rounding} on a payment's entry; the shift's reconciliation reads it. */
    public static final String ROUNDING_LINE = "Cash rounding · till";

    /** Tender methods a till may take in another currency (rule 3). */
    public static final List<String> FOREIGN_METHODS = List.of("cash", "bank", "mobile_money");

    /** A tender as the till sent it: {@code amount} is what it pays of the bill, in the functional currency. */
    public record TenderIn(String method, BigDecimal amount, String accountId, String tenderCurrency,
            BigDecimal tenderAmount, String rateId) {}

    /** One leg of the change as the till sent it. */
    public record LegIn(String currency, BigDecimal amount, String rateId) {}

    /** The tender side of a payment: what was handed over in {@code currency}, and what it is worth. */
    public record Tender(String currency, BigDecimal amount, BigDecimal rate, String rateId, BigDecimal value,
            boolean review) {}

    /**
     * Money given out of {@code accountId}: a leg of the change or of a refund pay-out. {@code value} is what it is
     * worth to the customer in the functional currency; for the company's own currency it is the amount.
     */
    public record Leg(String kind, String currency, boolean foreign, BigDecimal amount, BigDecimal rate, String rateId,
            String rateType, BigDecimal value, String accountId, String refundPolicy) {}

    /**
     * How the company's own cash changes hands at a till: in steps (UGX 100), when the company rounds it. Money in
     * another currency is never rounded; it counts at its value.
     */
    public interface CashSteps {

        /** A company that does not round cash. */
        CashSteps NONE = new CashSteps() {
            @Override
            public BigDecimal round(BigDecimal amount) {
                return amount;
            }

            @Override
            public BigDecimal within(BigDecimal amount) {
                return amount;
            }

            @Override
            public String account() {
                throw new IllegalStateException("cash is not rounded");
            }

            @Override
            public boolean roundedBefore(BigDecimal amount, BigDecimal given) {
                return false;
            }
        };

        /** {@code amount} in whole steps, possibly nothing; as it is when the company does not round cash. */
        BigDecimal round(BigDecimal amount);

        /** The most of {@code amount} that whole steps can pay. */
        BigDecimal within(BigDecimal amount);

        /** The account of the differences, created on first use: asked for only where the payment is posted. */
        String account();

        /** Whether {@code given} is {@code amount} in steps the company used before: a till that sends a sale later had them. */
        boolean roundedBefore(BigDecimal amount, BigDecimal given);
    }

    /**
     * What one refund has handed out in the company's own cash so far: {@code owed} exactly, {@code given} in steps. The
     * next pay-out of the same refund is rounded on the sum of both, so that the customer gets one round amount.
     *
     * <p>Goods taken back one at a time would each be rounded up again. All refunds of a bill together hand out no more
     * than the cash it was paid with, rounded once.
     *
     * @param paid that cash, less what went back of it in notes of another currency
     * @param kept what of it is not for this refund to round: handed out before, or own cash that is still to go back
     *             after this refund as it was taken
     */
    public record OwnCash(BigDecimal owed, BigDecimal given, BigDecimal paid, BigDecimal kept) {

        public OwnCash plus(BigDecimal owedMore, BigDecimal givenMore) {
            return new OwnCash(owed.add(owedMore), given.add(givenMore), paid, kept);
        }

        /** {@code value} went back in notes of another currency. */
        public OwnCash inNotes(BigDecimal value) {
            return new OwnCash(owed, given, paid.subtract(value), kept);
        }

        /** {@code due} as far as it can still be handed out: when that is less, the whole steps in it. */
        private BigDecimal most(BigDecimal due, CashSteps steps) {
            BigDecimal left = paid.max(steps.round(paid)).subtract(kept).subtract(given).max(BigDecimal.ZERO);
            return due.compareTo(left) <= 0 ? due : steps.within(left);
        }
    }

    /** The start of a refund of a bill that takes {@code shares} off its payments, by their ids. */
    public OwnCash ownCash(String invoiceId, Map<String, BigDecimal> shares) {
        String org = org();
        BigDecimal paid = BigDecimal.ZERO;
        BigDecimal asTaken = BigDecimal.ZERO;
        for (Map<String, Object> p : jdbc.sql("SELECT p.id, a.amount, a.amount - a.\"refundedAmount\" AS open,"
                        + " p.\"tenderCurrencyId\" FROM \"PaymentAllocation\" a JOIN \"Payment\" p ON p.id = a.\"paymentId\""
                        + " WHERE a.\"invoiceId\" = ? AND a.\"organizationId\" = ? AND p.direction::text = 'inbound' AND"
                        + " p.status::text <> 'cancelled' AND p.\"paymentMethod\"::text = 'cash'").params(invoiceId, org)
                .query().listOfRows()) {
            String id = (String) p.get("id");
            paid = paid.add((BigDecimal) p.get("amount"));
            if (p.get("tenderCurrencyId") == null && !roundedWhenTaken(org, id)) {
                asTaken = asTaken.add((BigDecimal) p.get("open")).subtract(shares.getOrDefault(id, BigDecimal.ZERO));
            }
        }
        BigDecimal cash = paid;
        BigDecimal kept = asTaken;
        return jdbc.sql("WITH back AS (SELECT e->>'paymentId' AS id FROM \"PosRefund\" r,"
                        + " jsonb_array_elements(r.payments::jsonb) e WHERE r.\"invoiceId\" = ? AND r.\"organizationId\" = ?)"
                        + " SELECT coalesce((SELECT sum(m.amount) FROM \"CashMovement\" m WHERE m.\"paymentId\" IN"
                        + " (SELECT id FROM back) AND m.\"movementType\"::text = 'refund'), 0) AS own,"
                        + " coalesce((SELECT sum(l.\"baseAmount\") FROM \"PosCashOutLine\" l JOIN \"Payment\" p ON p.id ="
                        + " l.\"paymentId\" WHERE l.\"paymentId\" IN (SELECT id FROM back) AND l.kind = 'refund' AND"
                        + " p.\"paymentMethod\"::text = 'cash' AND l.\"currencyCode\" <> ?), 0) AS notes")
                .params(invoiceId, org, ForeignCash.functional(jdbc, org).toUpperCase())
                .query((rs, n) -> new OwnCash(BigDecimal.ZERO, BigDecimal.ZERO, cash.subtract(rs.getBigDecimal("notes")),
                        kept.add(rs.getBigDecimal("own")))).single();
    }

    /**
     * The till side of one payment. {@code tender} is null when the money came in (or goes back) in the functional
     * currency only; {@code legs} are posted on this payment's journal entry.
     *
     * @param rounding what the customer got more than was due ({@code > 0}) or less, because the functional leg was
     *        given, or a posted bill was closed, in the steps of {@link CashSteps}; it goes to
     *        {@code roundingAccountId}
     */
    public record Side(Tender tender, List<Leg> legs, BigDecimal rounding, String roundingAccountId) {

        /**
         * {@code side} ({@code null}: an ordinary payment in the company's own cash) with {@code more} given to the
         * customer, or taken from them when negative: a posted bill closed in the steps of {@link CashSteps}.
         */
        public static Side roundedBy(Side side, BigDecimal more, String accountId) {
            return side == null ? new Side(null, List.of(), more, accountId)
                    : new Side(side.tender(), side.legs(), side.rounding().add(more), accountId);
        }

        /**
         * What the functional drawer took in for a tender in the functional currency that pays {@code amount}: that
         * amount and the value of the change given in other currencies, less what the rest was rounded up by.
         */
        public BigDecimal ownCashIn(BigDecimal amount) {
            return amount.add(foreignLegValue()).subtract(rounding);
        }

        /** The functional value of the legs paid in another currency. */
        public BigDecimal foreignLegValue() {
            return legs.stream().filter(Leg::foreign).map(Leg::value).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        /** The total of the legs paid in the functional currency. */
        public BigDecimal baseLegTotal() {
            return legs.stream().filter(l -> !l.foreign()).map(Leg::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /**
     * A sale's tenders, resolved. {@code sides} is aligned with the tenders sent ({@code null}: an ordinary tender in
     * the functional currency); {@code order} is the order to post them in, the over-tendered one last so that the
     * money of the sale is in the drawers before change leaves them (rule 7). {@code foreign} is false when nothing in
     * the request is in another currency: the caller then runs the unchanged path with {@code handed} as the cash
     * handed over. {@code given} is what the legs of {@code change} are worth together.
     */
    public record Plan(boolean foreign, List<Side> sides, List<Integer> order, BigDecimal handed, BigDecimal given,
            List<Leg> change) {}

    /** Change as it is given: its legs, and what they are worth more (or less) than was due. */
    private record Given(List<Leg> legs, BigDecimal rounding) {}

    private record TillCurrency(String code, boolean active, boolean single, boolean allowChange, int decimals) {}

    private record Drawers(String sessionId, String registerId, String registerCode, String baseAccountId) {}

    private final JdbcClient jdbc;
    private final TillRateService rates;
    private final TillCurrencySwitch gate;
    private final AccountDeterminationService determination;
    private final ObjectProvider<CashSessionHooks> hooks;

    public TillTenderService(JdbcClient jdbc, TillRateService rates, TillCurrencySwitch gate,
            AccountDeterminationService determination, ObjectProvider<CashSessionHooks> hooks) {
        this.jdbc = jdbc;
        this.rates = rates;
        this.gate = gate;
        this.determination = determination;
        this.hooks = hooks;
    }

    // ------------------------------------------------------------------ taking payment

    /**
     * Resolve the tenders and the change of one payment request, or return {@code null} when it names no other
     * currency, no handed amount per tender and no change leg (the request of a till that knows nothing of this).
     *
     * <p>Rules (ADR-S106 4 and 6): a tender in a till currency is worth {@code round(tenderAmount × buy rate)}; the till
     * names the rate row it showed and is refused when that is no longer the rate in force; only one tender may be worth
     * more than it pays, and it must be cash; the legs of the change (other currencies at the sell rate) add up exactly
     * to the change due; a leg cannot be more than its drawer holds. A sale made without a connection
     * ({@link KeptPayment#moneyMoved}) keeps the till's rates, marks a tender whose rate was not the one in force for
     * review, completes a change short of the amount due in the functional currency and is not refused for a drawer
     * balance, a currency the tills no longer take, the installation's switch or a change rounded in steps the company
     * no longer uses: the money has already changed hands.
     *
     * <p>What is given back in the functional currency is given in {@code steps}: 10,375 due is 10,400 where cash is
     * rounded to 100, and 40 is nothing. A till that names the exact amount told the cashier so, and is believed.
     *
     * @param cashTip a cash tip taken out of the cash handed over (functional currency), or zero
     * @param at      when the payment happened, by the till's clock: read for money that has changed hands already. Any
     *                other payment is made now, at the rate in force now, however wrong that clock is
     * @param lock    lock the drawer accounts the change leaves (inside the payment's transaction)
     */
    public Plan plan(List<TenderIn> tenders, List<LegIn> changeIn, String cashSessionId, BigDecimal cashTip,
            CashSteps steps, Instant at, boolean lock) {
        String org = org();
        String base = ForeignCash.functional(jdbc, org).toUpperCase();
        List<LegIn> change = changeIn == null ? List.of() : changeIn;
        boolean named = !change.isEmpty();
        boolean anyForeign = false;
        for (TenderIn t : tenders) {
            boolean foreignTender = isForeign(t.tenderCurrency(), base);
            anyForeign |= foreignTender;
            named |= foreignTender || t.tenderAmount() != null;
        }
        if (!named) {
            return null;
        }
        for (LegIn l : change) {
            anyForeign |= isForeign(l.currency(), base);
        }
        boolean offline = KeptPayment.moneyMoved();
        int baseScale = scale(base);
        Instant when = offline && at != null ? at : Instant.now();
        if (anyForeign && !offline) {
            gate.requireOn();
        }
        Drawers drawers = cashSessionId == null ? null : drawers(org, cashSessionId);

        List<Tender> resolved = new ArrayList<>();
        List<BigDecimal> extras = new ArrayList<>();
        List<Integer> overs = new ArrayList<>();
        Map<String, BigDecimal> cashIn = new LinkedHashMap<>();
        BigDecimal handed = BigDecimal.ZERO;
        for (int i = 0; i < tenders.size(); i++) {
            TenderIn t = tenders.get(i);
            BigDecimal applied = t.amount();
            Tender tender = null;
            BigDecimal value;
            if (isForeign(t.tenderCurrency(), base)) {
                tender = foreignTender(org, base, baseScale, t, when, offline);
                value = tender.value();
            } else if (t.tenderAmount() != null) {
                value = t.tenderAmount();
                if (value.signum() <= 0 || value.stripTrailingZeros().scale() > baseScale) {
                    throw ApiException.badRequest("tenderAmount must be a positive " + base + " amount");
                }
            } else {
                value = applied;
            }
            if (applied.compareTo(value.add(EPS)) > 0) {
                throw ApiException.badRequest((tender == null ? base : tender.currency()) + " "
                        + plain(tender == null ? value : tender.amount()) + " is worth " + base + " " + plain(value)
                        + "; it cannot pay " + base + " " + plain(applied));
            }
            BigDecimal extra = value.subtract(applied);
            if (extra.compareTo(EPS) > 0 && !"cash".equals(t.method())) {
                if (!offline) {
                    throw ApiException.badRequest("Only one tender may be more than what is owed, and it must be cash");
                }
                // an offline sale whose price the server corrected: the account is credited with what the bill took,
                // as for a tender in the company's currency, and the payment is listed for review
                if (tender != null) {
                    tender = new Tender(tender.currency(), applied.divide(tender.rate(), scale(tender.currency()),
                            RoundingMode.HALF_UP), tender.rate(), tender.rateId(), applied, true);
                }
                value = applied;
                extra = BigDecimal.ZERO;
            }
            if (extra.compareTo(EPS) > 0) {
                overs.add(i);
            }
            if (tender != null) {
                if ("cash".equals(t.method())) {
                    drawerOf(org, required(drawers), tender.currency());
                    cashIn.merge(tender.currency(), tender.amount(), BigDecimal::add);
                } else {
                    TenderAccount.resolveTill(jdbc, determination, org, t.method(), t.accountId(), null,
                            tender.currency());
                }
            }
            resolved.add(tender);
            extras.add(extra.max(BigDecimal.ZERO));
            handed = handed.add(value);
        }
        if (overs.size() > 1 && !offline) {
            throw ApiException.badRequest("Only one tender may be more than what is owed, and it must be cash");
        }
        // the tender the change is given from; an offline sale the server re-priced may have more than one tender over
        // what it pays, and each other one gives its difference back in the company's currency
        int over = overs.isEmpty() ? -1 : overs.getLast();
        BigDecimal tip = cashTip == null ? BigDecimal.ZERO : cashTip;
        if (tip.signum() > 0 && over >= 0 && resolved.get(over) != null) {
            throw ApiException.badRequest("A cash tip is taken in " + base + ". Take it from " + base
                    + " cash, or record the tip on its own");
        }
        BigDecimal changeDue = (over < 0 ? BigDecimal.ZERO : extras.get(over)).subtract(tip);
        if (changeDue.compareTo(EPS.negate()) < 0) {
            throw ApiException.badRequest("Cash handed over is invalid for these tenders");
        }
        changeDue = changeDue.max(BigDecimal.ZERO);

        // a sale in the functional currency only is rounded on its bill, and its change is what the till says
        CashSteps inSteps = anyForeign ? steps : CashSteps.NONE;
        Map<Integer, Given> givenOf = new LinkedHashMap<>();
        List<Leg> all = new ArrayList<>();
        for (int i : overs) {
            Given given = i == over
                    ? changeGiven(org, base, baseScale, change, changeDue, drawers, when, offline, cashIn, inSteps)
                    : ownChange(List.of(), extras.get(i), inSteps.round(extras.get(i)), base, drawers);
            givenOf.put(i, given);
            all.addAll(given.legs());
        }
        if (over < 0 && !change.isEmpty()) {
            throw ApiException.badRequest("No change is due for these tenders");
        }
        BigDecimal totalChange = all.stream().map(Leg::value).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!anyForeign) {
            return new Plan(false, List.of(), List.of(), handed, totalChange, all);
        }
        BigDecimal baseFromForeign = BigDecimal.ZERO;
        for (int i : overs) {
            if (resolved.get(i) != null) {
                // a tender in another currency brought no functional cash in, so its functional change needs the drawer
                baseFromForeign = baseFromForeign.add(givenOf.get(i).legs().stream().filter(l -> !l.foreign())
                        .map(Leg::amount).reduce(BigDecimal.ZERO, BigDecimal::add));
            }
        }
        assertBaseFunds(org, drawers, baseFromForeign, base, offline);
        List<Side> sides = new ArrayList<>();
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < tenders.size(); i++) {
            Given given = givenOf.getOrDefault(i, new Given(List.of(), BigDecimal.ZERO));
            sides.add(resolved.get(i) == null && given.legs().isEmpty() && given.rounding().signum() == 0 ? null
                    : new Side(resolved.get(i), given.legs(), given.rounding(),
                            lock && given.rounding().signum() != 0 ? steps.account() : null));
            if (!overs.contains(i)) {
                order.add(i);
            }
        }
        order.addAll(overs);
        if (lock) {
            TreeSet<String> accounts = new TreeSet<>();
            all.stream().filter(Leg::foreign).forEach(l -> accounts.add(l.accountId()));
            if (!accounts.isEmpty()) {
                TreasuryGuards.lockAccounts(jdbc, org, new ArrayList<>(accounts));
            }
        }
        return new Plan(true, sides, order, handed, totalChange, all);
    }

    private Tender foreignTender(String org, String base, int baseScale, TenderIn t, Instant when, boolean offline) {
        String code = t.tenderCurrency().trim().toUpperCase();
        if (!FOREIGN_METHODS.contains(t.method())) {
            throw ApiException.badRequest("A " + t.method().replace('_', ' ') + " payment is taken in " + base
                    + " only");
        }
        TillCurrency ccy = tillCurrency(org, code);
        if (ccy == null || (!ccy.active() && !offline)) {
            throw ApiException.badRequest(code + " is not one of the company's till currencies");
        }
        BigDecimal amount = t.tenderAmount();
        if (amount == null || amount.signum() <= 0) {
            throw ApiException.badRequest("tenderAmount is required for a " + code + " tender");
        }
        if (amount.stripTrailingZeros().scale() > ccy.decimals()) {
            throw ApiException.badRequest(code + " amounts take at most " + ccy.decimals() + " decimals");
        }
        TillRateService.InForce buy = rate(org, base, ccy, t.rateId(), true, when, offline);
        // not the rate in force when the money was taken, nor now: the till's clock may be behind a new rate
        boolean review = offline && !inForce(ccy, buy.rateId(), when) && !inForce(ccy, buy.rateId(), Instant.now());
        return new Tender(code, amount, buy.rate(), buy.rateId(), valueAt(amount, buy.rate(), baseScale), review);
    }

    /** What {@code amount} of another currency is worth at {@code rate}, at the functional currency's decimals. */
    public static BigDecimal valueAt(BigDecimal amount, BigDecimal rate, int baseScale) {
        return amount.multiply(rate).setScale(baseScale, RoundingMode.HALF_UP);
    }

    /** Whether {@code rateId} is the rate {@code ccy} is taken at, at {@code at}. */
    private boolean inForce(TillCurrency ccy, String rateId, Instant at) {
        TillRateService.Pair pair = rates.inForce(ccy.code(), at, ccy.single());
        return pair != null && pair.buy().rateId().equals(rateId);
    }

    /**
     * The rate a leg is valued at. Online it is the rate in force, and the till must have named that row; offline it is
     * the row the till named, whatever is in force now (rule 12).
     */
    private TillRateService.InForce rate(String org, String base, TillCurrency ccy, String rateId, boolean buy,
            Instant when, boolean offline) {
        if (rateId == null || rateId.isBlank()) {
            throw ApiException.badRequest("rateId is required for " + ccy.code() + ": the rate the till showed");
        }
        if (offline) {
            return jdbc.sql("SELECT id, rate FROM \"CurrencyRate\" WHERE id = ? AND \"organizationId\" = ? AND"
                            + " \"fromCode\" = ? AND \"toCode\" = ? AND \"rateType\" IN ('till_buy', 'till_sell') AND"
                            + " status = 'approved'")
                    .params(rateId, org, ccy.code(), base)
                    .query((rs, n) -> new TillRateService.InForce(rs.getString("id"), rs.getBigDecimal("rate"), when))
                    .optional().orElseThrow(() -> ApiException.badRequest("The " + ccy.code()
                            + " rate this sale used is not an approved till rate of the company"));
        }
        TillRateService.Pair pair = rates.inForce(ccy.code(), when, ccy.single());
        if (pair == null) {
            throw ApiException.badRequest(ccy.code() + " has no approved till rate");
        }
        TillRateService.InForce side = buy ? pair.buy() : pair.sell();
        if (!side.rateId().equals(rateId)) {
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("code", "TILL_RATE_CHANGED");
            extra.put("currency", ccy.code());
            throw new ApiException(HttpStatus.CONFLICT, "The " + ccy.code() + " rate has changed. Check the amount"
                    + " with the customer again", extra);
        }
        return side;
    }

    private Given changeGiven(String org, String base, int baseScale, List<LegIn> change, BigDecimal changeDue,
            Drawers drawers, Instant when, boolean offline, Map<String, BigDecimal> cashIn, CashSteps steps) {
        if (changeDue.compareTo(EPS) <= 0) {
            if (!change.isEmpty()) {
                throw ApiException.badRequest("No change is due for these tenders");
            }
            return new Given(List.of(), BigDecimal.ZERO);
        }
        List<Leg> legs = new ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal baseTotal = BigDecimal.ZERO;
        TreeSet<String> seen = new TreeSet<>();
        for (LegIn l : change) {
            String code = l.currency() == null ? "" : l.currency().trim().toUpperCase();
            if (!seen.add(code)) {
                throw ApiException.badRequest("Change names " + code + " twice");
            }
            if (l.amount() == null || l.amount().signum() <= 0) {
                throw ApiException.badRequest("Change amounts must be positive");
            }
            if (!isForeign(code, base)) {
                if (l.amount().stripTrailingZeros().scale() > baseScale) {
                    throw ApiException.badRequest(base + " amounts take at most " + baseScale + " decimals");
                }
                baseTotal = baseTotal.add(l.amount());
                sum = sum.add(l.amount());
                continue;
            }
            TillCurrency ccy = tillCurrency(org, code);
            if (ccy == null || ((!ccy.active() || !ccy.allowChange()) && !offline)) {
                throw ApiException.badRequest("Change cannot be given in " + code);
            }
            if (l.amount().stripTrailingZeros().scale() > ccy.decimals()) {
                throw ApiException.badRequest(code + " amounts take at most " + ccy.decimals() + " decimals");
            }
            TillRateService.InForce sell = rate(org, base, ccy, l.rateId(), false, when, offline);
            String account = drawerOf(org, required(drawers), code);
            BigDecimal held = ForeignCash.balance(jdbc, org, account, code).foreign()
                    .add(cashIn.getOrDefault(code, BigDecimal.ZERO));
            if (!offline && l.amount().compareTo(held) > 0) {
                // a cashier who closes blind is never told what a drawer holds, in a refusal either
                throw ApiException.badRequest(callerClosesBlind()
                        ? "The " + code + " drawer does not hold that much; give the rest of the change in " + base
                        : "The " + code + " drawer holds only " + plain(held.max(BigDecimal.ZERO))
                                + "; give the rest of the change in " + base);
            }
            BigDecimal value = valueAt(l.amount(), sell.rate(), baseScale);
            legs.add(new Leg("change", code, true, l.amount(), sell.rate(), sell.rateId(), TillRateService.SELL, value,
                    account, null));
            sum = sum.add(value);
        }
        // what is left for the functional currency, and the same in the steps its cash is given in
        BigDecimal rest = changeDue.subtract(sum.subtract(baseTotal));
        BigDecimal stepped = rest.signum() > 0 ? steps.round(rest) : rest;
        if (offline && !change.isEmpty() && rest.signum() > 0 && steps.roundedBefore(rest, baseTotal)) {
            stepped = baseTotal;
        }
        if (change.isEmpty() || (offline && rest.subtract(baseTotal).compareTo(EPS) > 0)) {
            baseTotal = stepped;
        } else if (rest.subtract(baseTotal).abs().compareTo(EPS) > 0
                && stepped.subtract(baseTotal).abs().compareTo(EPS) > 0) {
            throw ApiException.badRequest("The change adds up to " + base + " " + plain(sum) + "; the change due is "
                    + base + " " + plain(changeDue));
        }
        return ownChange(legs, rest, baseTotal, base, drawers);
    }

    /** {@code legs} and, for the {@code rest} due in the functional currency, the leg of what is {@code given} for it. */
    private static Given ownChange(List<Leg> legs, BigDecimal rest, BigDecimal given, String base, Drawers drawers) {
        List<Leg> all = new ArrayList<>(legs);
        if (given.signum() > 0) {
            all.add(new Leg("change", base, false, given, BigDecimal.ONE, null, null, given,
                    drawers == null ? null : drawers.baseAccountId(), null));
        }
        BigDecimal rounding = given.subtract(rest);
        return new Given(all, rounding.abs().compareTo(EPS) > 0 ? rounding : BigDecimal.ZERO);
    }

    // ------------------------------------------------------------------ refund pay-out

    /**
     * How the refund of {@code share} (functional) of one original payment is paid out, or {@code null} when it goes
     * back in the functional currency the present way (the original was not in another currency, the policy is
     * {@code base_original}, or the amount is smaller than the smallest note; and nothing of it is rounded).
     *
     * <p>Rule 8: cash goes back in the original tender currency at the rate stored on the original payment
     * ({@code tender_original}) or at the sell rate in force ({@code tender_current}), in whole notes of the currency
     * and never more than was received in it or than the drawer holds; the rest in the functional currency. A bank or
     * mobile-money tender in another currency always goes back to its own account at the original rate.
     *
     * <p>Cash that came in in another currency counted at its value, 18,750 for 5 USD: what goes back for it in the
     * functional currency is given in {@code steps}, on top of what the same refund handed out {@code before}, and never
     * more than is left of the bill's cash.
     */
    public Side refund(String originalPaymentId, BigDecimal share, String policy, String cashSessionId, CashSteps steps,
            OwnCash before, boolean lock) {
        String org = org();
        Map<String, Object> p = jdbc.sql("SELECT \"paymentMethod\", \"accountId\", \"tenderCurrencyId\","
                        + " \"tenderAmount\", \"tenderRate\", \"tenderRateId\", coalesce(\"tenderRefundedAmount\", 0) AS"
                        + " refunded, amount - coalesce(\"refundedAmount\", 0) AS open"
                        + " FROM \"Payment\" WHERE id = ? AND \"organizationId\" = ?")
                .params(originalPaymentId, org).query().listOfRows().stream().findFirst().orElse(null);
        String base = ForeignCash.functional(jdbc, org).toUpperCase();
        if (p == null || p.get("tenderCurrencyId") == null) {
            // Cash of a sale is a round amount already. That of a credit bill closed in whole steps is not: 39,300 were
            // handed over for 39,285, and 39,300 go back.
            return p != null && "cash".equals(p.get("paymentMethod")) && roundedWhenTaken(org, originalPaymentId)
                    ? ownRefund(org, base, share, cashSessionId, steps, before, lock) : null;
        }
        int baseScale = scale(base);
        String code = ((String) p.get("tenderCurrencyId")).toUpperCase();
        String method = (String) p.get("paymentMethod");
        BigDecimal left = ((BigDecimal) p.get("tenderAmount")).subtract((BigDecimal) p.get("refunded"));
        int decimals = scale(code);
        if (!"cash".equals(method)) {
            BigDecimal originalRate = (BigDecimal) p.get("tenderRate");
            // The last share gives back all that is left of it, so that parts rounded down leave no cents behind; one
            // worth less than the smallest unit goes back as that unit: the refund of a small item is not refused.
            BigDecimal amount = share.compareTo((BigDecimal) p.get("open")) == 0 ? left
                    : share.divide(originalRate, decimals, RoundingMode.HALF_UP)
                            .max(BigDecimal.ONE.movePointLeft(decimals)).min(left);
            if (amount.signum() <= 0) {
                throw ApiException.badRequest("Nothing is left to return in " + code + " on the original payment");
            }
            String account = (String) p.get("accountId");
            if (lock) {
                TreasuryGuards.lockAccounts(jdbc, org, List.of(account));
            }
            return new Side(new Tender(code, amount, originalRate, (String) p.get("tenderRateId"), share, false),
                    List.of(new Leg("refund", code, true, amount, originalRate, (String) p.get("tenderRateId"),
                            TillRateService.BUY, share, account, "tender_original")), BigDecimal.ZERO, null);
        }
        if (policy == null || "base_original".equals(policy) || !gate.isOn()) {
            return ownRefund(org, base, share, cashSessionId, steps, before, lock);
        }
        TillCurrency ccy = tillCurrency(org, code);
        BigDecimal rate;
        String rateId;
        String rateType;
        if ("tender_current".equals(policy)) {
            TillRateService.Pair pair = ccy == null ? null : rates.inForce(code, Instant.now(), ccy.single());
            if (pair == null) {
                throw ApiException.badRequest(code + " has no approved till rate; refund in " + base);
            }
            rate = pair.sell().rate();
            rateId = pair.sell().rateId();
            rateType = TillRateService.SELL;
        } else {
            rate = (BigDecimal) p.get("tenderRate");
            rateId = (String) p.get("tenderRateId");
            rateType = TillRateService.BUY;
        }
        Drawers drawers = required(cashSessionId == null ? null : drawers(org, cashSessionId));
        String account = drawerOf(org, drawers, code);
        if (lock) {
            TreasuryGuards.lockAccounts(jdbc, org, List.of(account));
        }
        BigDecimal note = smallestNote(org, code, decimals);
        BigDecimal held = ForeignCash.balance(jdbc, org, account, code).foreign();
        BigDecimal cap = share.divide(rate, 10, RoundingMode.DOWN).min(left).min(held.max(BigDecimal.ZERO));
        BigDecimal amount = cap.divide(note, 0, RoundingMode.DOWN).multiply(note).stripTrailingZeros();
        if (amount.scale() < 0) {
            amount = amount.setScale(0);
        }
        BigDecimal value = amount.multiply(rate).setScale(baseScale, RoundingMode.HALF_UP);
        while (amount.signum() > 0 && value.compareTo(share) > 0) {
            amount = amount.subtract(note);
            value = amount.multiply(rate).setScale(baseScale, RoundingMode.HALF_UP);
        }
        if (amount.signum() <= 0) {
            return ownRefund(org, base, share, cashSessionId, steps, before, lock);
        }
        List<Leg> legs = new ArrayList<>();
        legs.add(new Leg("refund", code, true, amount, rate, rateId, rateType, value, account, policy));
        BigDecimal rest = share.subtract(value);
        BigDecimal given = rest.signum() > 0 ? before.inNotes(value).most(inSteps(rest, steps, before), steps)
                : BigDecimal.ZERO;
        if (given.signum() > 0) {
            legs.add(new Leg("refund", base, false, given, BigDecimal.ONE, null, null, given, drawers.baseAccountId(),
                    policy));
        }
        BigDecimal rounding = given.subtract(rest);
        return new Side(new Tender(code, amount, rate, rateId, value, false), legs, rounding,
                lock && rounding.signum() != 0 ? steps.account() : null);
    }

    /** Whether the cash of this payment was not what it paid of its bill ({@link Side#roundedBy}). */
    private boolean roundedWhenTaken(String org, String paymentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"Payment\" p JOIN \"JournalLine\" l ON l.\"journalEntryId\" ="
                        + " p.\"journalEntryId\" WHERE p.id = ? AND p.\"organizationId\" = ? AND l.description = ?)")
                .params(paymentId, org, ROUNDING_LINE).query(Boolean.class).single();
    }

    /** A share that goes back in the functional currency; {@code null} when it is given as it is. */
    private Side ownRefund(String org, String base, BigDecimal share, String cashSessionId, CashSteps steps,
            OwnCash before, boolean lock) {
        BigDecimal due = inSteps(share, steps, before);
        // as for a sale: an amount is never rounded down to nothing
        BigDecimal given = before.most(due.signum() == 0 && before.given().signum() == 0 ? share : due, steps);
        BigDecimal rounding = given.subtract(share);
        if (rounding.signum() == 0) {
            return null;
        }
        List<Leg> legs = given.signum() == 0 ? List.of() : List.of(new Leg("refund", base, false, given,
                BigDecimal.ONE, null, null, given,
                required(cashSessionId == null ? null : drawers(org, cashSessionId)).baseAccountId(), "base_original"));
        return new Side(null, legs, rounding, lock ? steps.account() : null);
    }

    /** What is due for {@code owed}, so that this refund's own cash is a round amount together. */
    private static BigDecimal inSteps(BigDecimal owed, CashSteps steps, OwnCash before) {
        return steps.round(before.owed().add(owed)).subtract(before.given()).max(BigDecimal.ZERO);
    }

    // ------------------------------------------------------------------ helpers

    /** Whether {@code currency} names a currency other than the company's own. */
    public static boolean isForeign(String currency, String base) {
        return currency != null && !currency.isBlank() && !currency.trim().equalsIgnoreCase(base);
    }

    /** The cash a shift's own drawer should hold now (its float and its movements; rule 9). */
    public static BigDecimal baseDrawerCash(JdbcClient jdbc, String organizationId, String cashSessionId) {
        return jdbc.sql("SELECT coalesce((SELECT s.\"openingFloat\" FROM \"CashSession\" s WHERE s.id = ? AND"
                        + " s.\"organizationId\" = ?), 0) + coalesce((SELECT sum(CASE WHEN m.\"movementType\"::text IN"
                        + " ('sale', 'pay_in', 'adjustment') THEN m.amount ELSE -m.amount END) FROM \"CashMovement\" m"
                        + " WHERE m.\"cashSessionId\" = ? AND m.\"organizationId\" = ?), 0)")
                .params(cashSessionId, organizationId, cashSessionId, organizationId).query(BigDecimal.class).single();
    }

    /**
     * Whether the caller counts the drawer blind at the close of the shift ({@link CashSessionService#blindFor}): the
     * company's tills close blind and the caller may not approve a difference.
     */
    private boolean callerClosesBlind() {
        if (TenantContext.permissions().contains(Permissions.CASH_SESSION__APPROVE_VARIANCE)) {
            return false;
        }
        CashSessionHooks h = hooks.getIfAvailable();
        return h != null && h.blindClose();
    }

    private void assertBaseFunds(String org, Drawers drawers, BigDecimal amount, String base, boolean offline) {
        if (amount.signum() <= 0 || offline) {
            return;
        }
        BigDecimal held = baseDrawerCash(jdbc, org, required(drawers).sessionId());
        if (amount.compareTo(held) > 0) {
            throw ApiException.badRequest("The drawer does not hold enough " + base + " for this change");
        }
    }

    private static Drawers required(Drawers drawers) {
        if (drawers == null) {
            throw ApiException.badRequest("Select an open register for a cash payment");
        }
        return drawers;
    }

    private Drawers drawers(String org, String cashSessionId) {
        return jdbc.sql("SELECT s.id, s.status::text AS status, s.\"cashRegisterId\", r.code,"
                        + " coalesce(s.\"drawerAccountId\", r.\"defaultAccountId\") AS drawer FROM \"CashSession\" s"
                        + " JOIN \"CashRegister\" r ON r.id = s.\"cashRegisterId\" WHERE s.id = ? AND"
                        + " s.\"organizationId\" = ?")
                .params(cashSessionId, org)
                .query((rs, n) -> {
                    if (!"open".equals(rs.getString("status"))) {
                        throw ApiException.badRequest("The selected register session is closed or unavailable."
                                + " Resolve this sale before changing its register.");
                    }
                    return new Drawers(rs.getString("id"), rs.getString("cashRegisterId"), rs.getString("code"),
                            rs.getString("drawer"));
                })
                .optional().orElseThrow(() -> ApiException.badRequest("The selected register session is closed or"
                        + " unavailable. Resolve this sale before changing its register."));
    }

    /** The account that holds the register's cash of {@code currency}. */
    private String drawerOf(String org, Drawers drawers, String currency) {
        return drawerAccount(jdbc, org, drawers.registerId(), currency).orElseThrow(() -> ApiException.badRequest(
                "Register " + drawers.registerCode() + " has no " + currency + " drawer. Name its " + currency
                        + " drawer account under till currencies"));
    }

    /** The drawer account of a register for a till currency, if one is named. */
    public static java.util.Optional<String> drawerAccount(JdbcClient jdbc, String organizationId, String registerId,
            String currency) {
        return jdbc.sql("SELECT \"accountId\" FROM \"CashRegisterCurrencyAccount\" WHERE \"organizationId\" = ? AND"
                        + " \"cashRegisterId\" = ? AND \"currencyCode\" = ?")
                .params(organizationId, registerId, currency).query(String.class).optional();
    }

    private TillCurrency tillCurrency(String org, String code) {
        return jdbc.sql("SELECT t.\"currencyCode\", t.\"isActive\", t.\"rateMode\", t.\"allowChange\","
                        + " c.\"decimalPlaces\" FROM \"PosTillCurrency\" t JOIN \"Currency\" c ON c.code ="
                        + " t.\"currencyCode\" WHERE t.\"organizationId\" = ? AND t.\"currencyCode\" = ?")
                .params(org, code)
                .query((rs, n) -> new TillCurrency(rs.getString(1), rs.getBoolean(2), "single".equals(rs.getString(3)),
                        rs.getBoolean(4), rs.getInt(5)))
                .optional().orElse(null);
    }

    /** The smallest note or coin the company counts for {@code currency} (its starter list until it saved its own). */
    BigDecimal smallestNote(String org, String currency, int decimals) {
        BigDecimal stored = jdbc.sql("SELECT min(\"faceValue\") FROM \"CurrencyDenomination\" WHERE"
                        + " \"organizationId\" = ? AND \"currencyCode\" = ? AND \"isActive\"")
                .params(org, currency).query(BigDecimal.class).optional().orElse(null);
        if (stored != null) {
            return stored.stripTrailingZeros();
        }
        boolean any = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"CurrencyDenomination\" WHERE \"organizationId\" = ?"
                + " AND \"currencyCode\" = ?)").params(org, currency).query(Boolean.class).single();
        List<BigDecimal> starter = any ? List.of() : StarterDenominations.of(currency, decimals);
        return starter.stream().min(BigDecimal::compareTo).orElse(BigDecimal.ONE.movePointLeft(decimals))
                .stripTrailingZeros();
    }

    private int scale(String currency) {
        Integer dp = jdbc.sql("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE upper(code) = ?").param(currency)
                .query(Integer.class).optional().orElse(null);
        return dp == null ? 2 : dp;
    }

    static Timestamp ts(Instant i) {
        return Timestamp.valueOf(i.atOffset(ZoneOffset.UTC).toLocalDateTime());
    }

    private static String plain(BigDecimal v) {
        return TillRateService.plain(v);
    }

    private static String org() {
        return TenantContext.organizationId();
    }
}
