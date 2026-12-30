package com.inventoryerp.itemcheck

import com.inventoryerp.itemcheck.core.Box
import com.inventoryerp.itemcheck.core.Code
import com.inventoryerp.itemcheck.core.Codes
import com.inventoryerp.itemcheck.core.Gate
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.ItemList
import com.inventoryerp.itemcheck.core.Picture
import com.inventoryerp.itemcheck.core.Print
import com.inventoryerp.itemcheck.core.Sizes
import com.inventoryerp.itemcheck.core.Square
import com.inventoryerp.itemcheck.core.WordIndex
import com.inventoryerp.itemcheck.core.Words
import com.inventoryerp.itemcheck.data.Shot
import com.inventoryerp.itemcheck.till.Keys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    // ---- words on a label

    @Test
    fun wordsInOneSpelling() {
        assertEquals(setOf("CHATEAU", "SAINT", "EMILION", "2019"), Words.of("Château Saint-Émilion 2019"))
        // A misread digit inside a word; single letters and the digits under a barcode say nothing
        assertEquals(setOf("JOHNNIE", "WALKER"), Words.of("J0HNNIE Walker & a 5000267014203"))
        assertEquals(setOf("750ML", "40"), Words.of("750ML 40% v"))
    }

    @Test
    fun aWordIsFoundWithOneLetterWrong() {
        val index = WordIndex(listOf("JAMESON", "AMARULA", "GIN", "WATER"))
        assertEquals("JAMESON", index.find("JAMESON"))
        assertEquals("JAMESON", index.find("JAMFSON"))
        assertEquals("JAMESON", index.find("JAMESN"))
        assertEquals("JAMESON", index.find("JAMMESON"))
        assertNull(index.find("JAMFSN"))
        // Short words must be right
        assertNull(index.find("GIM"))
        assertEquals("GIN", index.find("GIN"))
    }

    @Test
    fun theWordsOfAStickerDoNotCount() {
        val bars = Box(400, 800, 700, 900)
        val prints = listOf(
            Print("Drinking Water 500 ml", Box(400, 740, 700, 780)),
            Print("0.50 USD", Box(420, 920, 600, 960)),
            Print("JAMESON", Box(100, 200, 900, 400)),
        )
        assertEquals(setOf("JAMESON"), Shot.outside(prints, listOf(Code("6001234567890", bars))))
        assertTrue("WATER" in Shot.outside(prints, emptyList()))
        // The same label turned on its side
        fun turned(b: Box) = Box(b.top, b.left, b.bottom, b.right)
        assertEquals(setOf("JAMESON"), Shot.outside(prints.map { it.copy(box = turned(it.box)) }, listOf(Code("6001234567890", turned(bars)))))
    }

    // ---- sizes

    @Test
    fun sizes() {
        assertEquals(setOf(750), Sizes.of("Gin 750 ml"))
        assertEquals(setOf(750), Sizes.of("75cl"))
        assertEquals(setOf(750), Sizes.of("0,75 L"))
        assertEquals(setOf(1000), Sizes.of("1 Litre"))
        assertEquals(setOf(5000), Sizes.of("4th Street 5lt white"))
        assertEquals(setOf(330), Sizes.of("Can 330ML"))
        assertEquals(setOf(500), Sizes.of("500 g"))
        assertEquals(emptySet<Int>(), Sizes.of("12 Years, 40% vol, 1820"))
        assertEquals(emptySet<Int>(), Sizes.of("12 Glenlivet"))
    }

    @Test
    fun twoSizesAreOneFamily() {
        assertEquals("amarula cream", Sizes.family("Amarula Cream 375 ml"))
        assertEquals(Sizes.family("Amarula Cream 375 ml"), Sizes.family("Amarula Cream 1L"))
        assertFalse(Sizes.family("Johnnie Walker Red 750 ml") == Sizes.family("Johnnie Walker Black 750 ml"))
    }

    // ---- the item list

    @Test
    fun readsAList() {
        val read = ItemList.read("\uFEFFCode;Name;Barcode;Price USD\nWH-1;\"Red \"\"Label\"\"; 750 ml\";5000267014203;24,50\n\nWA-1;Water 500 ml;;0.5\n")
        assertEquals(emptyList<String>(), read.problems)
        assertEquals(listOf("Red \"Label\"; 750 ml", "Water 500 ml"), read.items.map(Item::name))
        assertEquals(listOf("5000267014203"), read.items[0].codes)
        assertEquals("24,50", read.items[0].price)
        assertEquals(emptyList<String>(), read.items[1].codes)
    }

    @Test
    fun saysWhatIsWrongInAList() {
        assertEquals(listOf("The first line must name the columns: code, name, barcode, price"), ItemList.read("a,b\n1,2\n").problems)
        val read = ItemList.read("code,name,barcode,price\n1,Gin,600,x\n1,Rum,601,2\n2,Beer,600,1\n3,,602,1\n")
        assertEquals(listOf("Gin", "Beer"), read.items.map(Item::name))
        assertEquals(emptyList<String>(), read.items[1].codes)
        assertEquals(
            listOf("Line 2: \"x\" is not a price", "Line 3: 1 is there twice, the first one counts", "Line 4: barcode 600 already belongs to Gin", "Line 5 has no name and was left out"),
            read.problems,
        )
    }

    @Test
    fun amounts() {
        for ((text, amount) in mapOf("12.50" to "12.50", "12,50" to "12.50", "1,234.50" to "1234.50", "1.234,50" to "1234.50", "1,234" to "1234", "1 234" to "1234", "10300" to "10300"))
            assertEquals(text, amount.toBigDecimal(), ItemList.amount(text))
        assertNull(ItemList.amount("free"))
        assertNull(ItemList.amount("-3"))
        assertNull(ItemList.amount(""))
    }

    @Test
    fun aNewListKeepsWhatWasScannedHere() {
        val old = listOf(Item("1", "Gin", found = listOf("600")), Item("2", "Rum", found = listOf("601")), Item("NEW-1", "Beer", found = listOf("602")))
        val merged = ItemList.merge(old, listOf(Item("1", "Gin 750 ml", "9"), Item("2", "Rum"), Item("3", "Wine", codes = listOf("0601"))))
        assertEquals(listOf("Gin 750 ml", "Rum", "Wine", "Beer"), merged.map(Item::name))
        assertEquals(listOf("600"), merged[0].found)
        // The list says that 601 belongs to the wine, so it no longer belongs to the rum
        assertEquals(emptyList<String>(), merged[1].found)
        assertEquals(listOf("602"), merged[3].found)
    }

    @Test
    fun onlyBarcodesTheListDidNotHaveGoBack() {
        val items = listOf(Item("1", "Gin, dry", found = listOf("600")), Item("2", "Rum", codes = listOf("601"), found = listOf("699")), Item("3", "Beer"), Item("NEW-1", "Made here", found = listOf("700")))
        // No name: the import could otherwise make a product or change its name
        assertEquals("code,barcode\n1,600\n", ItemList.newBarcodes(items))
    }

    @Test
    fun anAmericanBarcodeIsTheSameWithAZeroInFront() {
        assertEquals(Codes.key("080432400432"), Codes.key("0080432400432"))
        assertTrue(Item("1", "Whisky", codes = listOf("0080432400432")).has("080432400432"))
        assertFalse(Codes.key("ABC-01") == Codes.key("ABC-1"))
    }

    // ---- one scan for one showing

    private fun code(value: String, x: Int = 500) = Code(value, Box(x - 100, 400, x + 100, 500))

    @Test
    fun aLabelCountsOnceUntilItWasAway() {
        val gate = Gate(awayMs = 1000)
        assertEquals("1", gate.shown("1", 0))
        assertNull(gate.shown("1", 500))
        assertNull(gate.shown("1", 1400))
        assertEquals("1", gate.shown("1", 2500))
        assertEquals("2", gate.shown("2", 2600))
    }

    /** A label held still for two pictures, the second one at [at]. */
    private fun Gate.shown(value: String, at: Long): String? = pass(listOf(code(value)), 1000, 1000, at - 40) ?: pass(listOf(code(value)), 1000, 1000, at)

    @Test
    fun aLabelIsReadOnceItIsHeldStill() {
        val gate = Gate()
        // It comes in from the side
        assertNull(gate.pass(listOf(code("1", 100)), 1000, 1000, 0))
        assertNull(gate.pass(listOf(code("1", 250)), 1000, 1000, 60))
        assertNull(gate.pass(listOf(code("1", 400)), 1000, 1000, 120))
        assertEquals("1", gate.pass(listOf(code("1", 410)), 1000, 1000, 180))
        // A hand that never rests is not kept waiting for ever
        for (t in 0L..6L) assertNull(gate.pass(listOf(code("2", 100 + 50 * t.toInt())), 1000, 1000, 1000 + 80 * t))
        assertEquals("2", gate.pass(listOf(code("2", 500)), 1000, 1000, 1560))
        // Nor is a slow phone that gives a picture every 0.7 seconds
        assertNull(gate.pass(listOf(code("3", 300)), 1000, 1000, 2000))
        assertEquals("3", gate.pass(listOf(code("3", 500)), 1000, 1000, 2700))
        // A label that was gone in between starts anew
        assertNull(gate.pass(listOf(code("4", 500)), 1000, 1000, 5000))
        assertNull(gate.pass(listOf(code("4", 500)), 1000, 1000, 6300))
        assertEquals("4", gate.pass(listOf(code("4", 500)), 1000, 1000, 6360))
    }

    @Test
    fun theLabelInTheMiddleIsMeant() {
        val gate = Gate()
        val three = listOf(code("1", 100), code("2", 520), code("3", 900))
        assertEquals(listOf(null, "2"), listOf(0L, 50L).map { gate.pass(three, 1000, 1000, it) })
    }

    @Test
    fun aClosedGateLetsNothingThroughAndForgetsNothing() {
        val gate = Gate(awayMs = 1000)
        assertEquals("1", gate.shown("1", 0))
        for (t in 100L..5000L step 500) assertNull(gate.pass(listOf(code("1")), 1000, 1000, t, open = false))
        // Still the same label when the gate opens again
        assertNull(gate.pass(listOf(code("1")), 1000, 1000, 5300))
        assertNull(gate.pass(listOf(code("2")), 1000, 1000, 5400, open = false))
        assertEquals("2", gate.shown("2", 5500))
    }

    // ---- a photo made small

    private val zero = floatArrayOf(0f, 0f, 0f)
    private val one = floatArrayOf(1f, 1f, 1f)

    @Test
    fun shrinkingAverages() {
        // Fine black and white stripes become an even grey, not black or white
        val stripes = Picture(64, 64, IntArray(64 * 64) { if (it % 2 == 0) 0xFFFFFF else 0 })
        for (v in stripes.input(Square(0, 0, 64), 8, zero, one)) assertEquals(0.5f, v, 0.02f)
    }

    @Test
    fun coloursAndPlacesStayWhereTheyAre() {
        // Left half red, right half blue
        val p = Picture(40, 20, IntArray(40 * 20) { if (it % 40 < 20) 0xFF0000 else 0x0000FF })
        val v = p.input(Square(0, -10, 40), 4, zero, one)
        fun at(c: Int, y: Int, x: Int) = v[(c * 4 + y) * 4 + x]
        assertEquals(1f, at(0, 1, 0), 0.01f)
        assertEquals(0f, at(2, 1, 0), 0.01f)
        assertEquals(0f, at(0, 2, 3), 0.01f)
        assertEquals(1f, at(2, 2, 3), 0.01f)
        // Above and below the picture there is nothing
        assertArrayEquals(FloatArray(4), FloatArray(4) { at(0, 0, it) }, 0f)
        assertArrayEquals(FloatArray(4), FloatArray(4) { at(0, 3, it) }, 0f)
    }

    @Test
    fun theMiddle() {
        val p = Picture(300, 400, IntArray(300 * 400))
        assertEquals(Square(0, 50, 300), p.middle(1f))
        assertEquals(Square(75, 125, 150), p.middle(0.5f))
        assertEquals(Square(-50, 0, 400), p.whole())
        assertEquals(Square(0, -50, 400), Picture(400, 300, IntArray(400 * 300)).whole())
    }

    // ---- the phone as a keyboard

    @Test
    fun keysOfABarcode() {
        assertEquals(0 to 0x1E, Keys.of('1'))
        assertEquals(0 to 0x26, Keys.of('9'))
        assertEquals(0 to 0x27, Keys.of('0'))
        assertEquals(2 to 0x04, Keys.of('A'))
        assertEquals(0 to 0x1D, Keys.of('z'))
        assertNull(Keys.of('é'))
        assertArrayEquals(byteArrayOf(2, 0, 4, 0, 0, 0, 0, 0), Keys.down(2, 4))
    }
}
