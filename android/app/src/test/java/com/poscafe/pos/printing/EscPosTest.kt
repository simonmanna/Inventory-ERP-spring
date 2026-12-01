package com.poscafe.pos.printing

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.SaleRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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

    @Test
    fun `cash decides the drawer`() {
        assertTrue(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 500.0), SaleRepository.Tender("cash", 500.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("card", 1000.0))))
        assertFalse(ReceiptPrinter.paysCash(listOf(SaleRepository.Tender("cash", 0.0))))
        assertTrue(ReceiptPrinter.refundPaysCash(saleHadCash = true, refundAmount = 10.0))
        assertFalse(ReceiptPrinter.refundPaysCash(saleHadCash = true, refundAmount = 0.0))
        assertFalse(ReceiptPrinter.refundPaysCash(saleHadCash = false, refundAmount = 10.0))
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
