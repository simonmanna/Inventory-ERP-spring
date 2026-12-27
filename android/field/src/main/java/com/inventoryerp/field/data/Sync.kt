package com.inventoryerp.field.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant

/** How a run ended. [WIPE]: the office wants this phone emptied; the caller closes everything and does it. */
enum class SyncResult { DONE, RETRY, SIGN_IN, WAITING, WIPE }

/** Something the office did to a job, worth telling an operator who is not looking at the app. */
data class News(val jobId: String, val number: String, val what: What) {
    enum class What { NEW, QUESTION, QUOTED, CANCELLED }
}

/**
 * Sends what the operator asked to send and brings the jobs of the office. One run at a time.
 *
 * A request can arrive without its answer coming back. So what is about to go out is written down first ([JobRow.pending]);
 * next time the server is asked what became of it before anything else is sent. Nothing is ever sent over a change of the
 * office: a difference stops the job until the operator decides.
 *
 * [Jobs.lock] is held only while the phone's own data changes, never while waiting for the server: the operator goes on
 * measuring other jobs on a slow line. Every answer is therefore checked against the job as it is by then.
 */
class Sync(private val dao: FieldDao, private val vault: Vault, private val phone: Phone, private val jobs: Jobs, private val tell: (News) -> Unit = {}) {

    private val running = Mutex()
    private var closed = false

    /** Waits for what is running and lets nothing start after it: the database can be closed. */
    suspend fun close() = running.withLock { jobs.lock.withLock { closed = true } }

    suspend fun run(): SyncResult = running.withLock {
        if (closed) return@withLock SyncResult.DONE
        val person = phone.state.value.person ?: return@withLock SyncResult.SIGN_IN
        try {
            val hello = checkIn()
            if (hello.text("state") == "blocked") return@withLock blocked(hello.text("action"))
            if (!person.signedIn) return@withLock SyncResult.SIGN_IN
            people() // the first answer to this person's session: the offline days start again
            phone.contacted(Instant.parse(hello.text("serverTime")!!).toEpochMilli(), hello.int("offlineDays") ?: Contact.DEFAULT_DAYS)
            lists()
            var again = false
            for (job in dao.allJobs().filter { it.send || it.pending != null }) {
                try {
                    push(job)
                } catch (e: ApiException) {
                    if (e.status == 429 || e.status >= 500) again = true else stop(job.id, e)
                }
            }
            pull(person)
            // The office sees at once that nothing is left here, and may empty a blocked phone without asking
            if (told != dao.unsent().size) checkIn()
            if (again) SyncResult.RETRY else SyncResult.DONE
        } catch (e: PhoneBlocked) {
            phone.blocked()
            try {
                blocked(checkIn().text("action"))
            } catch (e: IOException) {
                SyncResult.RETRY
            }
        } catch (e: SignInNeeded) {
            SyncResult.SIGN_IN
        } catch (e: ApiException) {
            SyncResult.RETRY
        } catch (e: IOException) {
            SyncResult.RETRY
        }
    }

    private var told = -1

    private suspend fun checkIn(): JsonObject {
        val unsent = dao.unsent().size
        return phone.self("POST", "/check-in", buildJsonObject { put("unsentJobs", unsent) }).also { told = unsent }
    }

    /**
     * The operator found a mistake in a job the office already has: a new version opens, the sent one stays. Needs the server
     * at once. When its answer is lost, the next run brings the new version like any change of the office.
     */
    suspend fun correct(id: String, reason: String): Unit = running.withLock {
        if (closed || !phone.mayMeasure()) throw PhoneLocked()
        val r = dao.job(id)?.takeIf { it.status == "submitted" && !it.conflict && it.pending == null } ?: throw JobClosed()
        save(id, sheet("POST", "/$id/correct", buildJsonObject { put("revision", r.revision); put("reason", reason.trim()) }))
    }

    // ---- sending

    private suspend fun row(id: String) = dao.job(id)!!

    /** Changes the job as it is now. */
    private suspend fun change(id: String, to: (JobRow) -> JobRow): JobRow = jobs.lock.withLock { to(row(id)).also { dao.update(it) } }

    /** Writes down what is about to go out; null when the operator took the job back meanwhile. */
    private suspend fun goingOut(id: String, what: String): JobRow? = jobs.lock.withLock {
        row(id).takeIf { it.send }?.copy(pending = what)?.also { dao.update(it) }
    }

    /** The server refused this job for good; its words stay with the job, and the job stays here. */
    private suspend fun stop(id: String, e: ApiException) {
        val changed = e.status == 409 || e.status == 404
        change(id) { r ->
            r.copy(
                send = false, pending = null, conflict = changed && r.revision != null,
                problem = when {
                    e.status == 404 -> Problem.NOT_YOURS
                    e.status == 409 && r.revision != null -> Problem.OFFICE_CHANGED
                    e.status == 403 -> Problem.NOT_ALLOWED
                    else -> e.message
                },
            )
        }
    }

    private suspend fun push(job: JobRow) {
        val id = job.id
        if (job.pending in setOf(UPDATE, SUBMIT) && !settle(job)) return
        if (row(id).revision == null) create(id)
        if (row(id).let { it.edited && !it.conflict }) update(id)
        if (row(id).let { it.conflict || !it.send }) return
        for (p in dao.photosOf(id).filter { !it.sent }) {
            phone.ask("POST", "/sales/measurements/$id/photos", file = vault.readPhoto(p.id)) // sent twice, kept once
            dao.photoSent(p.id)
            vault.deletePhoto(p.id)
        }
        val r = goingOut(id, SUBMIT) ?: return
        save(id, sheet("POST", "/$id/submit", buildJsonObject {
            put("revision", r.revision)
            if (r.job.question != null) put("answer", r.job.answer.trim().ifEmpty { null })
        }))
    }

    /** The id is ours, so the same request again gives the first job. */
    private suspend fun create(id: String) {
        val r = goingOut(id, CREATE) ?: return
        val body = buildJsonObject {
            put("id", id)
            r.job.request().forEach { (k, v) -> put(k, v) }
            put("salespersonId", r.job.salespersonId)
            r.job.partnerId?.let { put("partnerId", it) }
        }
        val s = sheet("POST", "", body)
        // The first answer was lost and the office changed the job meanwhile
        if (s.int("revision") != 1 || !Job.of(s).sameAs(r.job)) differs(id, s) else save(id, s)
    }

    private suspend fun update(id: String) {
        val r = goingOut(id, UPDATE) ?: return
        save(id, sheet("PUT", "/$id", buildJsonObject {
            put("revision", r.revision)
            r.job.request().forEach { (k, v) -> put(k, v) }
        }))
    }

    /** What became of a request without an answer? True: go on from what the server has now. */
    private suspend fun settle(job: JobRow): Boolean {
        val s = sheet("GET", "/${job.id}", null)
        when {
            s.int("revision") == job.revision -> change(job.id) { it.copy(pending = null) } // it never arrived
            Job.of(s).sameAs(job.job) && s.text("status") == (if (job.pending == SUBMIT) "submitted" else "draft") -> save(job.id, s)
            else -> {
                differs(job.id, s)
                return false
            }
        }
        return row(job.id).send
    }

    private suspend fun differs(id: String, s: JsonObject) {
        change(id) { r ->
            r.copy(
                number = s.text("number"), revision = r.revision ?: 0, status = s.text("status"), send = false, pending = null,
                edited = true, conflict = true, problem = Problem.OFFICE_CHANGED,
            )
        }
    }

    private suspend fun sheet(method: String, path: String, body: JsonObject?) =
        phone.ask(method, "/sales/measurements$path", body) as JsonObject

    /** The server has exactly this now. */
    private suspend fun save(id: String, s: JsonObject) = jobs.lock.withLock { store(id, dao.job(id), s) }

    private suspend fun store(id: String, r: JobRow?, s: JsonObject) {
        val status = s.text("status")
        // The server gets the answer only with the submit: until then the phone's own is the only one
        val job = Job.of(s).let { if (status == "draft" && it.question != null && r?.job?.versionNo == it.versionNo) it.copy(answer = r.job.answer) else it }
        val next = (r ?: JobRow(id = id, content = "{}", createdAt = phone.clocks.wall(), updatedAt = phone.clocks.wall())).with(job).copy(
            number = s.text("number"), revision = s.int("revision"), status = status, quoted = s.flag("quoted"), edited = false, pending = null,
            problem = null, conflict = false, send = r?.send == true && status == "draft", updatedAt = phone.clocks.wall(),
        )
        if (r == null) dao.insert(next) else dao.update(next)
    }

    // ---- the office's jobs

    private suspend fun pull(person: Person) {
        val seen = HashSet<String>()
        var page = 1
        var complete = false
        while (page <= MAX_PAGES && !complete) {
            val answer = phone.ask("GET", "/sales/measurements?page=$page&pageSize=100") as JsonObject
            answer.list("data").forEach { s ->
                // Sales sees more than its own jobs; the phone only keeps what this person measures
                if (s.text("technicianId") == person.id || s.text("technicianId") == null && s.text("createdById") == person.id) {
                    seen += s.text("id")!!
                    receive(s)
                }
            }
            complete = page >= (answer.obj("meta")?.int("totalPages") ?: 1)
            page++
        }
        if (!complete) return
        if (dao.setting(LISTED) == null) dao.put(Setting(LISTED, "1"))
        jobs.lock.withLock {
            val unsent = dao.unsent().mapTo(HashSet()) { it.id }
            for (r in dao.allJobs()) {
                // Taken back or given to somebody else. What was measured and not sent stays until the operator decides
                if (r.id in seen || r.revision == null || r.conflict || r.pending != null) continue
                if (r.id in unsent) dao.update(r.copy(send = false, conflict = true, problem = Problem.NOT_YOURS)) else dao.deleteJob(r.id)
            }
        }
    }

    private suspend fun people() {
        phone.salespeople((phone.ask("GET", "/sales/measurements/people") as JsonObject).list("salespeople").map { Colleague(it.text("id")!!, it.text("name").orEmpty()) })
    }

    private suspend fun lists() {
        val all = try {
            phone.ask("GET", "/sales/measurements/lists") as JsonObject
        } catch (e: ApiException) {
            if (e.status != 404) throw e
            return // a server from before the lists: everything is typed, as before
        }
        fun choices(key: String) = all.list(key).map { Choice(it.text("id")!!, it.text("name").orEmpty(), it.text("phone")) }
        phone.lists(choices("stones"), if (all["customers"] is JsonArray) choices("customers") else null)
    }

    private suspend fun receive(s: JsonObject) {
        val id = s.text("id")!!
        val r = dao.job(id)
        news(r, s)?.let { tell(News(id, s.text("number").orEmpty(), it)) }
        if (r != null && (r.conflict || r.pending != null || r.revision == s.int("revision") && r.quoted == s.flag("quoted"))) return
        if (r != null && r.revision == s.int("revision")) {
            change(id) { it.copy(quoted = s.flag("quoted")) }
            return
        }
        val full = if (r == null || dao.unsent().none { it.id == id }) sheet("GET", "/$id", null) else null
        jobs.lock.withLock {
            val now = dao.job(id)
            when {
                now != null && dao.unsent().any { it.id == id } -> dao.update(
                    now.copy(send = false, conflict = true, status = s.text("status"), problem = Problem.OFFICE_CHANGED),
                )
                full != null -> store(id, now, full)
            }
        }
    }

    /** What is new about a job of the list, against what the phone knew. Nothing on the first list after signing in. */
    private suspend fun news(r: JobRow?, s: JsonObject): News.What? {
        val id = s.text("id")!!
        if (dao.setting(LISTED) == null) return null
        if (r == null) {
            val dropped = dao.setting(QUIET + id) != null // the operator just chose the office's version
            dao.drop(QUIET + id)
            return when {
                dropped || s.text("status") != "draft" -> null
                s.flag("sentBack") -> News.What.QUESTION
                s.text("createdById") == phone.state.value.person?.id -> null
                else -> News.What.NEW
            }
        }
        if (r.conflict || r.pending != null) return null
        return when {
            s.flag("quoted") && !r.quoted -> News.What.QUOTED
            s.text("status") == "cancelled" && r.status != "cancelled" -> News.What.CANCELLED
            s.flag("sentBack") && s.int("versionNo") != r.job.versionNo -> News.What.QUESTION
            else -> null
        }
    }

    // ---- a blocked phone

    private suspend fun blocked(action: String?): SyncResult {
        phone.blocked()
        return when (action) {
            "wipe" -> SyncResult.WIPE
            "recover" -> {
                val unsent = dao.unsent()
                for (r in unsent) {
                    phone.self("PUT", "/recovery/${r.id}", buildJsonObject {
                        put("sheetNumber", r.number)
                        put("content", buildJsonObject {
                            r.job.request().forEach { (k, v) -> put(k, v) }
                            put("prospectName", r.job.title.ifBlank { null })
                            put("siteText", r.job.place.ifBlank { null })
                            put("notes", r.job.notesWithAnswer.trim().ifEmpty { null })
                        })
                    })
                    for (p in dao.photosOf(r.id).filter { !it.sent }) phone.self("POST", "/recovery/${r.id}/photos", file = vault.readPhoto(p.id))
                }
                phone.self("POST", "/recovery-done", buildJsonObject { put("jobs", unsent.size) })
                SyncResult.WIPE
            }
            else -> SyncResult.WAITING // locked, encrypted, until the office decides
        }
    }

    companion object {
        private const val CREATE = "create"
        private const val UPDATE = "update"
        private const val SUBMIT = "submit"
        private const val MAX_PAGES = 20
        private const val LISTED = "listed"

        /** Before the id of a job whose next arrival is no news. */
        const val QUIET = "quiet:"

        /** Tells the office that the phone is empty. The secrets are gone, so this is the only chance: try a few times. */
        suspend fun report(farewell: suspend () -> Unit) {
            repeat(3) {
                try {
                    return farewell()
                } catch (e: Exception) {
                    delay(2_000L * (it + 1))
                }
            }
        }
    }
}
