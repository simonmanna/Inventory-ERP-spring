package com.poscafe.pos.printing

import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.SaleRepository
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct-from-device printing. Offline (away from the LAN server that
 * normally owns printing) the device drives the thermal printer itself over
 * TCP 9100, Bluetooth Classic SPP or USB ([PrinterTarget], [PrinterTransport]).
 * The cash drawer hangs off the receipt printer: a cash sale's receipt carries
 * the drawer kick, and a cash refund or a "no sale" pulses it on its own.
 *
 * Offline tickets print the provisional number and an explicit OFFLINE
 * marker; reprints after sync use the final invoice number.
 */
@Singleton
class ReceiptPrinter @Inject constructor(private val transport: PrinterTransport) {

    private val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

    suspend fun printReceipt(
        target: PrinterTarget,
        header: List<String>,
        sale: SaleRepository.CompletedSale,
        lines: List<CartEngine.CartLine>,
        tenders: List<SaleRepository.Tender>,
        cashierName: String,
        offline: Boolean,
        finalNumber: String? = null,
        footer: String = "Thank you!",
        reprint: Boolean = false,
        /** Open the cash drawer with this receipt (a sale with a cash leg; never on a reprint). */
        kickDrawer: Boolean = false,
    ) {
        val t = EscPos()
        t.init().alignCenter().doubleSize(true)
        header.firstOrNull()?.let { t.line(it) }
        t.doubleSize(false)
        header.drop(1).forEach { t.center(it) }
        t.alignLeft().rule()
        t.pair("Receipt", finalNumber ?: sale.provisionalNumber)
        if (reprint) t.center("*** REPRINT ***")
        if (offline && finalNumber == null) t.center("*** OFFLINE — number provisional ***")
        t.pair("Date", timeFmt.format(sale.occurredAt))
        t.pair("Cashier", cashierName)
        t.rule()
        val totals = sale.totals
        for (line in lines) {
            val lt = totals.lines[line.lineId] ?: continue
            t.item(fmtQty(line.quantity), line.name + (line.variantName?.let { " ($it)" } ?: ""), fmt(lt.net))
            line.modifiers.forEach { m -> t.line("    + ${m.name}") }
            line.accompaniments.forEach { a -> t.line("    + ${a.name}") }
        }
        t.rule()
        t.pair("Subtotal", fmt(totals.subtotal))
        if (totals.discountTotal > 0) t.pair("Discount", "-" + fmt(totals.discountTotal))
        // Android review: the service charge is its own line, so Subtotal + charge + Tax adds up to TOTAL.
        sale.serviceCharge?.let { t.pair(it.label, fmt(it.amount)) }
        t.pair("Tax", fmt(totals.taxTotal))
        t.bold(true).pair("TOTAL", fmt(totals.total)).bold(false)
        tenders.forEach { t.pair("  ${it.method}", fmt(it.amount)) }
        // Review M2: the tip is not part of the bill; it is printed under the payments that carried it.
        sale.tip?.let { t.pair("  tip (${it.method})", fmt(it.amount)) }
        val change = receiptChange(tenders, totals.total, sale.tip)
        if (change > 0.004) t.pair("  change", fmt(change))
        t.rule().alignCenter().line(footer)
        if (kickDrawer && !reprint) t.openDrawer()
        t.cut()

        transport.send(target, t.bytes())
    }

    /** Cash handed back: what was handed over, less the bill and the tip. */
    internal fun receiptChange(tenders: List<SaleRepository.Tender>, total: Double, tip: SaleRepository.Tip?): Double =
        if (tenders.none { it.method == "cash" }) 0.0 else tenders.fold(java.math.BigDecimal.ZERO) { a, t -> a.add(java.math.BigDecimal.valueOf(t.amount)) }
            .subtract(java.math.BigDecimal.valueOf(total)).subtract(java.math.BigDecimal.valueOf(tip?.amount ?: 0.0))
            .toDouble()

    /** Pulse the cash drawer on the receipt printer, nothing printed (a cash refund, a "no sale"). */
    suspend fun kickDrawer(target: PrinterTarget) = transport.send(target, drawerKickBytes())

    /** A short test page from the settings screen, so a cashier can check the chosen printer. */
    suspend fun printTest(target: PrinterTarget, header: List<String>) {
        val t = EscPos()
        t.init().alignCenter().bold(true).line("PRINTER TEST").bold(false)
        header.forEach { t.center(it) }
        t.center(target.label).center(timeFmt.format(Instant.now()))
        t.cut()
        transport.send(target, t.bytes())
    }

    suspend fun printKot(
        target: PrinterTarget,
        title: String,
        lines: List<CartEngine.CartLine>,
        note: String? = null,
    ) {
        val t = EscPos()
        t.init().alignCenter().doubleSize(true).line("KITCHEN").doubleSize(false)
        t.center(title).alignLeft().rule()
        for (line in lines) {
            t.doubleSize(true).line("${fmtQty(line.quantity)} x ${line.name}").doubleSize(false)
            line.variantName?.let { t.line("    $it") }
            line.modifiers.forEach { m -> t.line("    + ${m.name}") }
            line.accompaniments.forEach { a -> t.line("    + ${a.name}") }
            line.note?.let { t.line("    NOTE: $it") }
        }
        note?.let { t.rule().line(it) }
        t.cut()
        transport.send(target, t.bytes())
    }

    /** ADR-S096 relay: raw ESC/POS bytes rendered by the server, to a network printer. Throws on any socket error. */
    suspend fun sendRaw(host: String, port: Int, payload: ByteArray) = transport.send(PrinterTarget.Tcp(host, port), payload)

    private fun fmt(v: Double): String = "%,.0f".format(v)
    private fun fmtQty(q: Double): String = if (q % 1.0 == 0.0) q.toInt().toString() else q.toString()

    companion object {
        /** `ESC @` then `ESC p 0 25 250`: pin 2, 50 ms on, 500 ms off. */
        fun drawerKickBytes(): ByteArray = EscPos().init().openDrawer().bytes()

        /** A sale opens the drawer when cash changed hands (a cash leg). */
        fun paysCash(tenders: List<SaleRepository.Tender>): Boolean = tenders.any { it.method == "cash" && it.amount > 0 }

        /**
         * A refund opens the drawer when money goes back and the sale took cash: the server returns a refund through
         * the sale's own payments, pro rata, so a sale with a cash leg pays part of it out of the drawer.
         */
        fun refundPaysCash(saleHadCash: Boolean, refundAmount: Double): Boolean = saleHadCash && refundAmount > 0.0
    }
}

/** Hilt: the device transports behind [PrinterTransport]. */
@dagger.Module
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
abstract class PrintingModule {
    @dagger.Binds
    abstract fun transport(impl: AndroidPrinterTransport): PrinterTransport
}
