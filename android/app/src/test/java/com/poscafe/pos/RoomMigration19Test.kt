package com.poscafe.pos

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.local.PosDatabase
import kotlinx.coroutines.flow.first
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
 * v18 → v19 on the JVM (price lists, pack prices, credit and price changes): a database built from the exported v18 schema is
 * opened by Room at today's version through [PosDatabase.ALL_MIGRATIONS]; Room checks every table, and what waits to be sent
 * is still there under its own id and number.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RoomMigration19Test {

    private fun createV18(file: File) {
        val schemaFile = listOf(
            "schemas/com.poscafe.pos.data.local.PosDatabase/18.json",
            "app/schemas/com.poscafe.pos.data.local.PosDatabase/18.json",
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
                "INSERT INTO products (id, name, salesPrice, costPrice, taxRate, taxInclusive, isActive, isService, hasVariants, updatedAt) " +
                    "VALUES ('tea', 'Tea', 8.1, 5, 0, 0, 1, 0, 0, 1000)",
            )
            db.execSQL(
                "INSERT INTO op_queue (opId, deviceSeq, type, actorUserId, occurredAt, payloadJson, status, attempts, retryable, nextAttemptAt) " +
                    "VALUES ('op1', 7, 'sale.checkout', 'u1', 2000, '{}', 'queued', 0, 0, 0)",
            )
            db.execSQL("INSERT INTO local_holds (id, name, linesJson, totalAmount, createdAt, syncStatus) VALUES ('h1', 'Hold', '[]', 0, 1000, 'local')")
            db.version = 18
        }
    }

    @Test
    fun `18 to 19 keeps products, holds and the queue`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = context.getDatabasePath("migration-19-test.db").apply { parentFile?.mkdirs(); delete() }
        createV18(file)

        val room = Room.databaseBuilder(context, PosDatabase::class.java, file.absolutePath)
            .addMigrations(*PosDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val version = room.openHelper.writableDatabase.version // migrates and validates against the version of the app
            assertTrue("version $version", version >= 19)
            val tea = room.productDao().byId("tea")!!
            assertEquals(8.1, tea.salesPrice, 0.0)
            assertNull("not known before the next sync", tea.storedPrice)
            assertEquals(false, tea.askUnitAtTill)
            val op = room.opQueueDao().queuedInOrder().single()
            assertEquals("op1", op.opId)
            assertEquals(7L, op.deviceSeq)
            assertNull(op.relayState)
            assertNull(room.holdDao().all().first().single().pricelistId)
            assertTrue(room.priceListDao().lists().isEmpty())
            assertNull(room.customerCreditDao().byId("c1"))
        } finally {
            room.close()
            file.delete()
        }
    }
}
