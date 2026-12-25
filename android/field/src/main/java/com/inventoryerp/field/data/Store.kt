package com.inventoryerp.field.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/** A job on this phone, and how far the server knows it. */
@Entity(tableName = "job")
data class JobRow(
    @PrimaryKey val id: String,
    /** [Job] as JSON. */
    val content: String,
    val number: String? = null,
    /** The server's revision this content started from; null while the server does not know the job. */
    val revision: Int? = null,
    /** `draft`, `submitted` or `cancelled` on the server; null while it does not know the job. */
    val status: String? = null,
    val quoted: Boolean = false,
    /** Changed here since the server last had it. */
    val edited: Boolean = false,
    /** The operator asked to send it. While true the content does not change. */
    val send: Boolean = false,
    /** A request that went out without an answer: `create`, `update` or `submit`. Its outcome is asked before anything else. */
    val pending: String? = null,
    /** What stopped it: a code of [Problem], or the server's own words. */
    val problem: String? = null,
    /** The office's version and this one differ; only the operator may decide. */
    val conflict: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
) {
    val job: Job get() = json.decodeFromString(Job.serializer(), content)
    val open: Boolean get() = !send && !conflict && pending == null && (status == null || status == "draft")
    fun with(job: Job) = copy(content = json.encodeToString(Job.serializer(), job))
}

@Entity(tableName = "photo")
data class PhotoRow(@PrimaryKey val id: String, @ColumnInfo(index = true) val jobId: String, val sent: Boolean = false, val createdAt: Long)

@Entity(tableName = "setting")
data class Setting(@PrimaryKey val key: String, val value: String)

object Problem {
    const val OFFICE_CHANGED = "office_changed"
    const val NOT_YOURS = "not_yours"
    const val NOT_ALLOWED = "not_allowed"
}

@Dao
interface FieldDao {
    @Query("SELECT * FROM job ORDER BY updatedAt DESC, id") fun jobs(): Flow<List<JobRow>>
    @Query("SELECT * FROM job ORDER BY createdAt, id") suspend fun allJobs(): List<JobRow>
    @Query("SELECT * FROM job WHERE id = :id") suspend fun job(id: String): JobRow?
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(job: JobRow)
    @Update suspend fun update(job: JobRow): Int
    @Query("DELETE FROM job WHERE id = :id") suspend fun deleteJob(id: String)

    @Query("SELECT * FROM photo ORDER BY createdAt, id") fun photos(): Flow<List<PhotoRow>>
    @Query("SELECT * FROM photo WHERE jobId = :jobId ORDER BY createdAt, id") suspend fun photosOf(jobId: String): List<PhotoRow>
    @Insert suspend fun insert(photo: PhotoRow)
    @Query("UPDATE photo SET sent = 1 WHERE id = :id") suspend fun photoSent(id: String)
    @Query("UPDATE photo SET jobId = :to WHERE jobId = :from AND sent = 0") suspend fun movePhotos(from: String, to: String)
    @Query("DELETE FROM photo WHERE id = :id") suspend fun deletePhoto(id: String)
    @Query("DELETE FROM photo WHERE jobId = :jobId") suspend fun deletePhotosOf(jobId: String)

    /** Jobs with anything the server does not have. */
    @Query(
        "SELECT * FROM job WHERE edited = 1 OR send = 1 OR pending IS NOT NULL OR id IN (SELECT jobId FROM photo WHERE sent = 0)" +
            " ORDER BY createdAt, id",
    )
    suspend fun unsent(): List<JobRow>

    @Query("SELECT value FROM setting WHERE `key` = :key") suspend fun setting(key: String): String?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(s: Setting)
    @Query("DELETE FROM setting WHERE `key` = :key") suspend fun drop(key: String)
}

/** A screen that still looks at a list while the phone is being emptied just stops seeing it. */
fun <T> Flow<T>.untilClosed(): Flow<T> = catch { if (it !is IllegalStateException) throw it }

@Database(entities = [JobRow::class, PhotoRow::class, Setting::class], version = 1)
abstract class FieldDatabase : RoomDatabase() {
    abstract fun dao(): FieldDao

    companion object {
        const val FILE = "field.db"

        /** Always encrypted: there is no way to open it without a key. */
        fun open(context: Context, key: ByteArray): FieldDatabase {
            System.loadLibrary("sqlcipher")
            return build(context, SupportOpenHelperFactory(key))
        }

        fun build(context: Context, factory: SupportSQLiteOpenHelper.Factory): FieldDatabase =
            Room.databaseBuilder(context, FieldDatabase::class.java, FILE).openHelperFactory(factory).build()
    }
}
