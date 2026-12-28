package com.poscafe.pos

import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.MenuItemEntity
import com.poscafe.pos.data.local.entity.PosTableEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.BarcodeLookup
import com.poscafe.pos.data.repo.BlindClose
import com.poscafe.pos.data.repo.CashSessionRepository
import com.poscafe.pos.data.repo.CatalogRepository
import com.poscafe.pos.data.repo.CustomerRepository
import com.poscafe.pos.data.repo.KitchenVoidRepository
import com.poscafe.pos.data.repo.MasterDataSync
import com.poscafe.pos.data.repo.ProductRepository
import com.poscafe.pos.data.repo.SaleRepository
import com.poscafe.pos.data.repo.TabRepository
import com.poscafe.pos.printing.ReceiptPrinter
import com.poscafe.pos.ui.screens.TerminalViewModel
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * "Fire" on a table's order. A line counts as sent to the kitchen only when it is on a printed ticket: a bill whose lines
 * all are is paid with `kitchenFired`, and the server then sends no ticket to the kitchen screen either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class KitchenFireTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var till: TerminalViewModel
    private var tickets = 0
    private var printerOff = false

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("kitchen-fire-test", Context.MODE_PRIVATE))
        val auth = AuthRepository(db.staffDao(), db.opQueueDao(), config)
        val sync = MasterDataSync(db.opQueueDao(), config, auth)
        till = TerminalViewModel(
            db.menuDao(), db.tableDao(), db.registerDao(), db.settingsDao(), db.productDao(), db.productCategoryDao(),
            db.productPackagingDao(), db.productVariantDao(),
            KitchenVoidRepository(db.opQueueDao(), db.cashSessionDao(), db.inventoryDao(), config),
            db.holdDao(), db.customerDao(), CustomerRepository(db.customerDao(), db.opQueueDao(), config), db.staffDao(),
            db.opQueueDao(), auth,
            SaleRepository(
                db.saleDao(), db.opQueueDao(), db.inventoryDao(), config, db, db.settingsDao(), db.menuDao(),
                db.cashSessionDao(),
            ),
            TabRepository(db.tabDao()),
            CashSessionRepository(
                db.cashSessionDao(), db.saleDao(), db.refundDao(), db.opQueueDao(), db.registerDao(),
                db.cashInventoryDao(), db.tabDao(), config, db.settingsDao(), db,
            ),
            ReceiptPrinter { _, _ -> if (printerOff) throw IOException("printer is off") else tickets++ },
            BarcodeLookup(db.productDao(), db.productVariantDao(), db.productPackagingDao(), db.productUomDao()),
            ProductRepository(db.productDao(), db.productCategoryDao(), sync),
            CatalogRepository(db.menuDao(), db.tableDao(), sync),
            config, db.cashInventoryDao(), BlindClose(db.settingsDao(), db.cashSessionDao(), auth),
        )
        till.selectTable(PosTableEntity("t4", "4", "Table 4", "occupied", 1))
        reach("the table is open") { !till.needsTable.value }
        till.onItemTap(MenuItemEntity("m1", null, "Chips", null, null, 8000.0, null, null, true, 1))
        reach("the dish is on the order") { till.cart.size == 1 }
    }

    @After
    fun tearDown() {
        till.viewModelScope.cancel()
        db.close()
    }

    private fun reach(what: String, done: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(20)
        }
        throw AssertionError("not reached: $what (${till.error})")
    }

    @Test
    fun withoutAPrinterNothingIsSentAndTheTillSaysSo() {
        till.fireKitchen()
        reach("the till says why") { till.error?.startsWith("No printer is set up on this device") == true }
        assertTrue("the kitchen screen still has to get it", till.hasUnfiredLines)
    }

    @Test
    fun aPrintedRoundIsSentOnce() {
        config.printerHost = "10.0.0.9"
        till.fireKitchen()
        reach("the round is sent") { !till.hasUnfiredLines }
        till.fireKitchen()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, tickets)
    }

    @Test
    fun aRoundThePrinterRefusedStaysUnsent() {
        config.printerHost = "10.0.0.9"
        printerOff = true
        till.fireKitchen()
        reach("the till says why") { till.error?.startsWith("KOT print failed: printer is off") == true }
        assertTrue(till.hasUnfiredLines)
    }
}
