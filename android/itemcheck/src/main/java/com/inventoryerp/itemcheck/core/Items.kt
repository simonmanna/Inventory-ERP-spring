package com.inventoryerp.itemcheck.core

import kotlinx.serialization.Serializable
import java.math.BigDecimal
import java.util.Locale

/** One item of the shop. */
@Serializable
data class Item(
    /** The code in the ERP, or one made here for an item that is in no list. */
    val id: String,
    val name: String,
    /** As written in the list. */
    val price: String? = null,
    /** The barcodes the list had. */
    val codes: List<String> = emptyList(),
    /** Barcodes scanned here that the list did not have; they can go into the ERP. */
    val found: List<String> = emptyList(),
) {
    /** Two sizes of one item share it. */
    val family: String get() = Sizes.family(name).ifEmpty { id }
    /** Made in this app; the ERP does not know its code. */
    val byHand: Boolean get() = id.startsWith(BY_HAND)
    fun has(code: String) = (codes + found).any { Codes.key(it) == Codes.key(code) }

    companion object { const val BY_HAND = "NEW-" }
}

object Codes {
    /** One spelling for a code: a 12-digit American barcode is the same as the 13-digit one with a zero in front. */
    fun key(code: String): String = code.trim().let { c -> if (c.isNotEmpty() && c.all(Char::isDigit)) c.trimStart('0') else c }
}

/** The shop's item list as a CSV file. The columns have the names of the ERP's product import, so a file can go both ways. */
object ItemList {
    class Read(val items: List<Item>, val problems: List<String>)

    private val COLUMNS = mapOf(
        "code" to "id", "productcode" to "id", "itemcode" to "id", "sku" to "sku",
        "name" to "name", "productname" to "name", "item" to "name",
        "barcode" to "barcode", "ean" to "barcode",
        "price" to "price", "salesprice" to "price", "priceusd" to "price",
    )

    fun read(text: String): Read {
        val table = table(text.removePrefix("\uFEFF")).filter { row -> row.any(String::isNotBlank) }
        val head = table.firstOrNull().orEmpty().map { COLUMNS[it.lowercase(Locale.ROOT).filter(Char::isLetter)] }
        if ("name" !in head) return Read(emptyList(), listOf("The first line must name the columns: code, name, barcode, price"))
        val items = LinkedHashMap<String, Item>()
        val owner = HashMap<String, String>()
        val problems = ArrayList<String>()
        table.drop(1).forEachIndexed { n, row ->
            fun cell(column: String) = head.indexOf(column).takeIf { it >= 0 }?.let { row.getOrNull(it)?.trim() }?.takeIf(String::isNotEmpty)
            val line = n + 2
            val name = cell("name")
            val id = cell("id") ?: cell("sku") ?: name
            val price = cell("price")
            when {
                name == null || id == null -> problems += "Line $line has no name and was left out"
                id in items -> problems += "Line $line: $id is there twice, the first one counts"
                else -> {
                    if (price != null && amount(price) == null) problems += "Line $line: \"$price\" is not a price"
                    // An item may have more than one barcode in its cell
                    val codes = cell("barcode").orEmpty().split(' ', '|', '/').filter(String::isNotEmpty).filter { c ->
                        val first = owner.putIfAbsent(Codes.key(c), name)
                        if (first != null && first != name) problems += "Line $line: barcode $c already belongs to $first"
                        first == null
                    }
                    items[id] = Item(id, name, price?.takeIf { amount(it) != null }, codes)
                }
            }
        }
        return Read(items.values.toList(), problems)
    }

    /** A newer list replaces names, prices and barcodes; what was scanned here stays, and so do items the list does not have. */
    fun merge(old: List<Item>, list: List<Item>): List<Item> {
        val known = old.associateBy(Item::id)
        val taken = list.flatMap { i -> i.codes.map { Codes.key(it) to i.id } }.toMap()
        fun kept(i: Item) = i.found.filter { taken[Codes.key(it)] == null }
        return list.map { i -> known[i.id]?.let { i.copy(found = kept(it)) } ?: i } +
            old.filter { o -> list.none { it.id == o.id } }.map { o -> o.copy(found = kept(o)) }
    }

    /** Items whose barcode was scanned here and was not in the list. */
    fun newlyCoded(items: List<Item>): List<Item> = items.filter { !it.byHand && it.codes.isEmpty() && it.found.isNotEmpty() }

    /** Their barcodes for "Import" on the ERP's product page. Without a name column that import can only fill in the barcode, never make a product. */
    fun newBarcodes(items: List<Item>): String =
        (listOf("code,barcode") + newlyCoded(items).map { quoted(it.id) + "," + quoted(it.found.first()) }).joinToString("\n", postfix = "\n")

    fun quoted(cell: String): String = if (cell.any { it in ",;\"\n\r" }) "\"" + cell.replace("\"", "\"\"") + "\"" else cell

    /** "12.50", "12,50", "1,234.50", "1 234" */
    fun amount(text: String): BigDecimal? {
        val t = text.filterNot { it.isWhitespace() || it == '\u00A0' }
        val last = t.lastIndexOfAny(charArrayOf('.', ','))
        val both = '.' in t && ',' in t
        val decimals = t.length - last - 1
        val cents = last >= 0 && (both || t.count { it == t[last] } == 1 && (t[last] == '.' || decimals != 3))
        val plain = if (cents) t.take(last).filter { it != '.' && it != ',' } + "." + t.drop(last + 1) else t.filter { it != '.' && it != ',' }
        return plain.toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }
    }

    /** Rows and cells of a CSV file; the separator is the one the first line uses most. */
    private fun table(text: String): List<List<String>> {
        val first = text.lineSequence().firstOrNull().orEmpty()
        val separator = charArrayOf(',', ';', '\t').maxBy { s -> first.count { it == s } }
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        fun endCell() { row += cell.toString(); cell.clear() }
        fun endRow() { endCell(); rows += row; row = ArrayList() }
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                quoted -> cell.append(c)
                c == separator -> endCell()
                c == '\n' -> endRow()
                c != '\r' -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }
}
