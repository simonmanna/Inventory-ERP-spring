package com.poscafe.pos.printing

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.ReceiptEquivalent
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TillCurrencyEngine.ChangeLeg
import com.poscafe.pos.data.repo.TillPayment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.Instant

/** ESC/POS command bytes, and where the drawer kick goes. */
class EscPosTest {

    private val kick = byteArrayOf(0x1B, 0x70, 0x00, 0x19, 0xFA.toByte())
    private val cut = byteArrayOf(0x1D, 0x56, 0x00)

    @Test
    fun `drawer kick is ESC p 0 25 250`() {
        assertArrayEquals(kick, EscPos().openDrawer().bytes())
        assertArrayEquals("init, then the kick", byteArrayOf(0x1B, 0x40) + kick, ReceiptPrinter.drawerKickBytes())
    }

    @Test
    fun `cut feeds four lines then GS V 0`() {
        assertArrayEquals("\n\n\n\n".toByteArray() + cut, EscPos().cut().bytes())
    }

    @Test
    fun `init, bold and alignment`() {
        assertArrayEquals(byteArrayOf(0x1B, 0x40), EscPos().init().bytes())
        assertArrayEquals(byteArrayOf(0x1B, 0x45, 1, 0x1B, 0x45, 0), EscPos().bold(true).bold(false).bytes())
        assertArrayEquals(byteArrayOf(0x1B, 0x61, 1), EscPos().alignCenter().bytes())
    }

    @Test
    fun `text is folded to printable ASCII`() {
        assertEquals("Caf? x\n", String(EscPos().line("Café x").bytes(), Charsets.US_ASCII))
    }

    private class Captured : PrinterTransport {
        val sent = mutableListOf<Pair<PrinterTarget, ByteArray>>()
        override suspend fun send(target: PrinterTarget, payload: ByteArray) {
            sent += target to payload
        }
    }

    private fun receipt(printer: ReceiptPrinter, kickDrawer: Boolean, reprint: Boolean = false) = runBlocking {
        val line = CartEngine.CartLine(lineId = "l1", name = "Soda", quantity = 2.0, baseUnitPrice = 1000.0)
        printer.printReceipt(
            target = PrinterTarget.Tcp("10.0.0.9"),
            header = listOf("SHOP"),
            sale = SaleRepository.CompletedSale("s1", "D1-000001", CartEngine.totals(listOf(line), scale = 2), Instant.EPOCH),
            lines = listOf(line),
            tenders = listOf(SaleRepository.Tender("cash", 2000.0)),
            cashierName = "Ann",
            offline = false,
            reprint = reprint,
            kickDrawer = kickDrawer,
        )
    }

    private fun ByteArray.indexOf(needle: ByteArray): Int =
        (0..size - needle.size).firstOrNull { i -> needle.indices.all { this[i + it] == needle[it] } } ?: -1

    @Test
    fun `a cash sale's receipt kicks the drawer before the cut`() {
        val t = Captured()
        receipt(ReceiptPrinter(t), kickDrawer = true)
        val bytes = t.sent.single().second
        val k = bytes.indexOf(kick)
        assertTrue("kick present", k >= 0)
        assertTrue("kick before the cut", k < bytes.indexOf(cut))
        assertEquals(PrinterTarget.Tcp("10.0.0.9"), t.sent.single().first)
    }

    @Test
    fun `no kick without cash, and never on a reprint`() {
        val t = Captured()
        receipt(ReceiptPrinter(t), kickDrawer = false)
        receipt(ReceiptPrinter(t), kickDrawer = true, reprint = true)
        t.sent.forEach { assertEquals(-1, it.second.indexOf(kick)) }
    }

    @Test
    fun `kickDrawer alone sends only the pulse`() = runBlocking {
        val t = Captured()
        ReceiptPrinter(t).kickDrawer(PrinterTarget.Bluetooth("00:11:22:33:44:55"))
        assertArrayEquals(byteArrayOf(0x1B, 0x40) + kick, t.sent.single().second)
    }

    /** The money part of a receipt: each line as "left|right", from the total down. */
    private fun money(
        price: Double,
        rounding: Double,
        tenders: List<SaleRepository.Tender>,
        change: List<ChangeLeg> = emptyList(),
        tip: SaleRepository.Tip? = null,
        equivalent: ReceiptEquivalent? = null,
    ): List<String> {
        val t = Captured()
        val line = CartEngine.CartLine(lineId = "l1", name = "Soda", quantity = 1.0, baseUnitPrice = price)
        val totals = CartEngine.totals(listOf(line), scale = 0).let { it.copy(total = it.total + rounding) }
        runBlocking {
            ReceiptPrinter(t).printReceipt(
                target = PrinterTarget.Tcp("10.0.0.9"), header = listOf("SHOP"), lines = listOf(line), tenders = tenders, cashierName = "Ann",
                sale = SaleRepository.CompletedSale("s1", "D1-000001", totals, Instant.EPOCH, tip = tip, rounding = rounding, changeLegs = change, equivalent = equivalent),
                offline = false,
            )
        }
        val lines = String(t.sent.single().second, Charsets.US_ASCII).replace(Regex("\u001BE."), "").split("\n")
        val from = lines.indexOfFirst { it.startsWith("Tax") }
        return lines.subList(from + 1, lines.indexOfLast { it.startsWith("---") })
            .map { it.trimEnd().replace(Regex("(\\S) {2,}(\\S)"), "$1|$2") }
    }

    @Test
    fun `the total is repeated in the second currency the server sent, and only then`() {
        val paid = listOf(SaleRepository.Tender("cash", 100000.0))
        fun paper(valueJson: String?, price: Double = 100000.0) = money(price, 0.0, paid, equivalent = ReceiptEquivalent.parse(valueJson))
        val usd = """{"currency":"USD","rate":4500,"decimals":2}"""
        assertEquals(listOf("TOTAL|100,000", "In USD (at 4,500)|USD 22.22"), paper(usd).take(2))
        assertEquals("In USD (at 4,000.5)|USD 1,249.84", paper("""{"currency":"USD","rate":4000.5,"decimals":2}""", 5000000.0)[1])
        for (none in listOf(null, "null", "{}", """{"currency":"USD","rate":0}""", "no json")) {
            assertTrue("$none", paper(none).none { "USD" in it })
        }
        assertTrue("less than a cent", paper(usd, 10.0).none { "USD" in it })
    }

    private fun dollars(amount: String, value: Double, rate: String) =
        SaleRepository.Tender("cash", value, null, null, "USD", BigDecimal(amount), "buy", BigDecimal(rate))

    @Test
    fun `a receipt says what was paid in dollars, at which rate, and what went back`() {
        val back = listOf(
            ChangeLeg("USD", BigDecimal("1"), BigDecimal("3950"), "sell", BigDecimal("3950")),
            ChangeLeg("UGX", BigDecimal("100"), BigDecimal("100")),
        )
        assertEquals(
            listOf("TOTAL|35,000", "  USD 10 @ 3,900|39,000", "  rounding|50", "  change|4,050", "    USD 1 @ 3,950", "    UGX 100"),
            money(35_000.0, 0.0, listOf(dollars("10", 39_000.0, "3900")), back),
        )
    }

    @Test
    fun `a reprint from what the phone kept says the same`() {
        val paid = TillPayment.tendersOf(
            """[{"method":"cash","amount":35000,"tenderCurrency":"USD","tenderAmount":10,"rateId":"buy","rate":3900}]""",
        ).map { it.tender(0) }
        val back = TillPayment.changeOf(
            """[{"currency":"USD","amount":1,"rateId":"sell","value":3950,"rate":3950},{"currency":"UGX","amount":100,"value":100}]""",
        )
        assertEquals(
            listOf("TOTAL|35,000", "  USD 10 @ 3,900|39,000", "  rounding|50", "  change|4,050", "    USD 1 @ 3,950", "    UGX 100"),
            money(35_000.0, 0.0, paid, back),
        )
        val both = TillPayment.tendersOf(
            """[{"method":"cash","amount":37550,"tenderCurrency":"USD","tenderAmount":10,"rateId":"buy","rate":3755},""" +
                """{"method":"cash","amount":83300,"tenderAmount":100000}]""",
        ).map { it.tender(0) }
        assertEquals(
            listOf("Rounding|-25", "TOTAL|120,850", "  USD 10 @ 3,755|37,550", "  cash|100,000", "  change|16,700"),
            money(120_875.0, -25.0, both, TillPayment.changeOf("""[{"currency":"UGX","amount":16700,"value":16700}]""")),
        )
    }

    @Test
    fun `cash in whole steps has its own line, so the receipt adds up`() {
        val own = SaleRepository.Tender("cash", 50_000.0)
        assertEquals(listOf("Rounding|15", "TOTAL|39,300", "  cash|50,000", "  change|10,700"), money(39_285.0, 15.0, listOf(own)))
        val tip = SaleRepository.Tip(2_000.0, "cash")
        assertEquals("a tip is not change", listOf("TOTAL|35,000", "  cash|40,000", "  tip (cash)|2,000", "  change|3,000"),
            money(35_000.0, 0.0, listOf(SaleRepository.Tender("cash", 40_000.0)), tip = tip))
        val both = listOf(dollars("10", 37_550.0, "3755"), SaleRepository.Tender("cash", 100_000.0))
        assertEquals(
            listOf("Rounding|-25", "TOTAL|120,850", "  USD 10 @ 3,755|37,550", "  cash|100,000", "  change|16,700"),
            money(120_875.0, -25.0, both, listOf(ChangeLeg("UGX", BigDecimal("16700"), BigDecimal("16700")))),
        )
    }

    @Test
    fun `cash decides the drawer`() {
        assertTrue(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 500.0), SaleRepository.Tender("cash", 500.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 1000.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("cash", 0.0))))
    }

    @Test
    fun `network printer text parses host and optional port`() {
        assertEquals(PrinterTarget.Tcp("192.168.1.50", 9100), PrinterTarget.parseTcp(" 192.168.1.50 "))
        assertEquals(PrinterTarget.Tcp("printer.local", 9101), PrinterTarget.parseTcp("printer.local:9101"))
        assertNull(PrinterTarget.parseTcp(""))
        assertNull(PrinterTarget.parseTcp("10.0.0.1:99999"))
        assertEquals("IPv6 without port", PrinterTarget.Tcp("fe80::1"), PrinterTarget.parseTcp("fe80::1"))
    }
}
