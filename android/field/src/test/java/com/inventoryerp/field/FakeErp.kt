package com.inventoryerp.field

import com.inventoryerp.field.data.KeyWrap
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.flag
import com.inventoryerp.field.data.int
import com.inventoryerp.field.data.json
import com.inventoryerp.field.data.list
import com.inventoryerp.field.data.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy

/** The part of the ERP the app talks to, with the same rules: revisions, frozen ids, photos only on drafts. */
class FakeErp : Dispatcher() {
    val web = MockWebServer().also { it.dispatcher = this; it.start() }
    // Not web.url(): Docker Desktop gives localhost another name on a PC, and the app takes plain http from this one only
    val url: String get() = "http://127.0.0.1:${web.port}/api/v1"

    class Sheet(var number: String, var revision: Int, var status: String, var body: JsonObject, val created: JsonObject, var technician: String?, val photos: MutableSet<Int> = mutableSetOf()) {
        var version = 1
        var reason: String? = null
        var asked = false
        var answer: String? = null
        var quoted = false
        var creator: String? = null
    }

    val sheets = linkedMapOf<String, Sheet>()
    val asked = mutableListOf<String>()
    var user = "u1"
    var token = 1
    var refreshable = true
    var blocked = false
    var action: String? = null
    var unsent = -1
    val recovered = linkedMapOf<String, JsonObject>()
    val recoveredPhotos = mutableListOf<String>()

    /** Requests ("PUT /id") that arrive, but whose answer is lost. */
    val lose = mutableListOf<String>()

    /** Requests answered with this status, once each. */
    val refuse = mutableMapOf<String, Int>()
    var down = false

    /** What there is to choose from; null: a server from before the lists. */
    var lists: String? = """{"stones":[{"id":"p1","name":"Royal Red"},{"id":"p2","name":"Viscount White"}],"customers":null}"""

    fun officeChanges(id: String, stone: String) = sheets[id]!!.let {
        it.revision++
        it.body = JsonObject(it.body + ("stone" to JsonPrimitive(stone)))
    }

    /** Sales asks: a new draft version, the sent one stays. */
    fun officeAsks(id: String, question: String) = sheets[id]!!.let { it.revision++; it.version++; it.status = "draft"; it.reason = question; it.asked = true }

    private fun answer(status: Int, body: JsonElement) = MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body.toString())
    private fun no(status: Int, message: String, code: String? = null) = answer(status, buildJsonObject {
        put("statusCode", status); put("message", message); if (code != null) put("code", code)
    })

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path!!.removePrefix("/api/v1").substringBefore('?')
        val key = "${request.method} ${path.removePrefix("/sales/measurements")}"
        asked += key
        if (down) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        refuse.remove(key)?.let { return no(it, "refused $it") }
        val bytes = request.body.readByteArray()
        val body = runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val result = if ("/self/" in path) self(path.substringAfter("/self"), body) else signed(request, path, body, bytes)
        return if (lose.remove(key)) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else result
    }

    private fun self(path: String, body: JsonObject): MockResponse = when {
        path == "/check-in" -> {
            unsent = body.int("unsentJobs")!!
            answer(200, buildJsonObject {
                put("state", if (blocked) "blocked" else "active"); put("action", action); put("offlineDays", 14); put("serverTime", "2026-12-25T10:00:00Z")
            })
        }
        path.startsWith("/recovery/") && path.endsWith("/photos") -> { recoveredPhotos += path.split('/')[2]; answer(200, buildJsonObject { put("ok", true) }) }
        path.startsWith("/recovery/") -> { recovered[path.split('/')[2]] = body; answer(200, buildJsonObject { put("ok", true) }) }
        path == "/recovery-done" && body.int("jobs") != recovered.size -> no(409, "Not every job arrived")
        else -> answer(200, buildJsonObject { put("ok", true) })
    }

    private fun session() = buildJsonObject {
        put("accessToken", "a$token"); put("refreshToken", "r$token")
        put("user", buildJsonObject { put("id", user); put("firstName", "Test"); put("lastName", "Operator") })
    }

    private fun signed(request: RecordedRequest, path: String, body: JsonObject, bytes: ByteArray): MockResponse {
        if (path == "/auth/login") return if (blocked) no(401, "blocked", "FIELD_DEVICE_BLOCKED") else answer(200, session())
        if (blocked) return no(401, "blocked", "FIELD_DEVICE_BLOCKED")
        if (path == "/auth/refresh") {
            if (!refreshable || body.text("refreshToken") != "r$token") return no(401, "Invalid refresh token")
            token++
            return answer(201, session())
        }
        if (request.getHeader("Authorization") != "Bearer a$token") return no(401, "Unauthorized")
        val rest = path.removePrefix("/sales/measurements").trim('/')
        val id = rest.substringBefore('/')
        if (rest == "people") return answer(200, json.parseToJsonElement("""{"technicians":[],"salespeople":[{"id":"s1","name":"Seller"}]}"""))
        if (rest == "lists") return lists?.let { answer(200, json.parseToJsonElement(it)) } ?: no(404, "Measurement sheet not found")
        if (rest.isEmpty() && request.method == "GET") {
            val mine = sheets.filterValues { it.technician == user || it.technician == null }
            return answer(200, buildJsonObject {
                put("data", JsonArray(mine.map { view(it.key, it.value, false) })); put("meta", buildJsonObject { put("totalPages", 1) })
            })
        }
        if (rest.isEmpty()) {
            val fresh = body.text("id")!!
            val known = sheets[fresh]
            if (known != null) return if (known.created == body) answer(201, view(fresh, known)) else no(409, "This id was already used")
            return answer(201, view(fresh, Sheet("MS-${sheets.size + 1}", 1, "draft", body, body, user).also { sheets[fresh] = it }))
        }
        val s = sheets[id]?.takeIf { it.technician == user || it.technician == null } ?: return no(404, "Measurement sheet not found")
        if (request.method == "GET") return answer(200, view(id, s))
        if (rest.endsWith("/correct")) {
            if (s.status != "submitted" || body.int("revision") != s.revision) return no(409, "Somebody changed this sheet")
            s.revision++; s.version++; s.status = "draft"; s.reason = body.text("reason"); s.asked = false
            return answer(200, view(id, s))
        }
        if (s.status != "draft") return no(409, "This sheet was sent")
        if (rest.endsWith("/photos")) { s.photos += bytes.size; return answer(201, view(id, s)) }
        if (body.int("revision") != s.revision) return no(409, "Somebody changed this sheet")
        if (rest.endsWith("/submit")) {
            if (s.body.list("groups").any { g -> g.list("rows").any { it.text("piecesSource") == "inferred" || it.flag("bad") } }) return no(400, "Confirm the counts")
            s.status = "submitted"
            if (s.asked) s.answer = body.text("answer")
        } else s.body = body
        s.revision++
        return answer(200, view(id, s))
    }

    /** What a person accepted stays accepted, also in the next version. */
    private fun accepted(r: JsonObject): JsonObject = if (!r.flag("acknowledged")) r else JsonObject(
        r + ("acknowledgedAt" to JsonPrimitive("2026-12-25T10:00:00Z")) +
            ("warnings" to JsonArray(listOf(Measure.UNUSUAL_WIDTH, Measure.VERY_LONG, Measure.VERY_NARROW, Measure.REPEATED).map { JsonPrimitive(it) })),
    )

    /** Like the server: rows get ids of their own on every save. */
    fun view(id: String, s: Sheet, full: Boolean = true) = buildJsonObject {
        listOf("prospectName", "prospectPhone", "siteText", "stone", "stoneProductId", "thickness", "notes").forEach { put(it, s.body[it] ?: JsonPrimitive(null as String?)) }
        if (s.created["partnerId"] != null) put("partnerName", "Known Customer")
        put("id", id); put("number", s.number); put("revision", s.revision); put("status", s.status); put("quoted", s.quoted); put("versionNo", s.version)
        put("sentBack", s.asked && s.status == "draft")
        put("technicianId", s.technician); put("createdById", s.creator ?: user)
        if (full) put("version", buildJsonObject {
            put("unit", s.body.text("unit")); put("versionNo", s.version); put("correctionReason", s.reason); put("answer", s.answer)
            put("askedById", if (s.asked) "s1" else null); put("askedByName", if (s.asked) "Seller" else null)
            put("askedRows", if (s.asked) json.parseToJsonElement("""[{"group":"Steps","row":1,"sideA":1.87,"sideB":0.44,"pieces":5,"label":null}]""") else JsonArray(emptyList()))
            put("groups", JsonArray(s.body.list("groups").mapIndexed { i, g ->
                JsonObject(g + ("id" to JsonPrimitive("$id-g$i-${s.revision}")) + ("rows" to JsonArray(g.list("rows").mapIndexed { j, r -> JsonObject(accepted(r) + ("id" to JsonPrimitive("$id-$i-$j-${s.revision}"))) })))
            }))
        })
    }
}

/** Stands in for the Android Keystore, which only exists on a phone. */
class TestWrap : KeyWrap {
    var there = false
    override fun wrap(raw: ByteArray): ByteArray { there = true; return raw.map { (it.toInt() xor 0x5a).toByte() }.toByteArray() }
    override fun unwrap(blob: ByteArray): ByteArray { check(there) { "no key" }; return blob.map { (it.toInt() xor 0x5a).toByte() }.toByteArray() }
    override fun destroy() { there = false }
}
