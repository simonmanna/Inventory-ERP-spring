package com.poscafe.pos.data.repo

import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import kotlin.math.abs
import kotlin.math.round

/**
 * Which unit is sold (the web till's `unit-choice.ts`): a product marked for it is sold by the piece, the packet or the
 * carton, and the till asks when it is tapped. The answer only says how many go on the sale: a packet of 20 is added as 20
 * pieces, and full packs have the pack price by the rule of ADR-S115, whichever button was pressed.
 */
object UnitChoice {
    /** [quantity]: how many of the product's sales unit go on the sale for one of this unit. */
    data class Choice(val uomId: String, val name: String, val quantity: Double)

    /** The units the product is sold in, the smallest first; fewer than two are no question. */
    fun of(product: ProductEntity, units: List<ProductUomEntity>): List<Choice> {
        val base = product.uomId ?: return emptyList()
        if (!product.askUnitAtTill || product.hasVariants) return emptyList()
        fun ProductUomEntity.size() = factor.toDoubleOrNull()?.takeIf { it > 0 }
        fun ProductUomEntity.label() = uomName ?: uomCode ?: ""
        val sales = product.salesUomId?.takeIf { it != base }
        val salesUnit = units.find { it.uomId == sales }
        val per = if (sales == null) 1.0 else salesUnit?.size() ?: return emptyList()
        val out = mutableListOf(Choice(sales ?: base, salesUnit?.label() ?: product.uomName ?: "", 1.0))
        val others = listOf(Triple(base, product.uomName ?: "", 1.0)) +
            units.filter { it.isSales }.mapNotNull { u -> u.size()?.let { Triple(u.uomId, u.label(), it) } }
        for ((id, name, size) in others) {
            val n = round(size / per)
            // A unit that is not a whole number of sales units is left out: a line counts in the sales unit.
            if (n < 1 || abs(size / per - n) >= 1e-6 || out.any { it.uomId == id }) continue
            out += Choice(id, name, n)
        }
        return out.sortedBy { it.quantity }.takeIf { it.size > 1 }.orEmpty()
    }
}
