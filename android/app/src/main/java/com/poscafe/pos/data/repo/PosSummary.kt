package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.entity.ExpenseEntity

/**
 * The Summary screen's figures for one period and filter: sales, expenses, and sales set against the cost of the goods
 * sold. Sales and cost come from [PosReport.build], so they match the POS report; expenses are the till's own expense
 * records. Pure, tested in PosSummaryTest.
 */
object PosSummary {

    /** One expense category in the period. */
    data class Category(val name: String, val amount: Double, val count: Int)

    data class Expenses(val total: Double, val count: Int, val categories: List<Category>)

    data class Figures(
        /** Takings including tax: the POS report's Total Sales. */
        val sales: Double,
        val receipts: Int,
        val tax: Double,
        val refunds: Double,
        val refundCount: Int,
        val cogs: Double,
        val expenses: Expenses,
    ) {
        val avgSale: Double get() = if (receipts == 0) 0.0 else sales / receipts

        /** What the goods sold for, without the tax collected on them. */
        val salesExTax: Double get() = sales - tax

        /** The POS report's Total Profit. */
        val grossProfit: Double get() = salesExTax - cogs

        /** Gross profit as a share of sales without tax; null when nothing was sold. */
        val margin: Double? get() = if (salesExTax > 0.005) grossProfit / salesExTax * 100 else null

        /** Cost of goods as a share of sales without tax; null when nothing was sold. */
        val costShare: Double? get() = if (salesExTax > 0.005) cogs / salesExTax * 100 else null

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
        cogs = r.cogs,
        expenses = expenses,
    )

    private const val OTHER = "Other"
}
