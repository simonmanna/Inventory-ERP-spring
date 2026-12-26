package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.SettingEntity
import com.poscafe.pos.data.repo.CartEngine
import com.poscafe.pos.data.repo.ReceiptEquivalent
import com.poscafe.pos.data.repo.SaleRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A sale keeps the second currency of its receipt: a reprint says what the first receipt said, whatever the rate is by then. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ReceiptEquivalentSaleTest {

    private lateinit var db: PosDatabase
    private lateinit var sales: SaleRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        val config = DeviceConfig(context, context.getSharedPreferences("equivalent-test", Context.MODE_PRIVATE))
        config.currencyCode = "SSP"
        config.currencyDecimals = 0
        sales = SaleRepository(db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(), db.cashSessionDao())
    }

    @After
    fun tearDown() = db.close()

    private suspend fun sent(valueJson: String) = db.settingsDao().upsertAll(listOf(SettingEntity(ReceiptEquivalent.KEY, valueJson)))
    private suspend fun sell(): SaleRepository.CompletedSale = sales.checkout(
        "cashier", listOf(CartEngine.CartLine("l1", productId = "p1", name = "Bottle", quantity = 1.0, baseUnitPrice = 90_000.0)),
        listOf(SaleRepository.Tender("card", 90_000.0)), null,
    )
    private suspend fun kept(sale: SaleRepository.CompletedSale) = ReceiptEquivalent.parse(db.saleDao().byId(sale.localId)!!.secondCurrencyJson)

    @Test
    fun `each sale keeps the rate it was sold at`() = runBlocking {
        val before = sell()
        assertNull("nothing was sent yet", before.equivalent)

        sent("""{"currency":"USD","rate":4500,"decimals":2}""")
        val first = sell()
        assertEquals("USD 20.00", first.equivalent!!.text(first.totals.total))
        sent("""{"currency":"USD","rate":5000,"decimals":2}""")
        val second = sell()
        assertEquals("In USD (at 5,000)", second.equivalent!!.label)
        assertEquals("USD 18.00", second.equivalent!!.text(second.totals.total))
        assertEquals("the reprint", first.equivalent, kept(first))

        sent("{}")
        assertNull("switched off", sell().equivalent)
        assertNull(kept(before))
        assertFalse("the server works it out itself", db.opQueueDao().queuedInOrder().any { "USD" in it.payloadJson })
    }
}
