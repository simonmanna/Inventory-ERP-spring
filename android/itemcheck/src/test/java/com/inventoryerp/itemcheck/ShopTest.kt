package com.inventoryerp.itemcheck

import com.inventoryerp.itemcheck.core.Answer
import com.inventoryerp.itemcheck.core.Box
import com.inventoryerp.itemcheck.core.Check
import com.inventoryerp.itemcheck.core.Glance
import com.inventoryerp.itemcheck.core.Item
import com.inventoryerp.itemcheck.core.Kind
import com.inventoryerp.itemcheck.core.Likeness
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Print
import com.inventoryerp.itemcheck.core.Verdict
import com.inventoryerp.itemcheck.data.Device
import com.inventoryerp.itemcheck.data.Report
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.data.Side
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

/** What is on the phone stays there, also when the app or the phone stops in the middle of something. */
class ShopTest {
    @get:Rule val folder = TemporaryFolder()

    private fun open() = Shop(folder.root).also { runBlocking { it.load() } }
    private val looks = Model.entries.associateWith { m -> List(3) { n -> FloatArray(4) { (m.ordinal * 100 + n * 10 + it) / 7f } } }

    @Test
    fun everythingIsThereAfterAStart() = runBlocking<Unit> {
        val shop = open()
        shop.open(listOf(Item("1", "Gin 750 ml", "12", listOf("600")), Item("2", "Water")))
        shop.link("601", "2")
        val beer = shop.add(" Beer ", "free")
        val shot = shop.teach("1", Side.BEEP, byteArrayOf(1, 2, 3), 5)
        shop.learnt(shot.copy(prints = listOf(Print("GIN", Box(1, 2, 3, 4)))), looks)
        shop.teach("1", Side.FRONT, byteArrayOf(4), 6)
        shop.note { it.copy(bluetooth = true) }

        val again = open()
        assertEquals(listOf("Gin 750 ml", "Water", "Beer"), again.items.value.map(Item::name))
        assertEquals("2", again.byCode("601")?.id)
        assertEquals(null, again.items.value.first { it.id == beer.id }.price)
        assertEquals(2, again.shots.value.size)
        assertEquals(listOf(Side.FRONT), again.unread().map { it.side })
        assertEquals(true, again.notes.value.bluetooth)
        val memo = again.memos().getValue(Model.MOBILE).single()
        assertEquals(setOf("GIN"), memo.words)
        assertArrayEquals(looks.getValue(Model.MOBILE)[2], memo.looks[2], 0f)
        assertArrayEquals(byteArrayOf(1, 2, 3), again.photo(shot.id).readBytes())

        // Without its numbers a photo is read once more
        File(folder.root, "photos/${shot.id}.vec").delete()
        assertEquals(2, open().unread().size)
    }

    @Test
    fun aSecondPhotoOfASideReplacesTheFirst() = runBlocking<Unit> {
        val shop = open()
        shop.open(listOf(Item("1", "Gin")))
        val first = shop.teach("1", Side.FRONT, byteArrayOf(1), 1)
        val second = shop.teach("1", Side.FRONT, byteArrayOf(2), 2)
        // The first was still being read when it was replaced
        shop.learnt(first, looks)
        assertEquals(listOf(second.id), open().shots.value.map { it.id })
        assertFalse(shop.photo(first.id).exists())
        shop.forget("1")
        assertTrue(open().shots.value.isEmpty())
        assertEquals(0, File(folder.root, "photos").list()!!.size)
    }

    @Test
    fun aBarcodeBelongsToOneItem() = runBlocking<Unit> {
        val shop = open()
        shop.open(listOf(Item("1", "Gin", codes = listOf("0600")), Item("2", "Rum")))
        shop.link("600", "2")
        assertEquals("2", shop.byCode("0600")?.id)
        assertTrue(shop.items.value[0].codes.isEmpty())
        shop.link("600", "2")
        assertEquals(listOf("600"), shop.items.value[1].found)
    }

    private fun check(id: String, verdict: Verdict = Verdict.FITS) = Check(
        id, 0, Kind.NORMAL, "600", "1",
        listOf(Glance("p", Model.entries.associateWith { Answer(verdict, Likeness("1", 0.5f, 0.1f), listOf(Likeness("2", 0.4f, 0f))) }, 1, 2, Model.entries.associateWith { 3L })),
    )

    @Test
    fun aLineCutShortLosesOnlyItself() = runBlocking<Unit> {
        val shop = open()
        shop.save(check("a"))
        shop.save(check("b"))
        File(folder.root, "checks.jsonl").apply { writeBytes(readBytes().dropLast(20).toByteArray()) }
        val again = open()
        assertEquals(listOf("a"), again.checks.value.map(Check::id))
        again.save(check("c"))
        again.save(check("a", Verdict.UNCLEAR))
        val last = open().checks.value
        assertEquals(listOf("a", "c"), last.map(Check::id))
        assertEquals(Verdict.UNCLEAR, last[0].answer(Model.DINO)?.verdict)
    }

    @Test
    fun theReport() = runBlocking<Unit> {
        val shop = open()
        shop.open(listOf(Item("1", "Gin, dry", "12"), Item("2", "Water", "1", listOf("601"))))
        shop.link("600", "1")
        shop.teach("1", Side.FRONT, byteArrayOf(9), 1)
        shop.save(check("a"))
        val report = Report(shop, Device("Maker", "Model", "14", listOf("arm64-v8a"), 8, 4000, "0.1.0"))
        assertTrue("[open] At most 2 false alarms in 200 normal scans: 0 in 1" in report.page())
        assertEquals("1970-01-01T00:00:00Z,NORMAL,,600,\"Gin, dry\",,1,DINO,FITS,0.500,0.100,Water,0.400,0.000,,,,,,,UNREAD,1,2,3,,4", report.scans().lines()[1])
        fun names(photos: Boolean) = ZipInputStream(ByteArrayOutputStream().also { report.write(it, photos) }.toByteArray().inputStream()).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertEquals(listOf("result.txt", "scans.csv", "items.csv", "new-barcodes.csv", "shots.jsonl", "checks.jsonl"), names(false))
        assertEquals("photos/${shop.shots.value[0].id}.jpg", names(true).last())
    }
}
