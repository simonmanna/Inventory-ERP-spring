package com.poscafe.pos.data.repo

import kotlin.math.floor

/** One rule of a price list, as the `priceLists` pull scope sends it. */
data class PriceRule(
    /** `product`, `category` or `all`. */
    val scope: String,
    val productId: String? = null,
    val productCategoryId: String? = null,
    val partnerId: String? = null,
    val partnerCategoryId: String? = null,
    val variantId: String? = null,
    val uomId: String? = null,
    val minQuantity: Double = 0.0,
    val branchId: String? = null,
    val validFrom: String? = null,
    val validTo: String? = null,
    /** `fixed`, `discount`, `surcharge`, or a price worked out from the cost, which only the server knows. */
    val compute: String,
    val value: Double = 0.0,
    val priority: Double = 0.0,
) {
    fun validOn(today: String): Boolean = validOn(validFrom, validTo, today)
}

/** A price list of the company with its rules. Built once per sync: the rules of a product are looked up, not searched for. */
class PriceList(
    val id: String,
    val name: String,
    val isDefault: Boolean = false,
    val currencyCode: String? = null,
    val branchId: String? = null,
    val customerSiteId: String? = null,
    val basePricelistId: String? = null,
    val validFrom: String? = null,
    val validTo: String? = null,
    /** A cashier may choose the list for a sale (ADR-S113); null: an older server did not say. */
    val tillSelectable: Boolean? = null,
    val items: List<PriceRule> = emptyList(),
) {
    private val byProduct = items.filter { it.scope == "product" }.groupBy { it.productId }
    private val others = items.filter { it.scope != "product" }

    fun rulesFor(productId: String): List<PriceRule> = byProduct[productId].orEmpty() + others

    fun validOn(today: String): Boolean = validOn(validFrom, validTo, today)
}

/** Whether `today` (yyyy-MM-dd) lies in the days of a list or a rule; they come as dates or as times. */
private fun validOn(from: String?, to: String?, today: String): Boolean =
    (from.isNullOrEmpty() || from.take(10) <= today) && (to.isNullOrEmpty() || to.take(10) >= today)

/**
 * The price of a till line without the server: ADR-S113 (price lists) and ADR-S115 (full packs). This is the web till's
 * `estimatePrice` (`web/src/features/sales-field/offline-sales.ts`) line for line, in the order of the server's
 * `SalesPricingEngine`: rules bound to the customer in any list; the list chosen for the sale, else the customer's own and
 * the one of their category; then the default one. Within a list the best rule wins (priority, size, product > category >
 * all, customer, the unit sold, larger quantity). As many pieces as fill a pack have its price and the rest the single one.
 *
 * What the till cannot know (agreements, promotions, prices from the cost, rules for a customer category) is the server's:
 * it prices every sale again and flags a difference. Prices are doubles rounded to six decimals, as in the web till and in
 * [CartEngine]; `contract-tests/sync-protocol/parity/till-prices.json` holds examples that the server, the web till and
 * this engine all pass (PriceEngineParityTest).
 */
object PriceEngine {

    /** A unit that holds more than one base unit; [price]: its own normal price (that of the size for a size), or null. */
    data class Pack(val uomId: String, val factor: Double, val price: Double?)

    /** What is sold. [listPrice] is per sales unit: the product's price, or that of the size. */
    data class Goods(
        val productId: String,
        val categoryId: String? = null,
        val listPrice: Double,
        val baseUomId: String? = null,
        val salesUomId: String? = null,
        /** Base units in one sales unit. */
        val salesFactor: Double = 1.0,
        val variantId: String? = null,
        val packs: List<Pack> = emptyList(),
    )

    /** The customer's own list and the one of their category. */
    data class Customer(val id: String, val pricelistId: String? = null, val categoryPricelistId: String? = null)

    /** [PACK]: the normal price, with full packs. */
    enum class Source { PRICE_LIST, PACK, NORMAL }

    data class Estimate(
        val unitPrice: Double,
        val discountPercent: Double = 0.0,
        val source: Source = Source.NORMAL,
        /** Only the server knows the price. */
        val guess: Boolean = false,
    ) {
        /** What one costs, less the discount of the rule. */
        val net: Double get() = at6(unitPrice * (1 - discountPercent / 100))
    }

    /** What a pack must save on each piece to count: the server's `SMALLEST_SAVING`. */
    private const val SMALLEST_SAVING = 0.00001

    /** JavaScript's `Math.round((n + EPSILON) * 1e6) / 1e6`, as the web till rounds. */
    internal fun at6(n: Double): Double = floor((n + Math.ulp(1.0)) * 1e6 + 0.5) / 1e6

    fun estimate(
        goods: Goods,
        quantity: Double,
        lists: List<PriceList>,
        today: String,
        customer: Customer? = null,
        /** The list the cashier chose: it stands in for the customer's own and that of their category. */
        chosenListId: String? = null,
        branchId: String? = null,
        /** False: only the list of the sale counts, not the default one behind it (the price on a tile). */
        fallBack: Boolean = true,
    ): Estimate = Run(goods, quantity, lists, today, customer, chosenListId, branchId, fallBack).estimate()

    private class Hit(val rule: PriceRule, val list: PriceList)

    /** The pieces of the line counted in one unit, and what one of that unit costs normally. */
    private class Sold(val uomId: String, val factor: Double, val list: Double)

    private class Part(val count: Double, val price: Estimate)

    private class Run(
        val goods: Goods,
        val quantity: Double,
        val lists: List<PriceList>,
        val today: String,
        val customer: Customer?,
        val chosenListId: String?,
        val branchId: String?,
        val fallBack: Boolean,
    ) {
        val baseUnit = goods.baseUomId.orEmpty()
        val unit = goods.salesUomId ?: baseUnit
        val factor = if (unit.isNotEmpty() && unit != baseUnit) goods.salesFactor else 1.0
        val pieces = quantity * factor
        val piece = goods.listPrice / factor
        val line = Sold(unit, factor, goods.listPrice)
        val packs = goods.packs.filter { it.factor > 1 }.sortedWith(
            compareByDescending<Pack> { it.factor }.thenBy { it.price ?: Double.POSITIVE_INFINITY }.thenBy { it.uomId },
        )

        /** Every rule that fits these goods, whoever it is for: the goods, the day, the size, the unit and quantity, the branch. */
        fun fittingIn(u: Sold): List<Hit> = lists.filter { it.customerSiteId == null && it.validOn(today) }.flatMap { l ->
            l.rulesFor(goods.productId).filter { i ->
                i.validOn(today) &&
                    (i.scope == "product" || i.scope == "all" ||
                        (i.scope == "category" && i.productCategoryId != null && i.productCategoryId == goods.categoryId)) &&
                    (i.variantId == null || i.variantId == goods.variantId) &&
                    (if (i.uomId != null) i.uomId == u.uomId && i.minQuantity <= pieces / u.factor else i.minQuantity <= pieces) &&
                    (i.branchId == null || i.branchId == branchId)
            }.map { Hit(it, l) }
        }

        fun own(h: Hit) = customer != null && h.rule.partnerId == customer.id

        val better: Comparator<Hit> = compareByDescending<Hit> { it.rule.priority }
            .thenByDescending { it.rule.variantId != null }
            .thenByDescending { when (it.rule.scope) { "product" -> 3; "category" -> 2; else -> 1 } }
            .thenByDescending { it.rule.partnerId != null }
            .thenByDescending { it.rule.uomId != null && it.rule.uomId != baseUnit } // the unit sold before the stock unit
            .thenByDescending { it.rule.minQuantity }

        /** The first of equal ones wins, in the order the server sent them. */
        fun best(u: Sold, of: (Hit) -> Boolean): Hit? = fittingIn(u).filter(of).minWithOrNull(better)

        fun onList(l: PriceList): (Hit) -> Boolean =
            { h -> h.list === l && (own(h) || (h.rule.partnerId == null && h.rule.partnerCategoryId == null)) }

        fun price(h: Hit, depth: Int, u: Sold): Estimate {
            val v = h.rule.value
            if (h.rule.compute == "fixed") return Estimate(v * (if (h.rule.uomId != null) 1.0 else u.factor), 0.0, Source.PRICE_LIST)
            val baseList = h.list.basePricelistId?.takeIf { depth < 3 }?.let { id -> lists.find { it.id == id } }
            val b = baseList?.let { best(u, onList(it)) }?.let { price(it, depth + 1, u) }
            val base = b?.net ?: u.list
            return when (h.rule.compute) {
                "discount" -> Estimate(base, v, Source.PRICE_LIST, b?.guess == true)
                "surcharge" -> Estimate(base * (1 + v / 100), 0.0, Source.PRICE_LIST, b?.guess == true)
                else -> Estimate(u.list, guess = true) // from the cost: the server knows it
            }
        }

        fun normal(u: Sold) = Estimate(u.list)

        /** A pack without a normal price of its own costs what its pieces do; it is then no pack on the normal prices. */
        fun packUnit(p: Pack) = Sold(p.uomId, p.factor, p.price ?: (piece * p.factor))

        /** The line as single pieces and full packs, where [level] says what one unit costs; null when packs change nothing. */
        fun byPieces(level: (Sold) -> Estimate?): Estimate? {
            if (packs.isEmpty() || !(pieces > 0)) return null
            val one = Sold(baseUnit, 1.0, piece)
            val single = level(one)
            val each = single?.net ?: piece
            val entered = if (factor == 1.0) single else level(line)
            val saved = if (entered != null) each * factor - entered.net else 0.0
            if (saved <= -SMALLEST_SAVING * factor) return null // a pack dearer than single ones: its price was set on purpose
            val parts = mutableListOf<Part>()
            var rest = pieces
            for (p in packs) {
                val count = floor(rest / p.factor + 1e-9)
                val e = (if (count > 0) level(packUnit(p)) else null) ?: continue
                if (each * p.factor - e.net < SMALLEST_SAVING * p.factor) continue
                parts += Part(count, e)
                rest -= count * p.factor
            }
            if (parts.isEmpty() && saved < SMALLEST_SAVING * factor) return null
            if (rest > 1e-9) parts += Part(rest, single ?: normal(one))
            val first = parts[0].price.discountPercent
            val same = parts.all { it.price.discountPercent == first }
            val total = parts.fold(0.0) { s, p -> s + p.count * (if (same) p.price.unitPrice else p.price.net) }
            return Estimate(at6(total / quantity), if (same) first else 0.0, guess = parts.any { it.price.guess })
        }

        val normalPacks = byPieces(::normal)

        /** The normal price of this quantity: what a percentage is taken from. */
        val lineNow = if (normalPacks != null) Sold(line.uomId, line.factor, normalPacks.unitPrice) else line

        fun tier(of: (Hit) -> Boolean): Estimate? {
            val level = { u: Sold -> (if (u === line) lineNow else u).let { n -> best(n, of)?.let { price(it, 0, n) } } }
            return byPieces(level)?.copy(source = Source.PRICE_LIST) ?: level(line)
        }

        fun only(l: PriceList?): Estimate? = l?.let { tier(onList(it)) }
        fun listed(id: String?): Estimate? = id?.let { i -> only(lists.find { it.id == i }) }

        fun estimate(): Estimate {
            val e = tier(::own)
                ?: (if (chosenListId != null) listed(chosenListId)
                    else listed(customer?.pricelistId) ?: listed(customer?.categoryPricelistId))
                ?: branchId?.takeIf { fallBack }?.let { b -> only(lists.find { it.isDefault && it.branchId == b }) }
                ?: (if (fallBack) only(lists.find { it.isDefault && it.branchId == null && it.customerSiteId == null }) else null)
                ?: normalPacks?.copy(source = Source.PACK)
                ?: normal(line)
            val forSomeCategory = customer != null && (listOf(line) + packs.map(::packUnit)).any { u ->
                fittingIn(u).any { it.rule.partnerCategoryId != null && !own(it) }
            }
            return if (forSomeCategory) e.copy(guess = true) else e
        }
    }
}
