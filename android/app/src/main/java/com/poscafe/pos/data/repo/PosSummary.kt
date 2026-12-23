package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.entity.ExpenseEntity

/**
 * The Summary screen's figures for one period and filter: sales, expenses, and sales set against the cost of the goods
 * sold. Sales, refunds and cost come from [PosReport.build], the POS report's engine; refunds and voids come off the
 * sales, their tax and (for goods put back on the shelf) the cost. Expenses are the till's own expense records. Pure,
 * tested in PosSummaryTest.
 */
object PosSummary {

    /** One expense category in the period. */
    data class Category(val name: String, val amount: Double, val count: Int)

    data class Expenses(val total: Double, val count: Int, val categories: List<Category>)

    data class Figures(
        /** Takings including tax, before refunds: the POS report's Total Sales. */
        val sales: Double,
        val receipts: Int,
        /** Tax included in [sales]. */
        val tax: Double,
        /** What the refunds and voids in the period took back, tax included ([PosReport.Result.refunds]). */
        val refunds: Double,
        /** How many refunds and voids that is. */
        val refundCount: Int,
        /** The tax those refunds gave back. */
        val refundTax: Double = 0.0,
        /** Cost of the goods sold, before refunds. */
        val cogs: Double,
        /** Cost of the refunded goods that went back on the shelf. */
        val refundCost: Double = 0.0,
        val expenses: Expenses,
    ) {
        /** The average receipt, before refunds (the POS report's Avg ticket). */
        val avgSale: Double get() = if (receipts == 0) 0.0 else sales / receipts

        /** What customers paid and kept: sales less refunds, tax included. The Sales card's headline. */
        val netSales: Double get() = sales - refunds

        /** Tax on the sales kept. */
        val netTax: Double get() = tax - refundTax

        /** What the goods kept sold for, without the tax collected on them. */
        val salesExTax: Double get() = netSales - netTax

        /** What the goods kept cost: refunded goods put back on the shelf come off, wasted ones stay. */
        val netCogs: Double get() = cogs - refundCost

        val grossProfit: Double get() = salesExTax - netCogs

        /** Gross profit as a share of sales without tax; null when nothing was sold. */
        val margin: Double? get() = if (salesExTax > 0.005) grossProfit / salesExTax * 100 else null

        /** Cost of goods as a share of sales without tax; null when nothing was sold. */
        val costShare: Double? get() = if (salesExTax > 0.005) netCogs / salesExTax * 100 else null

        val afterExpenses: Double get() = grossProfit - expenses.total
    }

    /**
     * Expenses dated in [start, end) (epoch ms) that match the cashier and payment method picked (null = any).
     * Categories merge however they were typed and come largest first; past [top] the rest fold into "Other".
     */
    fun expenses(
        rows: List<ExpenseEntity>,
        start: Long,
        end: Long,
        cashierId: String? = null,
        method: String? = null,
        top: Int = 4,
    ): Expenses {
        val picked = rows.filter {
            // A discarded expense was refused by the server and given up on: it never happened.
            it.syncStatus != "discarded" &&
                it.occurredAt >= start && it.occurredAt < end &&
                (cashierId == null || it.actorUserId == cashierId) &&
                (method == null || it.paymentMethod == method)
        }
        val merged = picked.groupBy { it.category.trim().lowercase() }.map { (_, rs) ->
            val spellings = rs.map { it.category.trim() }
            // "Transport" over "transport" or "TRANSPORT", whichever was typed first.
            val name = spellings.firstOrNull { it != it.uppercase() && it.first().isUpperCase() }
                ?: spellings.firstOrNull { it != it.uppercase() }
                ?: spellings.first()
            Category(name.ifBlank { OTHER }, rs.sumOf { it.amount }, rs.size)
        }
        val named = merged.filter { !it.name.equals(OTHER, ignoreCase = true) }.sortedByDescending { it.amount }
        val rest = named.drop(top) + merged.filter { it.name.equals(OTHER, ignoreCase = true) }
        val categories = when {
            rest.isEmpty() -> named
            // One more line reads better than an "Other" holding a single category.
            rest.size == 1 -> named.take(top) + rest
            else -> named.take(top) + Category(OTHER, rest.sumOf { it.amount }, rest.sumOf { it.count })
        }
        return Expenses(picked.sumOf { it.amount }, picked.size, categories)
    }

    fun figures(r: PosReport.Result, expenses: Expenses) = Figures(
        sales = r.gross,
        receipts = r.count,
        tax = r.tax,
        refunds = r.refunds,
        refundCount = r.refundCount + r.voidCount,
        refundTax = r.refundTax,
        cogs = r.cogs,
        refundCost = r.refundCost,
        expenses = expenses,
    )

    private const val OTHER = "Other"
}
