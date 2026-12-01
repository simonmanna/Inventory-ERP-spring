package com.poscafe.pos

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.remote.SnapshotCompleteRequest
import com.poscafe.pos.data.remote.SnapshotCompleteResponse
import com.poscafe.pos.data.remote.SnapshotOpenRequest
import com.poscafe.pos.data.remote.SnapshotOpenResponse
import com.poscafe.pos.data.remote.SyncSnapshotApi
import com.poscafe.pos.data.repo.SnapshotChecksum
import com.poscafe.pos.data.repo.SyncRepository
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

/**
 * Retail scale: the first sync downloads the catalog in verified snapshot pages (ADR-S083 C5), then pulls deltas from
 * the snapshot's cursor. A server without snapshots gets the plain full pull.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SnapshotPullTest {

    private lateinit var db: PosDatabase
    private lateinit var config: DeviceConfig
    private val api = SyncRepositoryTest.FakeApi()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, PosDatabase::class.java).allowMainThreadQueries().build()
        config = DeviceConfig(context, context.getSharedPreferences("snapshot-test", Context.MODE_PRIVATE))
        config.serverUrl = "http://192.168.1.10:8080/api/v1/"
        config.deviceId = "dev-1"
        config.deviceToken = "token"
        config.legacyMenuQueueRescaled = true
        config.catalogUnitsVersion = SyncRepository.CATALOG_UNITS_VERSION
    }

    @After
    fun tearDown() = db.close()

    private fun product(id: String) =
        """{"id":"$id","name":"P $id","barcode":"B$id","salesPrice":1500.000000,"uomId":"each","salesUomId":"box","isActive":true}"""

    /** scope → pages of raw row JSON. */
    private class FakeSnapshots(val pages: Map<String, List<List<String>>>) : SyncSnapshotApi {
        var openStatus = 200
        var corruptOnce = mutableSetOf<String>()
        var pageCalls = 0
        var completed: SnapshotCompleteRequest? = null
        var openedScopes: String? = null

        override suspend fun open(body: SnapshotOpenRequest): SnapshotOpenResponse {
            if (openStatus != 200) throw HttpException(Response.error<Any>(openStatus, "{}".toResponseBody()))
            openedScopes = body.scopes
            return SnapshotOpenResponse(
                snapshotId = "snap-1", snapshotAt = "2026-12-01T00:00:00Z", scopes = pages.keys.toList(),
                pages = pages.mapValues { it.value.size }, pageCount = pages.values.sumOf { it.size },
            )
        }

        override suspend fun page(id: String, scope: String, after: String?): ResponseBody {
            pageCalls++
            val list = pages.getValue(scope)
            val index = after?.removePrefix("$scope-")?.toInt() ?: 0
            val rows = "[" + list[index].joinToString(",") + "]"
            val more = index < list.size - 1
            val key = "$scope/$index"
            val sum = SnapshotChecksum.sha256Hex(rows)
            val served = if (corruptOnce.remove(key)) rows.replace("1500.000000", "1500.0") else rows
            val next = if (more) "\"$scope-${index + 1}\"" else "null"
            return """{"snapshotId":"$id","scope":"$scope","after":"${after ?: ""}","rows":$served,"nextAfter":$next,"hasMore":$more,"pageChecksum":"$sum"}"""
                .toResponseBody()
        }

        override suspend fun complete(id: String, body: SnapshotCompleteRequest): SnapshotCompleteResponse {
            completed = body
            return SnapshotCompleteResponse(id, "completed", "2026-12-01T00:00:00Z", "snap-cursor")
        }
    }

    @Test
    fun `first sync pages the catalog, verifies, completes and continues from the snapshot cursor`() = runBlocking {
        db.productDao().upsertAll(
            listOf(
                ProductEntity(
                    id = "stale", code = null, sku = null, barcode = null, name = "Gone", description = null, image = null,
                    salesPrice = 1.0, costPrice = 0.0, categoryId = null, categoryName = null, uomName = null, taxId = null,
                    taxRate = 0.0, taxInclusive = false, isActive = true, isService = false, updatedAt = 0L,
                ),
            ),
        )
        val snaps = FakeSnapshots(
            mapOf(
                "products" to listOf(listOf(product("p1"), product("p2")), listOf(product("p3"))),
                "uomConversions" to listOf(listOf("""{"id":"u1","productId":"p1","uomId":"box","factor":12.0000000000,"isSales":true,"isPurchase":false}""")),
                "paymentMethods" to listOf(
                    listOf("""{"id":"pm1","code":"cash","label":"Cash","kind":"cash"}"""),
                    listOf("""{"id":"pm2","code":"card","label":"Card","kind":"card"}"""),
                ),
            ),
        )
        snaps.corruptOnce += "products/1"
        val repo = SyncRepository(api, db, config, snaps)

        repo.pull()

        assertTrue("uomConversions is asked for", snaps.openedScopes!!.split(",").contains("uomConversions"))
        assertEquals(listOf("p1", "p2", "p3"), listOf("p1", "p2", "p3").mapNotNull { db.productDao().byId(it)?.id })
        assertEquals("each", db.productDao().byId("p1")!!.uomId)
        assertNull("a product the snapshot does not have is pruned", db.productDao().byId("stale"))
        assertEquals("12.0000000000", db.productUomDao().forUnit("p1", "box")!!.factor)
        assertEquals("a full-set scope keeps every page", setOf("pm1", "pm2"), db.cashInventoryDao().paymentMethods().map { it.id }.toSet())
        assertEquals("the corrupted page was fetched again", 6, snaps.pageCalls)

        val claims = snaps.completed!!.scopes
        assertEquals(3L, claims.getValue("products").rowCount)
        val productSums = listOf("[" + product("p1") + "," + product("p2") + "]", "[" + product("p3") + "]").map(SnapshotChecksum::sha256Hex)
        assertEquals(SnapshotChecksum.scopeChecksum(productSums), claims.getValue("products").checksum)

        assertEquals("deltas continue from the snapshot", "snap-cursor", api.lastPullCursor)
        assertEquals("c2", db.syncStateDao().get()!!.cursor)
        assertNull("no progress left behind", repo.pullProgress.value)
    }

    @Test
    fun `a server without snapshots gets the plain full pull`() = runBlocking {
        val snaps = FakeSnapshots(emptyMap()).apply { openStatus = 404 }
        SyncRepository(api, db, config, snaps).pull()
        assertNull(api.lastPullCursor)
        assertEquals("c2", db.syncStateDao().get()!!.cursor)
    }

    @Test
    fun `later pulls are deltas, no snapshot`() = runBlocking {
        db.syncStateDao().put(com.poscafe.pos.data.local.entity.SyncStateEntity(cursor = "c1", lastPullAt = 1L, lastPushAt = null))
        val snaps = FakeSnapshots(emptyMap()).apply { openStatus = 500 }
        SyncRepository(api, db, config, snaps).pull()
        assertEquals("c1", api.lastPullCursor)
    }
}
