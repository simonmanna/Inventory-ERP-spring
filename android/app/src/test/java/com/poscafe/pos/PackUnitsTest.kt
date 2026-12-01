package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductPackagingEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import com.poscafe.pos.data.repo.BarcodeLookup
import com.poscafe.pos.data.repo.PackUnits
import com.poscafe.pos.data.repo.ScanMatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal

/** Pack (case) barcodes go on the cart in the unit the line is sold in, with exact decimal maths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PackUnitsTest {

    private fun q(pack: Double, base: String?, sales: String?, factor: String?) =
        PackUnits.salesQuantity(PackUnits.packBaseQuantity(pack), base, sales, factor)

    @Test
    fun `a pack of a product sold in its base unit is the pack quantity`() {
        assertEquals(BigDecimal("24"), q(24.0, "each", "each", null))
        assertEquals("no sales unit = base unit", BigDecimal("24"), q(24.0, "each", null, null))
        assertEquals("no base unit: the server converts with 1", BigDecimal("24"), q(24.0, null, "box", null))
    }

    @Test
    fun `a pack of a product sold in a bigger unit is divided by that unit's factor`() {
        assertEquals("Carton of 24 bottles, sold per 12-pack", BigDecimal("2"), q(24.0, "each", "box12", "12"))
        assertEquals("factor with the server's trailing zeros", BigDecimal("2"), q(24.0, "each", "box12", "12.0000000000"))
        assertEquals("a pack smaller than the sales unit", BigDecimal("0.5"), q(6.0, "each", "box12", "12"))
        assertEquals("rounded half-up to 6 places", BigDecimal("0.333333"), q(1.0, "each", "box3", "3"))
        assertEquals(BigDecimal("0.666667"), q(2.0, "each", "box3", "3"))
    }

    @Test
    fun `a sales unit smaller than the base unit multiplies`() {
        assertEquals("kg base, sold per 0.5 kg", BigDecimal("50"), q(25.0, "kg", "halfkg", "0.5"))
    }

    @Test
    fun `no float drift`() {
        // 0.3 / 0.1 in doubles is 2.9999999999999996.
        assertEquals(BigDecimal("3"), q(0.3, "kg", "g100", "0.1"))
        assertEquals(BigDecimal("1.1"), q(1.1, "each", "each", null))
    }

    @Test
    fun `an unknown factor is refused, never guessed`() {
        assertNull(q(24.0, "each", "box12", null))
        assertNull(q(24.0, "each", "box12", "not-a-number"))
        assertNull(q(24.0, "each", "box12", "0"))
    }

    @Test
    fun `the lookup converts a case barcode through the synced unit factor`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        try {
            fun product(id: String, sales: String?) = ProductEntity(
                id = id, code = null, sku = null, barcode = null, name = "P-$id", description = null, image = null,
                salesPrice = 6000.0, costPrice = 0.0, categoryId = null, categoryName = null, uomName = null, taxId = null,
                taxRate = 0.0, taxInclusive = false, isActive = true, isService = false, updatedAt = 0L,
                salesUomId = sales, uomId = "each",
            )
            db.productDao().upsertAll(listOf(product("soda", "box12"), product("water", "box6"), product("gum", "each")))
            db.productPackagingDao().upsertAll(
                listOf(
                    ProductPackagingEntity("k1", "soda", "Carton", 24.0, "C-SODA", true),
                    ProductPackagingEntity("k2", "water", "Carton", 24.0, "C-WATER", true),
                    ProductPackagingEntity("k3", "gum", "Box", 50.0, "C-GUM", true),
                ),
            )
            db.productUomDao().replaceAll(listOf(ProductUomEntity("u1", "soda", "box12", "BX12", "Box of 12", "12", isSales = true, isPurchase = false)))
            val lookup = BarcodeLookup(db.productDao(), db.productVariantDao(), db.productPackagingDao(), db.productUomDao())

            assertEquals(BigDecimal("2"), (lookup.find("C-SODA") as ScanMatch.Pack).salesQuantity)
            assertNull("no factor synced for the 6-pack", (lookup.find("C-WATER") as ScanMatch.Pack).salesQuantity)
            assertEquals(BigDecimal("50"), (lookup.find("C-GUM") as ScanMatch.Pack).salesQuantity)
        } finally {
            db.close()
        }
    }
}
