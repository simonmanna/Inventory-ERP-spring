package com.poscafe.pos.data.repo

import com.poscafe.pos.data.repo.TillCurrencyEngine.CashRule
import com.poscafe.pos.data.repo.TillPayment.Terms
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * What a refund gives back, worked out as the server does it when the refund reaches it (`PosInvoiceService.refund`,
 * `RefundPayout`, `TillTenderService.refund`): by then the money has been handed over, so both have to come to the same
 * amount on every payment of the bill. The recorded refunds in `till-currency/refunds.json` hold the two together.
 *
 * Goods go back at what they were sold for, a service charge with them in proportion, and what the bill was rounded by
 * with the last of them. That amount goes back through the payments of the bill, by what is left of each. Cash goes back
 * in the company's currency and in steps, also for money that came in in another one, and all refunds of a bill together
 * never hand out more than the cash it was paid with (rounded once).
 */
object RefundEngine {

    /** decimal.js precision the server divides with (`Money.DECIMAL_JS`). */
    private val JS = MathContext(20, RoundingMode.HALF_UP)
    private val EPS = BigDecimal("0.000001")

    /** A line of the bill as it is booked: its amount without the tax, and the tax. */
    data class Line(val quantity: BigDecimal, val subtotal: BigDecimal, val tax: BigDecimal) {
        val value: BigDecimal get() = subtotal.add(tax)
        /** Nothing was paid for it, so it keeps nothing of the bill back. */
        val free: Boolean get() = subtotal.signum() == 0 && tax.signum() == 0
    }

    /**
     * What a payment paid of the bill, without a tip in it. [foreign]: it was taken in another currency.
     * [changeInSteps]: its change was rounded, so what goes back of it is too.
     */
    data class Payment(val amount: BigDecimal, val cash: Boolean, val foreign: Boolean = false, val changeInSteps: Boolean = false) {
        /** Cash that goes back in steps, not as it was taken. */
        val inSteps: Boolean get() = cash && (foreign || changeInSteps)
    }

    /** A sale. [rounding] is what its total was rounded by; [payments] are in the order they were taken. */
    data class Bill(val goods: List<Line>, val service: Line?, val rounding: BigDecimal, val payments: List<Payment>) {
        val total: BigDecimal get() = sum(goods.map { it.value } + listOfNotNull(service?.value, rounding))
    }

    /**
     * What refunds of the bill gave back before: the goods of each in turn (how many of the line at a position), the
     * money, together and per payment, and the [cash] that left the drawer for it.
     */
    data class Before(
        val goods: List<Map<Int, BigDecimal>> = emptyList(),
        val amount: BigDecimal = BigDecimal.ZERO,
        val shares: List<BigDecimal> = emptyList(),
        val cash: BigDecimal = BigDecimal.ZERO,
    )

    /**
     * [amount] comes off the bill, [shares] of it on each of its payments. [cash] leaves the drawer for the ones in cash.
     * [all]: the bill is then refunded in full.
     */
    data class Refund(val amount: BigDecimal, val shares: List<BigDecimal>, val cash: BigDecimal, val all: Boolean)

    /** The refund of [taken] goods (how many of the line at a position). It comes to nothing when they were free. */
    fun refund(bill: Bill, before: Before, taken: Map<Int, BigDecimal>, terms: Terms): Refund {
        val lines = Lines(bill, terms.decimals)
        val valueBefore = sum(before.goods.map(lines::take))
        val value = lines.take(taken)
        val left = bill.total.subtract(before.amount)
        val roundedBefore = before.amount.subtract(valueBefore)
        // with goods still out, their value can be more than is left by what the bill and earlier refunds were rounded by
        val byRounding = if (lines.allBack) roundedBefore else roundedBefore.subtract(lines.roundingOut).max(BigDecimal.ZERO)
        val over = value.subtract(left).subtract(byRounding)
        val unit = BigDecimal.ONE.movePointLeft(terms.decimals)
        var amount = value.setScale(terms.decimals, RoundingMode.HALF_UP)
        if (if (lines.allBack) over.abs() < unit else amount > left && over < unit) amount = left

        val open = bill.payments.mapIndexed { i, p -> p.amount.subtract(before.shares.getOrElse(i) { BigDecimal.ZERO }).max(BigDecimal.ZERO) }
        var shares = split(amount.min(sum(open)), open, terms.decimals)
        if (!lines.allBack) {
            val stepped = cashInSteps(shares, open, bill.payments, terms.rule)
            val then = amount.subtract(sum(shares)).add(sum(stepped))
            if (then < left) { // never up to all that is left of the bill while goods of it are still out
                shares = stepped
                amount = then
            }
        }
        // rounded once, less what went out before and what is still to go back of it as it was taken
        val paid = sum(bill.payments.filter { it.cash }.map { it.amount })
        val asTaken = sum(bill.payments.mapIndexed { i, p -> if (p.cash && !p.inSteps) open[i].subtract(shares[i]) else BigDecimal.ZERO })
        val most = paid.max(TillCurrencyEngine.steps(paid, terms.rule)).subtract(before.cash).subtract(asTaken)
        return Refund(amount, shares, cashOf(shares, bill.payments, terms.rule, most), before.amount.add(amount) >= bill.total.subtract(EPS))
    }

    /** [amount] in proportion to [weights], each part at [decimals]; the last one takes the rest. */
    fun split(amount: BigDecimal, weights: List<BigDecimal>, decimals: Int): List<BigDecimal> {
        val all = sum(weights)
        val last = weights.indexOfLast { it.signum() > 0 }
        var rest = amount
        return weights.mapIndexed { i, weight ->
            if (weight.signum() <= 0 || rest.signum() <= 0) return@mapIndexed BigDecimal.ZERO
            val part = if (i == last) rest
                else amount.multiply(weight).divide(all, JS).setScale(decimals, RoundingMode.HALF_UP).min(rest)
            rest = rest.subtract(part)
            part
        }
    }

    /**
     * What goes back in its own currency of a payment that was not cash, for a [share] of the [left] it still pays:
     * at the [rate] it was taken at, at least its smallest unit, and all of the [tenderLeft] with the last share.
     */
    fun inItsCurrency(share: BigDecimal, left: BigDecimal, tenderLeft: BigDecimal, rate: BigDecimal, decimals: Int): BigDecimal =
        if (share.compareTo(left) == 0) tenderLeft
        else share.divide(rate, decimals, RoundingMode.HALF_UP).max(BigDecimal.ONE.movePointLeft(decimals)).min(tenderLeft)

    /**
     * [shares] with the cash of them together a round amount: the customer gets it in one hand, so it is rounded once.
     * As they are when the payments have not that much left.
     */
    private fun cashInSteps(shares: List<BigDecimal>, left: List<BigDecimal>, payments: List<Payment>, rule: CashRule?): List<BigDecimal> {
        val cash = sum(shares.filterIndexed { i, _ -> payments[i].cash })
        var diff = if (cash.signum() == 0) BigDecimal.ZERO else TillCurrencyEngine.cash(cash, rule).subtract(cash)
        val out = shares.mapIndexed { i, share ->
            if (!payments[i].cash || share.signum() <= 0 || diff.signum() == 0) return@mapIndexed share
            val part = if (diff.signum() > 0) diff.min(left[i].subtract(share)) else diff.max(share.negate())
            diff = diff.subtract(part)
            share.add(part)
        }
        return if (diff.signum() == 0) out else shares
    }

    /**
     * What is handed over for the [shares] in cash: the company's own as it was taken, first; what came in in another
     * currency then makes the whole a round amount; the whole steps in what is left of [most], when that is less.
     */
    private fun cashOf(shares: List<BigDecimal>, payments: List<Payment>, rule: CashRule?, most: BigDecimal): BigDecimal {
        var owed = BigDecimal.ZERO
        var given = BigDecimal.ZERO
        for (i in payments.indices.filter { payments[it].cash && shares[it].signum() > 0 }.sortedBy { payments[it].foreign }) {
            owed = owed.add(shares[i])
            val out = if (!payments[i].inSteps) shares[i] else {
                val inSteps = TillCurrencyEngine.steps(owed, rule).subtract(given).max(BigDecimal.ZERO)
                val due = if (inSteps.signum() == 0 && given.signum() == 0) shares[i] else inSteps // never down to nothing
                val left = most.subtract(given).max(BigDecimal.ZERO)
                if (due <= left) due else TillCurrencyEngine.steps(left, rule?.copy(mode = "down"))
            }
            given = given.add(out)
        }
        return given
    }

    /** The lines of a bill, and what refunds have taken of each. */
    private class Lines(private val bill: Bill, decimals: Int) {
        private val goods = bill.goods.map { Open(it, null) }
        private val service = bill.service?.let { Open(it, decimals) }
        private val rounding = Open(Line(BigDecimal.ONE, bill.rounding, BigDecimal.ZERO), null)

        val allBack: Boolean get() = goods.all { it.back } && service?.back != false && rounding.back
        val roundingOut: BigDecimal get() = if (rounding.back) BigDecimal.ZERO else bill.rounding

        /** Takes [taken] goods back, with what goes along with them; returns what all of it is worth. */
        fun take(taken: Map<Int, BigDecimal>): BigDecimal {
            var value = sum(taken.map { (i, quantity) -> goods[i].take(quantity) })
            if (goods.all { it.back } && !rounding.back) value = value.add(rounding.take(rounding.left))
            val net = sum(bill.goods.map { it.subtotal })
            if (service != null && service.left.signum() > 0 && net.signum() > 0) {
                val netTaken = sum(taken.map { (i, quantity) -> bill.goods[i].let { it.subtotal.multiply(quantity).divide(it.quantity, JS) } })
                val share = if (goods.all { it.back }) service.left
                    else netTaken.divide(net, 6, RoundingMode.HALF_UP).min(service.left)
                if (share.signum() > 0) value = value.add(service.take(share))
            }
            return value
        }
    }

    /** [wholeTo]: the decimals a part of the line is rounded to (a service charge goes back in whole units). */
    private class Open(private val line: Line, private val wholeTo: Int?) {
        private var quantity = BigDecimal.ZERO
        private var subtotal = BigDecimal.ZERO
        private var tax = BigDecimal.ZERO
        val left: BigDecimal get() = line.quantity.subtract(quantity)
        val back: Boolean get() = line.free || left.signum() <= 0

        fun take(q: BigDecimal): BigDecimal {
            val last = q.compareTo(left) == 0
            fun part(of: BigDecimal, gone: BigDecimal): BigDecimal {
                if (last) { // exactly what is left of it, never past nothing (a bill rounded down has a line below that)
                    return of.subtract(gone).let { if (of.signum() < 0) it.min(BigDecimal.ZERO) else it.max(BigDecimal.ZERO) }
                }
                val share = of.multiply(q.divide(line.quantity, JS)).setScale(6, RoundingMode.HALF_UP)
                return if (wholeTo == null) share else share.setScale(wholeTo, RoundingMode.HALF_UP)
            }
            val net = part(line.subtotal, subtotal)
            val vat = part(line.tax, tax)
            quantity = quantity.add(q)
            subtotal = subtotal.add(net)
            tax = tax.add(vat)
            return net.add(vat)
        }
    }

    private fun sum(of: List<BigDecimal>): BigDecimal = of.fold(BigDecimal.ZERO, BigDecimal::add)
}
