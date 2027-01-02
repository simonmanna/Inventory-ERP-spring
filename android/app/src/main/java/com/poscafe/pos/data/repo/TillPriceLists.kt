package com.poscafe.pos.data.repo

/** The lists a customer has without anybody choosing one: [id] prices their sales, and any of [ids] needs no manager. */
data class AutomaticLists(val id: String? = null, val name: String? = null, val ids: List<String> = emptyList())

/** A list of this till; one that is not [offered] is only there because another is taken from it. */
data class TillList(val id: String, val name: String, val isDefault: Boolean, val offered: Boolean)

/** One button of the till; [id] null is a company without a default list: the catalogue prices. */
data class ListChoice(val id: String?, val name: String, val current: Boolean)

/**
 * The price list of a till sale (ADR-S113), from what the till has synced: the rules of the web till
 * (`web/src/features/pos/till-price-lists.ts`). A sale has the prices of the list its customer has anyway: their own, the one
 * of their category, or the default one. The cashier may choose another one of the lists offered at the till. No list is
 * known by its name here.
 */
class TillPriceLists(private val lists: List<PriceList>, private val currency: String, private val today: String) {

    /** The lists that price till sales today, whoever they are for (the server's `VALID_LIST`). */
    private val usable = lists.filter {
        it.customerSiteId == null && it.validOn(today) && (it.currencyCode.isNullOrEmpty() || it.currencyCode.equals(currency, ignoreCase = true))
    }

    private fun standardOf(of: List<PriceList>) = of.find { it.isDefault && it.branchId == null }

    /** Whether the till can price a sale on this list: it has synced it, and it is good today. */
    fun canPriceOn(id: String?): Boolean = id == null || usable.any { it.id == id }

    /** The lists of a till of this branch, the default one first; empty when there is nothing to choose. */
    fun ofTill(branchId: String?): List<TillList> {
        if (lists.isEmpty() || lists.any { it.tillSelectable == null }) return emptyList()
        val here = usable.filter { it.branchId == null || it.branchId == branchId }
        val standard = standardOf(here)
        val rows = here.map { TillList(it.id, it.name, it === standard, it === standard || it.tillSelectable == true) }
            .sortedWith(compareByDescending<TillList> { it.isDefault }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        return if (rows.any { it.offered && !it.isDefault }) rows.filter { it.offered } else emptyList()
    }

    /** The lists of a sale to nobody in particular: the default one, if there is one. */
    fun ofAnybody(): AutomaticLists = standardOf(usable)?.let { AutomaticLists(it.id, it.name, listOf(it.id)) } ?: AutomaticLists()

    /** The lists this customer has anyway. One the till does not know counts as nobody. */
    fun ofCustomer(customer: PriceEngine.Customer?): AutomaticLists {
        if (customer == null) return ofAnybody()
        val ids = listOfNotNull(customer.pricelistId, customer.categoryPricelistId, standardOf(usable)?.id)
            .distinct().filter { id -> usable.any { it.id == id } }
        val first = ids.firstOrNull() ?: return AutomaticLists()
        return AutomaticLists(first, usable.first { it.id == first }.name, ids)
    }

    companion object {
        /** What the till offers for this sale, the usual list first; empty when there is nothing to choose. */
        fun choices(lists: List<TillList>, automatic: AutomaticLists, chosen: String?): List<ListChoice> {
            val offered = lists.filter { it.offered }.map { it.id to it.name }
            if (offered.isEmpty()) return emptyList()
            val all: List<Pair<String?, String>> = when {
                automatic.id == null -> listOf<Pair<String?, String>>(null to "Normal prices") + offered
                offered.none { it.first == automatic.id } -> listOf<Pair<String?, String>>(automatic.id to (automatic.name ?: "Own prices")) + offered
                else -> offered
            }
            if (all.size < 2) return emptyList()
            val inForce = chosen ?: automatic.id
            return all.map { (id, name) -> ListChoice(id, name, id == inForce) }
        }

        /** What a sale keeps when the cashier picks a button: nothing for the list it has anyway. */
        fun chosen(picked: String?, automatic: AutomaticLists): String? = picked.takeIf { it != automatic.id }

        /** True when a manager has to approve the chosen list for this customer. */
        fun needsManager(automatic: AutomaticLists, chosen: String?): Boolean = chosen != null && chosen !in automatic.ids

        /** The choice after another customer was picked: a chosen list stays, the default one does not. */
        fun forNextCustomer(lists: List<TillList>, chosen: String?): String? =
            chosen?.takeIf { id -> lists.find { it.id == id }?.isDefault != true }
    }
}
