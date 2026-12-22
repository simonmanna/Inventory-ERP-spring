package com.poscafe.pos.ui.screens.report

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.ExpenseEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * The Summary's view model against a real (in-memory) till database: what it reads, what it leaves out, and what it
 * does when the records cannot be read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SummaryViewModelTest {

    private lateinit var db: PosDatabase
    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.now(zone)
    private fun at(d: LocalDate, minute: Int) = d.atStartOfDay(zone).plusMinutes(minute.toLong()).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun vm() = SummaryViewModel(
        PosReportSource(
            db.saleDao(), db.refundDao(), db.cashSessionDao(), db.menuDao(), db.productDao(), db.staffDao(),
            db.customerDao(), db.opQueueDao(),
        ),
        db.expenseDao(),
    )

    /** Lets the load finish: Room answers on its own thread, the sums run on another, the result lands on main. */
    private fun SummaryViewModel.settled(): SummaryViewModel {
        val deadline = System.currentTimeMillis() + 20_000
        while (loading && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertFalse("the summary is still loading", loading)
        return this
    }

    private fun sale(id: String, d: LocalDate, minute: Int, total: Double, tax: Double) = LocalSaleEntity(
        id = id, occurredAt = at(d, minute), actorUserId = "u1", cashSessionLocalId = "s1", tableId = null,
        orderType = "takeaway", provisionalNumber = "D1-$id", subtotal = total, taxAmount = tax, total = total,
        tendersJson = """[{"method":"cash","amount":$total}]""",
        linesJson = """[{"productId":"p-rice","description":"Rice 25 kg","quantity":1,"unitPrice":$total}]""",
        syncStatus = "pushed", serverInvoiceId = "inv-$id", finalInvoiceNumber = "S-$id", lastError = null,
    )

    private fun void(id: String, saleId: String, amount: Double, minute: Int) =
        LocalRefundEntity(id, saleId, "inv-$saleId", "void", "Wrong item", amount, "m1", "s1", at(today, minute), "pushed", null)

    private fun expense(id: String, amount: Double, minute: Int, status: String = "pushed") =
        ExpenseEntity(id, "Transport", null, amount, "cash", null, "s1", "u1", at(today, minute), at(today, minute), syncStatus = status)

    @Test
    fun `reads today's sales and expenses, nets the void and leaves the discarded expense out`() {
        runBlocking {
            db.saleDao().insert(sale("a", today, 1, 135_000.0, 20_593.0))
            db.saleDao().insert(sale("b", today, 2, 270_000.0, 41_186.0))
            db.refundDao().insert(void("v", "a", 135_000.0, 3))
            db.expenseDao().insert(expense("kept", 45_000.0, 4))
            db.expenseDao().insert(expense("discarded", 99_000.0, 5, status = "discarded"))
        }
        val vm = vm().settled()
        val now = vm.now!!
        assertFalse(vm.failed)
        assertEquals(405_000.0, now.sales, 0.001)
        assertEquals(135_000.0, now.refunds, 0.001)
        assertEquals(270_000.0, now.netSales, 0.001)
        assertEquals(41_186.0, now.netTax, 0.001)
        assertEquals(45_000.0, now.expenses.total, 0.001)
        assertEquals(1, now.expenses.count)
        assertEquals(listOf("u1"), vm.options.cashiers.map { it.id })
        assertEquals(listOf("cash"), vm.options.methods.map { it.id })
    }

    @Test
    fun `a refund today of a sale from months ago still gives back its tax`() {
        runBlocking {
            db.saleDao().insert(sale("old", today.minusDays(120), 600, 135_000.0, 20_593.0))
            db.refundDao().insert(void("v", "old", 135_000.0, 3))
        }
        val now = vm().settled().now!!
        assertEquals(0.0, now.sales, 0.001)
        assertEquals(-135_000.0, now.netSales, 0.001)
        assertEquals(-20_593.0, now.netTax, 0.001)
        assertEquals(-(135_000.0 - 20_593.0), now.afterExpenses, 0.001)
    }

    @Test
    fun `records that cannot be read offer a retry instead of crashing`() {
        db.close()
        val vm = vm().settled()
        assertTrue(vm.failed)
        assertNull(vm.now)
        assertNull(vm.before)
    }
}
