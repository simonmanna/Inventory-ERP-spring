package com.inventoryerp.field

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.inventoryerp.field.data.FieldDatabase
import com.inventoryerp.field.data.Job
import com.inventoryerp.field.data.JobRow
import com.inventoryerp.field.data.KeyLostException
import com.inventoryerp.field.data.KeystoreWrap
import com.inventoryerp.field.data.Vault
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** On a real Android with the real Keystore and SQLCipher [R7]: without the key nothing on the phone can be read. */
@RunWith(AndroidJUnit4::class)
class EncryptionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val wrap = KeystoreWrap("test-key")
    private val vault = Vault(File(context.filesDir, "test-key"), File(context.filesDir, "test-photos"), wrap)
    private val file get() = context.getDatabasePath(FILE)

    @Before
    @After
    fun clean() {
        context.deleteDatabase(FILE)
        vault.wipe()
    }

    @Test
    fun nothingOpensWithoutTheKey(): Unit = runBlocking {
        val key = vault.open(saved = false)
        val db = FieldDatabase.open(context, key, FILE)
        db.dao().insert(JobRow(id = "1", content = "{}", createdAt = 1, updatedAt = 1).with(Job(customer = "SECRET-CUSTOMER")))
        db.close()
        val written = file.parentFile!!.listFiles()!!.filter { it.name.startsWith(FILE) }.flatMap { it.readBytes().toList() }.toByteArray()
        assertFalse(String(written, Charsets.ISO_8859_1).contains("SECRET-CUSTOMER"))
        assertFalse(String(written, Charsets.ISO_8859_1).startsWith("SQLite format 3"))
        assertThrows(Exception::class.java) {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) { }.use { it.rawQuery("SELECT count(*) FROM job", null).use { c -> c.moveToFirst() } }
        }
        val wrong = FieldDatabase.open(context, ByteArray(32), FILE)
        assertThrows(Exception::class.java) { runBlocking { wrong.dao().allJobs() } }
        runCatching { wrong.close() }

        // The wrong key deleted nothing
        val again = FieldDatabase.open(context, vault.open(saved = true), FILE)
        assertEquals("SECRET-CUSTOMER", again.dao().job("1")!!.job.customer)
        again.close()

        vault.savePhoto("p", ByteArray(100) { 7 })
        assertEquals(100, vault.readPhoto("p").size)
        assertFalse(File(context.filesDir, "test-photos/p.enc").readBytes().toList().windowed(20).any { w -> w.all { it == 7.toByte() } })

        wrap.destroy()
        assertThrows(KeyLostException::class.java) { vault.open(saved = true) }
    }

    private companion object {
        // The app itself runs beside this test and has its own file open
        const val FILE = "encryption-test.db"
    }
}
