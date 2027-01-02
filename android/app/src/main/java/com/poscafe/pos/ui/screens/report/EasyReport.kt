package com.poscafe.pos.ui.screens.report

import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.ui.components.Money
import com.poscafe.pos.ui.screens.manage.LOW_STOCK_DEFAULT
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** The buttons of the Easy Report, in the order they show. */
internal enum class EasyQuestion(val label: String) {
    Today("Today"),
    Yesterday("Yesterday"),
    Week("This week"),
    Month("This month"),
    TopProducts("Top products"),
    LowStock("Low stock"),
    Expenses("Expenses"),
    Profit("Profit"),
}

/** One answer: a short sentence that says it all, a few more, and sometimes a list. */
internal data class EasyAnswer(
    val headline: String,
    val sentences: List<String> = emptyList(),
    val rows: List<Row> = emptyList(),
    /** Small print: what the figures cover. */
    val note: String? = null,
) {
    data class Row(val name: String, val value: String)
}

/** A product at or below its low-stock level; [onHand] can be below zero when more was sold than was counted in. */
internal data class LowItem(val name: String, val onHand: Double)

/** What the device knows about stock. [known] is false before the first sync has brought any stock figures. */
internal data class StockNow(
    val known: Boolean,
    val low: List<LowItem>,
    /** When the office's figures were last fetched; null on a standalone till. */
    val updatedAt: Long? = null,
)

/**
 * The Easy Report's words. Fixed sentences filled in with the till's own figures: no AI and no internet, so the same
 * figures always read the same. The amounts are those of the Summary ([PosSummary]): after refunds, tax included.
 * Pure, tested in EasyReportTest.
 */
internal object EasyReport {

    private const val SMALL = 0.005
    private const val TOP = 5
    private const val MAX_LOW = 30
    private const val COVERS = "This counts only what was entered on this device."

    /** How a sales period reads inside a sentence. */
    private fun words(q: EasyQuestion): String = when (q) {
        EasyQuestion.Today -> "today"
        EasyQuestion.Yesterday -> "yesterday"
        EasyQuestion.Week -> "this week"
        else -> "this month"
    }

    /** Today, Yesterday, This week and This month. */
    fun sales(q: EasyQuestion, r: PosReport.Result, f: PosSummary.Figures, b: PosSummary.Figures): EasyAnswer {
        val period = words(q)
        val refunded = f.refunds > SMALL
        val headline = when {
            f.receipts == 0 && !refunded ->
                if (q == EasyQuestion.Yesterday) "You did not sell anything yesterday." else "You have not sold anything $period yet."
            f.netSales < -SMALL -> "You gave back more money than you took $period."
            refunded && f.netSales <= SMALL -> "Everything you sold $period was given back."
            else -> "You sold ${Money.format(f.netSales)} $period."
        }
        val sentences = buildList {
            if (f.receipts > 0) add("You made ${plural(f.receipts, "sale")}.")
            if (refunded) {
                add(
                    if (f.netSales > SMALL) "${Money.format(f.refunds)} was given back for refunds or cancelled sales. It is already taken off."
                    else "You took ${Money.format(f.sales)} and gave back ${Money.format(f.refunds)}.",
                )
            }
            paid(r, refunded)?.let(::add)
            add(compared(q, f.netSales, b.netSales))
            busiest(r)?.let(::add)
            r.items.firstOrNull { it.amount > SMALL }?.let { add("Your best seller was ${it.name} (${qty(it.qty)} sold).") }
            if (f.expenses.total > SMALL) add("You spent ${Money.format(f.expenses.total)} on expenses.")
        }
        return EasyAnswer(headline, sentences, note = COVERS)
    }

    private fun compared(q: EasyQuestion, now: Double, before: Double): String {
        val diff = now - before
        val amount = Money.format(abs(diff))
        // A day that is not over is not "worse" than a whole one: give yesterday's figure and leave it there.
        if (q == EasyQuestion.Today) {
            return when {
                before <= SMALL -> "You sold nothing yesterday."
                diff > SMALL -> "Today is already $amount more than all of yesterday."
                else -> "All of yesterday was ${Money.format(before)}."
            }
        }
        val other = when (q) {
            EasyQuestion.Yesterday -> "the day before"
            EasyQuestion.Week -> "in the same days last week"
            else -> "in the same days last month"
        }
        return when {
            before <= SMALL -> if (q == EasyQuestion.Yesterday) "You sold nothing the day before." else "You sold nothing $other."
            abs(diff) <= SMALL -> "Sales were the same as $other."
            else -> "You sold $amount ${if (diff > 0) "more" else "less"} than $other."
        }
    }

    /** "Customers paid UGX 525,000 in cash, UGX 390,000 by mobile money and UGX 520,000 by card." */
    private fun paid(r: PosReport.Result, refunded: Boolean): String? {
        val methods = r.byMethod.filter { it.amount > SMALL }
        if (methods.isEmpty()) return null
        if (methods.size == 1) return "All of it was paid ${how(methods[0].key)}."
        val parts = methods.map { "${Money.format(it.amount)} ${how(it.key)}" }
        return (if (refunded) "Before refunds, customers paid " else "Customers paid ") + joined(parts) + "."
    }

    private fun how(method: String): String = when (method) {
        "cash" -> "in cash"
        "card" -> "by card"
        "mobile_money" -> "by mobile money"
        "bank" -> "by bank"
        "store_credit" -> "with store credit"
        else -> "by " + PosReport.methodLabel(method).lowercase()
    }

    private fun joined(parts: List<String>): String =
        if (parts.size < 2) parts.joinToString() else parts.dropLast(1).joinToString(", ") + " and " + parts.last()

    /** The best hour of one day or the best day of several; null when there is nothing to choose from. */
    private fun busiest(r: PosReport.Result): String? {
        if (r.byDay.size <= 1) {
            val hours = r.byHour.filter { it.count > 0 }
            if (hours.size < 2) return null
            val h = hours.maxBy { it.amount }.key.toInt()
            return "You sold the most between ${clock(h)} and ${clock((h + 1) % 24)}."
        }
        val days = r.byDay.filter { it.count > 0 }
        if (days.size < 2) return null
        val best = days.maxBy { it.amount }
        return "Your best day was ${best.date.format(DAY_NAME)}, with ${Money.format(best.amount)}."
    }

    private fun clock(hour: Int): String = when {
        hour == 0 -> "midnight"
        hour == 12 -> "noon"
        hour < 12 -> "$hour am"
        else -> "${hour - 12} pm"
    }

    /** The goods that brought in the most money over the last 7 days. */
    fun topProducts(r: PosReport.Result): EasyAnswer {
        val items = r.items.filter { it.amount > SMALL }.take(TOP)
        val first = items.firstOrNull() ?: return EasyAnswer("You have not sold anything in the last 7 days.", note = COVERS)
        return EasyAnswer(
            headline = "${first.name} is your best seller.",
            sentences = listOf(
                "In the last 7 days you sold ${qty(first.qty)} and took ${Money.format(first.amount)}.",
            ) + if (items.size > 1) listOf("These ${items.size} products brought in the most money:") else emptyList(),
            rows = if (items.size > 1) {
                items.mapIndexed { i, it -> EasyAnswer.Row("${i + 1}. ${it.name} (${qty(it.qty)} sold)", Money.format(it.amount)) }
            } else {
                emptyList()
            },
            note = if (r.refunds > SMALL) "$COVERS Refunds are not taken off here." else COVERS,
        )
    }

    fun lowStock(s: StockNow, zone: ZoneId): EasyAnswer {
        if (!s.known) {
            return EasyAnswer("This device has no stock numbers yet.", listOf("Open Sync and sync once, then tap Low stock again."))
        }
        val meaning = "Low means ${qty(LOW_STOCK_DEFAULT)} or fewer left, or the level you set for the item."
        val note = s.updatedAt?.let { "$meaning Last synced ${moment(it, zone)}." } ?: meaning
        if (s.low.isEmpty()) return EasyAnswer("Your stock looks good.", listOf("Nothing is running low."), note = note)
        val sorted = s.low.sortedWith(compareBy({ it.onHand.coerceAtLeast(0.0) }, { it.name.lowercase() }))
        val gone = sorted.count { it.onHand <= 0 }
        val n = sorted.size
        return EasyAnswer(
            headline = when {
                gone == n -> if (n == 1) "1 product is finished." else "${count(n)} products are finished."
                n == 1 -> "1 product is running low."
                else -> "${count(n)} products are low or finished."
            },
            sentences = buildList {
                if (gone in 1 until n) add("${count(gone)} of them ${if (gone == 1) "has" else "have"} none left.")
                if (n > MAX_LOW) add("Here are the first $MAX_LOW. Open Inventory to see them all.")
            },
            rows = sorted.take(MAX_LOW).map { EasyAnswer.Row(it.name, if (it.onHand <= 0) "None left" else "${qty(it.onHand)} left") },
            note = note,
        )
    }

    /** This month's spending, by category. */
    fun expenses(f: PosSummary.Figures, b: PosSummary.Figures): EasyAnswer {
        val e = f.expenses
        val last = b.expenses.total
        val before = if (last > SMALL) "In the same days last month you spent ${Money.format(last)}." else null
        if (e.total <= SMALL) return EasyAnswer("You have not recorded any expenses this month.", listOfNotNull(before), note = COVERS)
        val categories = e.categories.filter { it.amount > SMALL }
        return EasyAnswer(
            headline = "You spent ${Money.format(e.total)} this month.",
            sentences = listOfNotNull(
                "You recorded ${plural(e.count, "expense")}.",
                before,
                if (categories.size > 1) "This is where the money went:" else categories.firstOrNull()?.let { "It all went on ${it.name}." },
            ),
            rows = if (categories.size > 1) categories.map { EasyAnswer.Row(it.name, Money.format(it.amount)) } else emptyList(),
            note = COVERS,
        )
    }

    /** What is left of this month's sales after tax, goods and expenses. */
    fun profit(r: PosReport.Result, f: PosSummary.Figures): EasyAnswer {
        if (f.receipts == 0 && f.refunds <= SMALL && f.expenses.total <= SMALL) {
            return EasyAnswer("You have no sales or expenses this month yet.", note = COVERS)
        }
        val left = f.afterExpenses
        val noCost = r.items.count { it.amount > SMALL && it.cost <= SMALL }
        return EasyAnswer(
            headline = when {
                left > SMALL -> "You made ${Money.format(left)} profit this month."
                left < -SMALL -> "You lost ${Money.format(-left)} this month."
                else -> "You made no profit and no loss this month."
            },
            sentences = buildList {
                if (noCost == 1) add("Be careful: 1 product you sold has no cost price, so your real profit is lower.")
                if (noCost > 1) add("Be careful: ${count(noCost)} products you sold have no cost price, so your real profit is lower.")
                add("This is how it adds up:")
            },
            rows = buildList {
                add(EasyAnswer.Row("You sold", signedMoney(f.netSales)))
                if (abs(f.netTax) > SMALL) add(EasyAnswer.Row("Tax in those sales", signedMoney(-f.netTax)))
                add(EasyAnswer.Row("Cost of the goods", signedMoney(-f.netCogs)))
                add(EasyAnswer.Row("Expenses", signedMoney(-f.expenses.total)))
                add(EasyAnswer.Row(if (left < -SMALL) "Loss" else "Profit", signedMoney(left)))
            },
            note = COVERS,
        )
    }

    private fun count(n: Int): String = "%,d".format(Locale.US, n)

    /** "3", "1,200" or "2.5": no more decimals than needed. */
    internal fun qty(v: Double): String {
        val d = BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
        return "%,.${d.scale().coerceAtLeast(0)}f".format(Locale.US, d)
    }

    private fun moment(at: Long, zone: ZoneId): String {
        val t = Instant.ofEpochMilli(at).atZone(zone)
        val today = LocalDate.now(zone)
        val day = when (t.toLocalDate()) {
            today -> "today"
            today.minusDays(1) -> "yesterday"
            else -> "on " + t.format(DAY_NAME)
        }
        return "$day at ${t.format(TIME)}"
    }

    private val DAY_NAME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
}
