package com.poscafe.pos

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.local.PosDatabase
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
 * v16 → v17 on the JVM (other currencies, ADR-S106): a database built from the exported v16 schema, with a shift, a sale,
 * a refund, a movement and a payment method in it, is opened by Room at today's version through [PosDatabase.ALL_MIGRATIONS].
 * Room checks every table against it afterwards; the rows survive and mean the company's own currency.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RoomMigration17Test {

    private fun createV16(file: File) {
        val schemaFile = listOf(
            "schemas/com.poscafe.pos.data.local.PosDatabase/16.json",
            "app/schemas/com.poscafe.pos.data.local.PosDatabase/16.json",
        ).map(::File).first { it.exists() }
        val schema = Json.parseToJsonElement(schemaFile.readText()).jsonObject["database"]!!.jsonObject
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
                "INSERT INTO local_cash_sessions (id, cashRegisterId, actorUserId, openedAt, openingFloat, status, syncStatus) " +
                    "VALUES ('s1', 'till-1', 'u1', 1000, 50000, 'open', 'synced')",
            )
            db.execSQL(
                "INSERT INTO local_sales (id, occurredAt, actorUserId, cashSessionLocalId, orderType, provisionalNumber, subtotal, " +
                    "taxAmount, total, tendersJson, linesJson, syncStatus) VALUES ('sale1', 2000, 'u1', 's1', 'takeaway', 'D1-000001', " +
                    "10000, 0, 10000, '[{\"method\":\"cash\",\"amount\":10000}]', '[]', 'synced')",
            )
            db.execSQL(
                "INSERT INTO local_cash_movements (id, sessionLocalId, movementType, amount, reason, occurredAt, syncStatus) " +
                    "VALUES ('m1', 's1', 'pay_in', 2000, 'change', 2500, 'synced')",
            )
            db.execSQL(
                "INSERT INTO local_refunds (id, saleLocalId, serverInvoiceId, type, reason, amount, cashSessionLocalId, occurredAt, " +
                    "syncStatus) VALUES ('r1', 'sale1', 'inv1', 'refund', 'broken', 4000, 's1', 3000, 'synced')",
            )
            db.execSQL(
                "INSERT INTO payment_methods (id, code, label, kind, requiresReference, trackInShift, sortOrder) " +
                    "VALUES ('pm1', 'cash', 'Cash', 'cash', 0, 0, 0)",
            )
            db.version = 16
        }
    }

    @Test
    fun `16 to 17 keeps the till's records, all in the company's currency`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = context.getDatabasePath("migration-17-test.db").apply { parentFile?.mkdirs(); delete() }
        createV16(file)

        val room = Room.databaseBuilder(context, PosDatabase::class.java, file.absolutePath)
            .addMigrations(*PosDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val version = room.openHelper.writableDatabase.version // migrates and validates against the version of the app
            assertTrue("version $version", version >= 17)
            val sale = room.saleDao().byId("sale1")!!
            assertEquals(10000.0, sale.total, 0.0)
            assertNull(sale.changeJson)
            assertNull("sold before the till rounded", sale.roundingAmount)
            assertNull("sold before receipts had a second currency", sale.secondCurrencyJson)
            val shift = room.cashSessionDao().open()!!
            assertNull("opened without a float in another currency", shift.openingCurrenciesJson)
            assertNull(shift.closingCurrenciesJson)
            val movement = room.cashSessionDao().movements("s1").single()
            assertNull(movement.currencyCode)
            assertNull(movement.counterpartAccountId)
            val refund = room.refundDao().forSale("sale1").single()
            assertNull(refund.cashAmount)
            assertNull(refund.tendersJson)
            assertNull(room.cashInventoryDao().paymentMethods().single().accountCurrency)
            room.cashSessionDao().close("s1", 5000L, 52000.0, null, null, """{"USD":"299"}""")
            assertEquals("""{"USD":"299"}""", room.cashSessionDao().byId("s1")!!.closingCurrenciesJson)
        } finally {
            room.close()
            file.delete()
        }
    }
}
