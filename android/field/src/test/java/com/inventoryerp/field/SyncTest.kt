package com.inventoryerp.field

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.inventoryerp.field.data.Api
import com.inventoryerp.field.data.ApiException
import com.inventoryerp.field.data.Contact
import com.inventoryerp.field.data.FieldDatabase
import com.inventoryerp.field.data.Group
import com.inventoryerp.field.data.Job
import com.inventoryerp.field.data.JobClosed
import com.inventoryerp.field.data.JobRow
import com.inventoryerp.field.data.KeyLostException
import com.inventoryerp.field.data.News
import com.inventoryerp.field.data.PhoneLocked
import com.inventoryerp.field.data.Problem
import com.inventoryerp.field.data.Row
import com.inventoryerp.field.data.ServerAddress
import com.inventoryerp.field.data.SyncResult
import com.inventoryerp.field.data.Vault
import com.inventoryerp.field.data.newId
import com.inventoryerp.field.data.text
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Sending and receiving with a server that keeps the real one's rules, on a line that breaks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val erp = FakeErp()
    private val clocks = TestClocks()
    private lateinit var db: FieldDatabase
    private lateinit var shop: Workshop
    private val told = mutableListOf<News>()

    @Before
    fun open() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), FieldDatabase::class.java).allowMainThreadQueries().build()
        val vault = Vault(File(folder.root, "key"), File(folder.root, "photos"), TestWrap()).also { it.open(false) }
        // No second try by the client itself: the app's own rules are tested
        shop = Workshop(db, vault, Api(OkHttpClient.Builder().retryOnConnectionFailure(false).build()), clocks, "Test") { told += it }
        shop.phone.load()
        shop.phone.signIn(erp.url, "DEMO", "a@demo.test", "x")
        assertEquals(SyncResult.DONE, shop.sync.run())
    }

    @After
    fun close() {
        runBlocking { shop.sync.close() }
        db.close()
        erp.web.shutdown()
    }

    private val good = Row("r1", "1.87", "0.44", 5, Row.STATED)
    private suspend fun job(name: String = "Customer"): String {
        clocks.pass(1) // jobs go out in the order they were made
        return shop.jobs.create(Job(customer = name, stone = "Red", thickness = "20", groups = listOf(Group("g1", "Steps", listOf(good)))))
    }
    private suspend fun at(id: String): JobRow = shop.dao.job(id)!!
    private suspend fun send(id: String) = assertTrue(shop.jobs.send(id))
    private fun posts(what: String) = erp.asked.count { it == what }

    @Test
    fun `a job is created, its photo sent, then submitted, and the photo leaves the phone`() = runBlocking {
        val id = job()
        shop.jobs.addPhoto(id, byteArrayOf(1, 2, 3))
        assertEquals(1, folder.root.resolve("photos").list()!!.size)
        assertFalse("encrypted", folder.root.resolve("photos").listFiles()!![0].readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertTrue("a draft stays on the phone until the operator sends it", erp.sheets.isEmpty())
        assertEquals(1, erp.unsent)
        send(id)
        assertThrows(JobClosed::class.java) { runBlocking { shop.jobs.edit(id) { it.copy(stone = "Blue") } } }
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("submitted", erp.sheets[id]!!.status)
        assertEquals(1, erp.sheets[id]!!.photos.size)
        assertEquals(0, folder.root.resolve("photos").list()!!.size)
        assertEquals("submitted", at(id).status)
        assertEquals("MS-1", at(id).number)
        assertFalse(at(id).open)
        assertEquals("the office knows at once", 0, erp.unsent)
        shop.sync.run()
        assertEquals("nothing goes twice", 1, posts("POST "))
    }

    @Test
    fun `the lists stay on the phone, and the customers leave it when the office takes the right away`() = runBlocking {
        assertEquals(listOf("Royal Red", "Viscount White"), shop.phone.state.value.stones.map { it.name })
        assertTrue(shop.phone.state.value.customers.isEmpty())
        val stones = """"stones":[{"id":"p1","name":"Royal Red"}]"""
        erp.lists = """{$stones,"customers":[{"id":"c1","name":"Known Customer","phone":"0772 123 456"}]}"""
        shop.sync.run()
        shop.phone.load() // the app opened again
        assertEquals("0772 123 456", shop.phone.state.value.customers.single().phone)
        erp.lists = null // an older server says nothing about it
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals(1, shop.phone.state.value.customers.size)
        erp.lists = """{$stones,"customers":null}"""
        shop.sync.run()
        assertTrue(shop.phone.state.value.customers.isEmpty())
        assertNull(shop.dao.setting("customers"))
    }

    @Test
    fun `a chosen customer, stone and thickness go out with the new job, also when the answer is lost`() = runBlocking {
        val id = shop.jobs.create(
            Job(linkedCustomer = "Known Customer", partnerId = "c1", stone = "Royal Red", stoneId = "p1", thickness = "30", groups = listOf(Group("g1", "Steps", listOf(good)))),
        )
        send(id)
        erp.lose += "POST "
        assertEquals(SyncResult.RETRY, shop.sync.run())
        assertEquals(SyncResult.DONE, shop.sync.run())
        val made = erp.sheets[id]!!
        assertEquals("submitted", made.status)
        assertEquals(listOf("c1", "p1", "30"), listOf("partnerId", "stoneProductId", "thickness").map { made.created.text(it) })
        assertNull(made.created.text("prospectName"))
        assertEquals("30", at(id).job.thickness)
        assertFalse(at(id).conflict)
    }

    @Test
    fun `a job of the app before this one asks for the thickness, and its request stays as it was`() {
        val old = Job(customer = "Customer", stone = "Red", groups = listOf(Group("g1", "Steps", listOf(good))))
        assertEquals(listOf(Job.NO_THICKNESS), old.missing())
        assertTrue(old.request().keys.none { it == "thickness" || it == "stoneProductId" || it == "partnerId" })
        assertEquals("Red, 20 mm", old.copy(thickness = "20").asText().lines()[1])
        assertEquals("Red", old.copy(thickness = Job.UNSURE).asText().lines()[1])
    }

    @Test
    fun `an answer lost at any step never makes a second job or a false alarm`() = runBlocking {
        for (step in listOf("POST ", "POST /ID/photos", "POST /ID/submit")) {
            val id = job(step)
            shop.jobs.addPhoto(id, byteArrayOf(1, 2, 3))
            send(id)
            erp.lose += step.replace("ID", id)
            assertEquals(step, SyncResult.RETRY, shop.sync.run())
            assertFalse("not taken back while the outcome is unknown", step != "POST /ID/photos" && shop.jobs.takeBack(id))
            assertEquals(step, SyncResult.DONE, shop.sync.run())
            assertEquals("submitted", at(id).status)
            assertNull(at(id).problem)
            assertEquals("submitted", erp.sheets[id]!!.status)
        }
        assertEquals(3, erp.sheets.size)
    }

    private suspend fun fromOffice(id: String = newId()): String {
        val other = job("Office job")
        send(other)
        shop.sync.run()
        val s = erp.sheets.remove(other)!!
        erp.sheets[id] = FakeErp.Sheet("MS-9", 1, "draft", s.body, s.created, "u1")
        shop.sync.run()
        return id
    }

    @Test
    fun `an update whose answer was lost is recognised`() = runBlocking {
        val id = fromOffice()
        assertTrue(at(id).open)
        shop.jobs.edit(id) { j -> j.copy(notes = "gate at the back", groups = j.groups + Group("n", "Landings", listOf(good.copy(id = "x")))) }
        send(id)
        erp.lose += "PUT /$id"
        assertEquals(SyncResult.RETRY, shop.sync.run())
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("submitted", at(id).status)
        assertEquals(1, posts("PUT /$id"))
        assertEquals(2, at(id).job.groups.size)
    }

    @Test
    fun `a change of the office is never overwritten, and the operator's work is never dropped`() = runBlocking {
        val id = fromOffice()
        shop.jobs.edit(id) { it.copy(notes = "mine") }
        shop.jobs.addPhoto(id, byteArrayOf(7))
        erp.officeChanges(id, "Blue")
        send(id)
        shop.sync.run()
        assertEquals("Blue", erp.sheets[id]!!.body.text("stone"))
        assertEquals("draft", erp.sheets[id]!!.status)
        assertTrue(at(id).conflict)
        assertEquals(Problem.OFFICE_CHANGED, at(id).problem)
        assertEquals("mine", at(id).job.notes)
        assertFalse(at(id).open)

        val fresh = shop.jobs.keepAsNew(id) { "for $it" }
        assertEquals("mine\nfor MS-9", at(fresh).job.notes)
        assertEquals("the photo goes along", 1, shop.dao.photosOf(fresh).size)
        send(fresh)
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("submitted", erp.sheets[fresh]!!.status)
        assertEquals("the office's version is back", "Blue", at(id).job.stone)
        assertTrue(at(id).open)
    }

    @Test
    fun `a change seen while measuring, or a job taken away, waits for the operator`() = runBlocking {
        val changed = fromOffice()
        val gone = fromOffice()
        val untouched = fromOffice()
        shop.jobs.edit(changed) { it.copy(notes = "mine") }
        shop.jobs.edit(gone) { it.copy(notes = "mine too") }
        erp.officeChanges(changed, "Blue")
        erp.officeChanges(untouched, "Green")
        erp.sheets[gone]!!.technician = "u2"
        shop.sync.run()
        assertTrue(at(changed).conflict)
        assertEquals(Problem.NOT_YOURS, at(gone).problem)
        assertEquals("Green", at(untouched).job.stone)
        shop.jobs.useOffice(gone)
        assertNull(shop.dao.job(gone))
        erp.sheets[untouched]!!.technician = "u2"
        shop.sync.run()
        assertNull("nothing measured here, so it just goes", shop.dao.job(untouched))
    }

    @Test
    fun `a question of sales opens the job again, and the answer survives saving and goes out with the submit`() = runBlocking {
        val id = job()
        send(id)
        shop.sync.run()
        assertTrue("nothing the operator did is news", told.isEmpty())
        erp.officeAsks(id, "Row 1 looks short")
        shop.sync.run()
        shop.sync.run()
        assertEquals("told once", listOf(News(id, "MS-1", News.What.QUESTION)), told)
        assertTrue(at(id).open)
        assertEquals("Row 1 looks short", at(id).job.question)
        assertEquals("Seller", at(id).job.askedBy)
        assertTrue(at(id).job.askedRows.single().startsWith("Steps 1: "))
        assertTrue("not unsent work", shop.dao.unsent().isEmpty())
        shop.jobs.edit(id) { it.copy(answer = "Measured twice", notes = "new note") }
        shop.jobs.addPhoto(id, byteArrayOf(1, 2, 3))
        send(id)
        erp.lose += "POST /$id/submit"
        assertEquals(SyncResult.RETRY, shop.sync.run())
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("Measured twice", erp.sheets[id]!!.answer)
        assertEquals("submitted", at(id).status)
        assertEquals("Measured twice", at(id).job.answer)
        erp.officeAsks(id, "And the riser?")
        erp.sheets[id]!!.answer = null
        shop.sync.run()
        assertEquals("a new question starts without the old answer", "", at(id).job.answer)
        assertEquals(2, told.size)
    }

    @Test
    fun `the operator corrects a job already sent, and a lost answer does not matter`() = runBlocking {
        val id = job()
        assertThrows(JobClosed::class.java) { runBlocking { shop.sync.correct(id, "too early") } }
        send(id)
        shop.sync.run()
        shop.sync.correct(id, " Wrong width ")
        assertEquals("Wrong width", erp.sheets[id]!!.reason)
        assertTrue(at(id).open)
        assertNull("their own reason is no question", at(id).job.question)
        shop.jobs.edit(id) { it.copy(stone = "Blue") }
        send(id)
        shop.sync.run()
        assertEquals("Blue", erp.sheets[id]!!.body.text("stone"))
        assertEquals("submitted", at(id).status)
        erp.lose += "POST /$id/correct"
        assertThrows(java.io.IOException::class.java) { runBlocking { shop.sync.correct(id, "Again") } }
        assertEquals("submitted", at(id).status)
        shop.sync.run()
        assertTrue(at(id).open)
        assertEquals(3, erp.sheets[id]!!.version)
        assertTrue(told.isEmpty())
    }

    @Test
    fun `the operator hears of new, quoted and cancelled jobs once, not of what they chose themselves`() = runBlocking {
        val own = job()
        send(own)
        shop.sync.run()
        erp.sheets[own]!!.quoted = true
        shop.sync.run()
        shop.sync.run()
        assertEquals(listOf(News(own, "MS-1", News.What.QUOTED)), told)
        assertTrue(at(own).quoted)

        val office = newId()
        erp.sheets[office] = FakeErp.Sheet("MS-7", 1, "draft", erp.sheets[own]!!.body, erp.sheets[own]!!.created, "u1").also { it.creator = "boss" }
        told.clear()
        shop.sync.run()
        assertEquals(listOf(News(office, "MS-7", News.What.NEW)), told)
        told.clear()
        shop.jobs.edit(office) { it.copy(notes = "mine") }
        erp.officeChanges(office, "Blue")
        shop.sync.run()
        shop.jobs.useOffice(office)
        shop.sync.run()
        assertEquals("Blue", at(office).job.stone)
        assertTrue("they just chose this version", told.isEmpty())
        erp.sheets[office]!!.run { status = "cancelled"; revision++ }
        shop.sync.run()
        shop.sync.run()
        assertEquals(listOf(News(office, "MS-7", News.What.CANCELLED)), told)
    }

    @Test
    fun `a refusal stays with its job and does not hold up the others`() = runBlocking {
        val bad = job("bad")
        val fine = job("fine")
        send(bad)
        send(fine)
        erp.refuse["POST "] = 400
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("refused 400", at(bad).problem)
        assertTrue("can be changed and sent again", at(bad).open)
        assertEquals("submitted", at(fine).status)
        send(bad)
        erp.refuse["POST "] = 503
        assertEquals(SyncResult.RETRY, shop.sync.run())
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("submitted", at(bad).status)
    }

    @Test
    fun `an ended session is renewed once, and then asks to sign in without losing anything`() = runBlocking {
        erp.token = 5 // the access token ran out and the refresh token is unknown
        val id = job()
        send(id)
        assertEquals(SyncResult.SIGN_IN, shop.sync.run())
        assertFalse(shop.phone.state.value.person!!.signedIn)
        assertTrue("measuring goes on", shop.phone.mayMeasure())
        erp.user = "u2"
        assertThrows(IllegalStateException::class.java) { runBlocking { shop.phone.signIn(erp.url, "DEMO", "b@demo.test", "x") } }
        erp.user = "u1"
        shop.phone.signIn(erp.url, "DEMO", "a@demo.test", "x")
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertEquals("submitted", at(id).status)
    }

    @Test
    fun `too long offline locks the phone, keeps the work, and a connection opens it`() = runBlocking {
        val id = job()
        send(id)
        erp.down = true
        clocks.pass(14 * Contact.DAY)
        assertEquals(SyncResult.RETRY, shop.sync.run())
        assertFalse(shop.phone.mayMeasure())
        assertThrows(PhoneLocked::class.java) { runBlocking { job("new") } }
        assertEquals(1, shop.dao.unsent().size)
        erp.down = false
        assertEquals(SyncResult.DONE, shop.sync.run())
        assertTrue(shop.phone.mayMeasure())
        assertEquals("submitted", at(id).status)
    }

    @Test
    fun `a blocked phone locks, hands over its work when asked, and then is emptied`() = runBlocking {
        val id = job()
        shop.jobs.addPhoto(id, byteArrayOf(1))
        erp.blocked = true
        assertEquals(SyncResult.WAITING, shop.sync.run())
        assertThrows(PhoneLocked::class.java) { runBlocking { shop.jobs.edit(id) { it.copy(stone = "x") } } }
        assertTrue("nothing goes before the office decides", erp.recovered.isEmpty())
        erp.action = "recover"
        assertEquals(SyncResult.WIPE, shop.sync.run())
        assertEquals("Customer", (erp.recovered[id]!!["content"] as kotlinx.serialization.json.JsonObject).text("prospectName"))
        assertEquals(listOf(id), erp.recoveredPhotos)
        assertTrue("still blocked after a restart", shop.phone.also { it.load() }.state.value.blocked)
    }

    @Test
    fun `the phone is locked at once when any call says so`() = runBlocking {
        erp.blocked = true
        erp.action = "wipe"
        try {
            shop.phone.ask("GET", "/sales/measurements")
        } catch (e: com.inventoryerp.field.data.PhoneBlocked) {
            shop.phone.blocked()
        }
        assertFalse(shop.phone.mayMeasure())
        assertEquals(SyncResult.WIPE, shop.sync.run())
        assertTrue(erp.recovered.isEmpty())
    }

    @Test
    fun `a lost key is said, never worked around`() {
        val key = File(folder.root, "k")
        val wrap = TestWrap()
        val first = Vault(key, File(folder.root, "p"), wrap).open(false)
        assertTrue(first.contentEquals(Vault(key, File(folder.root, "p"), wrap).open(true)))
        assertFalse("the key is not on disk", key.readBytes().contentEquals(first))
        wrap.there = false
        assertThrows(KeyLostException::class.java) { Vault(key, File(folder.root, "p"), wrap).open(true) }
        key.delete()
        assertThrows("a database without a key file", KeyLostException::class.java) { Vault(key, File(folder.root, "p"), wrap).open(true) }
    }

    @Test
    fun `only encrypted addresses, and only the ERP counts as an answer`() = runBlocking {
        assertEquals("https://erp.example.com/api/v1", ServerAddress.of("erp.example.com").toString())
        assertNull(ServerAddress.of("http://erp.example.com"))
        assertNull(ServerAddress.of("not a host"))
        val hotel = okhttp3.mockwebserver.MockWebServer()
        hotel.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(403).setBody("<html>Pay for Wi-Fi</html>"))
        try {
            Api().call(hotel.url("/api/v1").toString(), "GET", "/x", emptyMap())
            throw AssertionError("must fail")
        } catch (e: ApiException) {
            throw AssertionError("not the ERP's refusal")
        } catch (e: java.io.IOException) {
            // as if there were no connection
        }
        hotel.shutdown()
    }
}
