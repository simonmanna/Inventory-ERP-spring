package com.poscafe.pos.ui.screens.report

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.InventoryMovementEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.StockLevelEntity
import com.poscafe.pos.data.local.entity.StockLocationEntity
import com.poscafe.pos.data.local.entity.SyncStateEntity
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.StockRepository
import com.poscafe.pos.ui.theme.PosTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** The Easy Report over a real (in-memory) till database; set POS_SNAPSHOT_DIR to keep the PNGs. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xxhdpi")
class EasyReportScreenTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private lateinit var auth: AuthRepository
    private val zone: ZoneId = ZoneId.systemDefault()
    private val today: LocalDate = LocalDate.now(zone)
    private val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        config = DeviceConfig(context, context.getSharedPreferences("easy-report-test", Context.MODE_PRIVATE))
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        auth = AuthRepository(db.staffDao(), db.opQueueDao(), config)
    }

    @After
    fun tearDown() = db.close()

    private fun vm(vararg permissions: String): EasyReportViewModel {
        auth.signInApp(AuthRepository.LoggedIn("u1", "Sarah", permissions.toSet()))
        val stock = StockRepository(
            db.inventoryDao(), db.cashInventoryDao(), db.registerDao(), db.cashSessionDao(), db.settingsDao(),
            db.syncStateDao(), db.opQueueDao(), auth, config,
        )
        return EasyReportViewModel(
            PosReportSource(
                db.saleDao(), db.refundDao(), db.cashSessionDao(), db.menuDao(), db.productDao(), db.staffDao(),
                db.customerDao(), db.opQueueDao(), config,
            ),
            db.expenseDao(),
            LowStockSource(stock, db.menuDao(), db.productDao(), db.productVariantDao(), db.inventoryDao(), db.syncStateDao()),
            auth,
        ).also { it.settled() }
    }

    private fun EasyReportViewModel.settled() {
        val deadline = System.currentTimeMillis() + 20_000
        while (answer == null && !failed && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertFalse("the answer failed", failed)
    }

    private fun product(id: String, name: String, service: Boolean = false) = ProductEntity(
        id = id, code = null, sku = null, barcode = null, name = name, description = null, image = null, salesPrice = 5_000.0,
        costPrice = 3_000.0, categoryId = null, categoryName = null, uomName = null, taxId = null, taxRate = 0.0,
        taxInclusive = true, isActive = true, isService = service, updatedAt = 0,
    )

    private fun sale(id: String, minute: Int, name: String, qty: Int) = LocalSaleEntity(
        id = id, occurredAt = midnight + minute * 60_000L, actorUserId = "u1", cashSessionLocalId = "s1", tableId = null,
        orderType = "takeaway", provisionalNumber = "D1-$id", subtotal = qty * 5_000.0, taxAmount = 0.0, total = qty * 5_000.0,
        tendersJson = """[{"method":"cash","amount":${qty * 5_000.0}}]""",
        linesJson = """[{"productId":"p-$name","description":"$name","quantity":$qty,"unitPrice":5000}]""",
        syncStatus = "pushed", serverInvoiceId = null, finalInvoiceNumber = null, lastError = null,
    )

    private fun seed() = runBlocking {
        db.productDao().upsertAll(
            listOf(product("p-Milk", "Milk"), product("p-Soap", "Soap"), product("p-Bread", "Bread"), product("p-del", "Delivery", service = true)),
        )
        db.cashInventoryDao().upsertLocations(listOf(StockLocationEntity("w1", "WH", "Shop", "warehouse")))
        db.cashInventoryDao().upsertStockLevels(
            listOf(StockLevelEntity("q1", "p-Milk", null, "w1", 6.0, 0), StockLevelEntity("q2", "p-Soap", null, "w1", 50.0, 0)),
        )
        db.syncStateDao().put(SyncStateEntity(cursor = null, lastPullAt = midnight, lastPushAt = null))
        // Sold here since the last sync: 6 − 2 = 4 left, which is low.
        db.inventoryDao().insert(
            InventoryMovementEntity("m1", "", "p-Milk", "sale", -2.0, null, null, null, "a", actorUserId = "u1", occurredAt = midnight + 60_000),
        )
        db.saleDao().insert(sale("a", 1, "Milk", 2))
        db.saleDao().insert(sale("b", 2, "Soap", 5))
    }

    private fun show(vm: EasyReportViewModel) = compose.setContent { PosTheme { EasyReportScreen(onBack = {}, vm = vm) } }

    @Test
    fun `tapping a button answers it`() {
        seed()
        val vm = vm("pos:reports", "inventory:read")
        show(vm)
        compose.onNodeWithText("You sold UGX 35,000 today.").assertIsDisplayed()
        snapshot("easy-today")

        compose.onNodeWithText("Top products").performClick()
        vm.settled()
        compose.onNodeWithText("Soap is your best seller.").assertIsDisplayed()
        snapshot("easy-top")

        compose.onNodeWithText("Low stock").performClick()
        vm.settled()
        // Milk by its synced figure less the sales since, Bread without any; the service has no stock to run out of.
        compose.onNodeWithText("2 products are low or finished.").assertIsDisplayed()
        assertEquals(listOf("Bread" to "None left", "Milk" to "4 left"), vm.answer!!.rows.map { it.name to it.value })
        snapshot("easy-low")

        compose.onNodeWithText("Profit").performClick()
        vm.settled()
        compose.onNodeWithText("You made UGX 14,000 profit this month.").assertIsDisplayed()
        snapshot("easy-profit")
    }

    @Test
    fun `low stock needs the stock permission`() {
        assertEquals(EasyQuestion.entries - EasyQuestion.LowStock, vm("pos:reports").questions)
        assertEquals(EasyQuestion.entries.toList(), vm("admin").questions)
    }

    @Test
    fun `without a stock location nothing is called finished`() {
        runBlocking { db.productDao().upsertAll(listOf(product("p-Milk", "Milk"))) }
        val vm = vm("admin")
        vm.ask(EasyQuestion.LowStock)
        vm.settled()
        assertEquals("This device has no stock numbers yet.", vm.answer!!.headline)
    }

    private fun snapshot(name: String) {
        val dir = File(System.getenv("POS_SNAPSHOT_DIR") ?: "build/report-snapshots").apply { mkdirs() }
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
