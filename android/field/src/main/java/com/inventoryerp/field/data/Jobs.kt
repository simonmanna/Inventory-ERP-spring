package com.inventoryerp.field.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class PhoneLocked : Exception()
class JobClosed : Exception()

fun newId(): String = UUID.randomUUID().toString()

/** Everything the operator does to jobs on the phone. Saved here first, always; sending is [Sync]'s work. */
class Jobs(private val dao: FieldDao, private val vault: Vault, private val phone: Phone) {

    /** One change of the phone's data at a time, also against [Sync]. */
    val lock = Mutex()

    private fun now() = phone.clocks.wall()

    private suspend fun writable(id: String): JobRow {
        if (!phone.mayMeasure()) throw PhoneLocked()
        return dao.job(id)?.takeIf { it.open } ?: throw JobClosed()
    }

    suspend fun create(job: Job): String = lock.withLock {
        if (!phone.mayMeasure()) throw PhoneLocked()
        val id = newId()
        dao.insert(JobRow(id = id, content = "{}", edited = true, createdAt = now(), updatedAt = now()).with(job))
        id
    }

    suspend fun edit(id: String, change: (Job) -> Job) = lock.withLock {
        val r = writable(id)
        val next = change(r.job)
        if (next != r.job) dao.update(r.with(next).copy(edited = true, problem = null, updatedAt = now()))
    }

    /** Asks to send; the job does not change from here on. False when something is missing. */
    suspend fun send(id: String): Boolean = lock.withLock {
        val r = writable(id)
        if (r.job.missing().isNotEmpty()) return@withLock false
        dao.update(r.copy(send = true, problem = null, updatedAt = now()))
        true
    }

    /** Back to editing, as long as nothing went out. */
    suspend fun takeBack(id: String): Boolean = lock.withLock {
        val r = dao.job(id) ?: return@withLock false
        if (!r.send || r.pending != null) return@withLock false
        dao.update(r.copy(send = false, updatedAt = now()))
        true
    }

    /** A job the server never had. One it knows is the office's to cancel. */
    suspend fun delete(id: String) = lock.withLock {
        val r = dao.job(id) ?: return@withLock
        if (r.revision != null || r.pending != null || r.send) throw JobClosed()
        drop(id)
    }

    suspend fun addPhoto(id: String, jpeg: ByteArray) = lock.withLock {
        writable(id)
        val photo = PhotoRow(newId(), id, createdAt = now())
        vault.savePhoto(photo.id, jpeg) // the file first: a photo in the list always has its picture
        dao.insert(photo)
    }

    suspend fun deletePhoto(photo: PhotoRow) = lock.withLock {
        writable(photo.jobId)
        if (photo.sent) throw JobClosed()
        dao.deletePhoto(photo.id)
        vault.deletePhoto(photo.id)
    }

    /**
     * The operator's measurements as a new job of their own, when the office changed or took back the old one. Nothing the
     * office has is overwritten, and nothing measured here is lost.
     */
    suspend fun keepAsNew(id: String, remark: (String) -> String): String = lock.withLock {
        val r = dao.job(id)?.takeIf { it.conflict } ?: throw JobClosed()
        if (!phone.mayMeasure()) throw PhoneLocked()
        val was = r.job
        val fresh = newId()
        val note = listOf(was.notesWithAnswer, r.number?.let(remark).orEmpty()).filter { it.isNotBlank() }.joinToString("\n")
        dao.insert(
            JobRow(id = fresh, content = "{}", edited = true, createdAt = now(), updatedAt = now())
                .with(was.copy(customer = was.title, site = was.place, notes = note, linkedCustomer = null, partnerId = null, siteName = null, instructions = null, plannedDate = null,
                    versionNo = 1, question = null, askedBy = null, askedRows = emptyList(), answer = "")),
        )
        dao.movePhotos(id, fresh)
        dao.put(Setting(Sync.QUIET + id, "1"))
        drop(id) // the office's version comes back with the next list
        fresh
    }

    /** Drop what was measured here for a job the office changed. The caller asked the operator first. */
    suspend fun useOffice(id: String) = lock.withLock {
        dao.job(id)?.takeIf { it.conflict } ?: throw JobClosed()
        dao.put(Setting(Sync.QUIET + id, "1"))
        drop(id)
    }

    private suspend fun drop(id: String) {
        dao.photosOf(id).forEach { vault.deletePhoto(it.id) }
        dao.deletePhotosOf(id)
        dao.deleteJob(id)
    }
}
