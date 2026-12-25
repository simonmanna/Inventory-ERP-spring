package com.poscafe.pos.data.repo

import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeWay
import com.poscafe.pos.data.repo.TillCurrencyEngine.Currency
import com.poscafe.pos.data.repo.TillCurrencyEngine.Drawers
import java.math.BigDecimal

/**
 * What the payment sheet may offer on this till right now (ADR-S106): how a bill is paid, and the other currencies with
 * their rates. Built from the last sync and the open shift; pure, so its rules are unit-tested.
 */
data class PaymentDesk(
    val terms: TillPayment.Terms,
    val base: Currency,
    /** Taken in cash: this register keeps a drawer for them, and the open shift counted a float in it. */
    val cash: List<Currency> = emptyList(),
    /** Every currency with a rate: also for a payment into a bank or wallet account held in it. */
    val offered: List<Currency> = emptyList(),
    /** Change may be given in these. */
    val change: List<Currency> = emptyList(),
    /** What the drawers hold, by currency; null when it is not known, or a cashier who closes blind must not learn it. */
    val holds: Map<String, BigDecimal>? = null,
    /** Why no other currency can be taken at the moment, in the cashier's words. */
    val blocked: String? = null,
    /** Kept at this register, but the open shift was opened before that: they can be taken from the next shift on. */
    val nextShift: List<String> = emptyList(),
    val rateOldAfterHours: Int = 0,
) {
    fun currency(code: String?): Currency? = offered.firstOrNull { it.code == code }

    /** The rate a payment was taken at is still the one of today. */
    fun holdsRateOf(t: SaleRepository.Tender): Boolean = t.currency == null || currency(t.currency)?.buy?.rateId == t.rateId

    companion object {
        /**
         * [terms] is null while the server has not said how cash is rounded: the till then takes the company's currency
         * only, as before. [opened]: the currencies the open shift has a float in; null without an open shift.
         */
        fun of(
            till: TillCurrencyEngine.Till?,
            terms: TillPayment.Terms?,
            fallback: TillPayment.Terms,
            cashRegisterId: String?,
            opened: Set<String>?,
            holds: Map<String, BigDecimal>?,
            lastPullAt: Long?,
            now: Long,
        ): PaymentDesk {
            val base = till?.base ?: Currency(fallback.base, fallback.decimals)
            if (terms == null || till == null) return PaymentDesk(terms ?: fallback, base)
            val kept = till.cashCurrencies(cashRegisterId)
            val blocked = TillCurrencyEngine.block(lastPullAt, now)
            if (blocked != null) {
                return PaymentDesk(terms, base, blocked = blocked.takeIf { till.currencies.isNotEmpty() }, rateOldAfterHours = till.rateOldAfterHours)
            }
            val inShift = opened.orEmpty()
            return PaymentDesk(
                terms = terms,
                base = base,
                cash = kept.filter { it.code in inShift },
                offered = till.currencies.filter { it.buy != null },
                change = till.changeCurrencies(cashRegisterId).filter { it.code in inShift },
                holds = holds,
                nextShift = if (opened == null) emptyList() else kept.map { it.code }.filter { it !in inShift },
                rateOldAfterHours = till.rateOldAfterHours,
            )
        }
    }
}

/** The sums of the payment sheet: a bill, the tip, the payments so far. Pure. */
class PaymentSums(private val total: BigDecimal, private val tip: BigDecimal, private val desk: PaymentDesk) {

    constructor(total: Double, tip: Double, desk: PaymentDesk) : this(BigDecimal.valueOf(total), BigDecimal.valueOf(tip), desk)

    private val terms get() = desk.terms

    /** What the payment made next has to be for the bill and the tip to be covered, in the company's currency. */
    fun remaining(taken: List<SaleRepository.Tender>, method: String, foreign: Boolean): BigDecimal {
        val s = TillPayment.settle(total, taken, terms)
        val left = TillPayment.left(total, method, foreign, s.legs, terms)
        // a tip is in the company's currency: a payment in another one covers the bill only
        return if (foreign) left else left.add(tip).subtract(s.over).max(BigDecimal.ZERO)
    }

    /** What was handed over so far, in the company's currency. */
    fun paid(taken: List<SaleRepository.Tender>): BigDecimal =
        taken.fold(BigDecimal.ZERO) { a, t -> a.add(TillPayment.worth(t, terms.decimals)) }

    /** The bill as it is to be collected when paid on with [method], the tip included; for cash in whole steps. */
    fun toCollect(taken: List<SaleRepository.Tender>, method: String, foreign: Boolean): BigDecimal {
        val s = TillPayment.settle(total, taken, terms)
        return s.paid.add(TillPayment.left(total, method, foreign, s.legs, terms)).add(tip)
    }

    /** The bill as it was priced, at the currency's decimals. */
    val bill: BigDecimal get() = TillCurrencyEngine.bill(total, null, terms.decimals).add(tip)

    /** The payments with the tip on the one that carries it, and what they come to. */
    data class Result(
        val tenders: List<SaleRepository.Tender>,
        val tip: SaleRepository.Tip?,
        val settled: TillPayment.Settled,
        val changeDue: BigDecimal,
        /** Bill and tip are covered. */
        val complete: Boolean,
        /** Why the payments cannot be taken like this. */
        val problem: String?,
    )

    /**
     * [taken] with [change] handed back; [change] null: not chosen yet. With another currency in the sale no part of the
     * change may be more than its drawer can give, the company's own included; a till that must not say so lets it pass.
     */
    fun result(taken: List<SaleRepository.Tender>, change: List<TillCurrencyEngine.ChangeLeg>? = null): Result {
        val handed = TillPayment.settle(total, taken, terms)
        val complete = handed.covered && handed.over >= tip
        var t: SaleRepository.Tip? = null
        var problem: String? = null
        if (tip.signum() > 0 && complete) {
            // the tip rides on the last payment that can carry one (cash, card, mobile money, bank)
            val carrier = taken.lastOrNull { it.currency == null && it.method in SaleRepository.TIP_METHODS }
            if (carrier == null || (carrier.method != "cash" && BigDecimal.valueOf(carrier.amount) < tip)) {
                problem = "Take the tip with a cash, card, mobile money or bank payment."
            } else {
                t = SaleRepository.Tip(tip.toDouble(), carrier.method)
            }
        }
        val settled = if (t == null) handed else TillPayment.settle(total, SaleRepository.withoutTip(taken, t), terms)
        val cashTip = if (t?.method == "cash") tip else BigDecimal.ZERO
        if (problem == null) {
            problem = if (complete) TillPayment.problem(settled, cashTip, change.orEmpty(), terms) else tooMuch(taken, handed)
        }
        if (problem == null && change != null && TillPayment.isNamed(settled, change, terms)) {
            problem = TillCurrencyEngine.shortIn(change, drawers(settled))?.let(TillCurrencyEngine::tooLittleIn)
        }
        return Result(taken, t, settled, settled.over.subtract(cashTip).max(BigDecimal.ZERO), complete, problem)
    }

    /** Not covered yet, but a payment that gives no change is more than the bill and the tip. */
    private fun tooMuch(taken: List<SaleRepository.Tender>, handed: TillPayment.Settled): String? {
        val leg = handed.legs.lastOrNull { it.tender.method != "cash" && it.over > tip } ?: return null
        return "A ${leg.tender.method.replace('_', ' ')} payment cannot be more than what is owed".takeIf { taken.isNotEmpty() }
    }

    /** The ways to give the change of [r] back, the first preselected; none when nothing goes back. */
    fun changeWays(r: Result): List<ChangeWay> = TillCurrencyEngine.suggestChange(
        r.changeDue, desk.base, desk.change, r.settled.overCurrency, r.settled.inOther, terms.rule, drawers(r.settled))

    /** The change with an amount typed per other currency, the rest in the company's. */
    fun typedChange(r: Result, amounts: Map<String, BigDecimal>): TillCurrencyEngine.TypedChange = TillCurrencyEngine.changeFromAmounts(
        r.changeDue, desk.base, desk.change, amounts, r.settled.inOther, terms.rule, drawers(r.settled))

    private fun drawers(s: TillPayment.Settled) = Drawers(desk.holds, s.cashIn(desk.base.code))
}
