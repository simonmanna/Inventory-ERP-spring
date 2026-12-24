package com.poscafe.pos

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.ProductUomEntity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * v15 → v16 on the JVM: a database built from the exported v15 schema, with a product in it, is opened by Room at
 * today's version through [PosDatabase.ALL_MIGRATIONS]. Room validates every table and index against it after migrating,
 * so a wrong statement fails here; the product survives; the new indexes and table exist.
 * (The instrumented MigrationTest covers the whole chain on a device.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RoomMigration16Test {

    private fun schema15(): File = listOf(
        "schemas/com.poscafe.pos.data.local.PosDatabase/15.json",
        "app/schemas/com.poscafe.pos.data.local.PosDatabase/15.json",
    ).map(::File).first { it.exists() }

    private fun createV15(file: File) {
        val schema = Json.parseToJsonElement(schema15().readText()).jsonObject["database"]!!.jsonObject
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (e in schema["entities"]!!.jsonArray) {
                val entity = e.jsonObject
                val table = entity["tableName"]!!.jsonPrimitive.content
                db.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                entity["indices"]?.jsonArray?.forEach { i ->
                    db.execSQL(i.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema["setupQueries"]!!.jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.execSQL(
                "INSERT INTO products (id, code, sku, barcode, name, salesPrice, costPrice, taxRate, taxInclusive, isActive, " +
                    "isService, updatedAt, salesUomId, hasVariants) VALUES ('p1', NULL, 'SKU1', '5012345678900', 'Soda', " +
                    "1500, 900, 0, 0, 1, 0, 0, 'box', 0)",
            )
            db.version = 15
        }
    }

    private fun indexes(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Set<String> =
        db.query("PRAGMA index_list(`$table`)").use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
        }

    @Test
    fun `15 to 16 keeps products and adds the scan indexes and unit factors`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = context.getDatabasePath("migration-16-test.db").apply { parentFile?.mkdirs(); delete() }
        createV15(file)

        val room = Room.databaseBuilder(context, PosDatabase::class.java, file.absolutePath)
            .addMigrations(*PosDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val w = room.openHelper.writableDatabase // migrates and validates against the version of the app
            assertTrue("version ${w.version}", w.version >= 16)
            val product = room.productDao().byCode("5012345678900")!!
            assertEquals("Soda", product.name)
            assertNull("the base unit arrives with the next full pull", product.uomId)
            assertTrue(indexes(w, "products").containsAll(setOf("index_products_barcode", "index_products_sku")))
            assertTrue(indexes(w, "product_uoms").contains("index_product_uoms_productId_uomId"))
            assertTrue("packaging and variant codes were indexed already",
                indexes(w, "product_packagings").contains("index_product_packagings_barcode") &&
                    indexes(w, "product_variants").containsAll(setOf("index_product_variants_barcode", "index_product_variants_sku")))
            w.query("EXPLAIN QUERY PLAN SELECT * FROM products WHERE barcode = '5012345678900'").use { c ->
                val plan = buildString { while (c.moveToNext()) append(c.getString(c.columnCount - 1)) }
                assertTrue("a scan looks the code up by index: $plan", plan.contains("index_products_barcode"))
            }
            room.productUomDao().replaceAll(listOf(ProductUomEntity("u1", "p1", "box", "BX", "Box", "12", true, false)))
            assertEquals("12", room.productUomDao().forUnit("p1", "box")!!.factor)
        } finally {
            room.close()
            file.delete()
        }
    }
}
