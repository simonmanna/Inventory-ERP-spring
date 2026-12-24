package com.poscafe.pos

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.poscafe.pos.data.local.PosDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Upgrades a v2 database through every migration to the current version and
 * checks the result matches the exported schema. With the destructive fallback
 * gone, a missing or wrong migration fails here instead of on a till.
 * (No 1.json was exported, so v1 cannot be created.)
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), PosDatabase::class.java)

    @Test
    fun migrateV2ToLatest() {
        helper.createDatabase(DB, 2).apply {
            execSQL(
                "INSERT INTO op_queue (opId, deviceSeq, type, actorUserId, occurredAt, payloadJson, status, attempts, lastError) " +
                    "VALUES ('op-1', 1, 'sale.checkout', 'u1', 0, '{}', 'queued', 0, NULL)",
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(
            DB, LATEST, true, *PosDatabase.ALL_MIGRATIONS,
        )
        // Unsynced sales survive the upgrade.
        db.query("SELECT COUNT(*) FROM op_queue WHERE status = 'queued'").use { c ->
            c.moveToFirst()
            check(c.getInt(0) == 1) { "queued op lost in migration" }
        }
    }

    /** ADR-S083 O6: an op an older build re-keyed gets a fresh sequence above everything queued; others keep theirs. */
    @Test
    fun migrate14To15RenumbersReKeyedOps() {
        helper.createDatabase(DB, 14).apply {
            execSQL("INSERT INTO op_queue (opId, deviceSeq, type, actorUserId, occurredAt, payloadJson, status, attempts, lastError, wireOpId, rejectedStatus) VALUES ('a', 1, 'sale.checkout', 'u', 0, '{}', 'queued', 1, NULL, 'a-2', NULL)")
            execSQL("INSERT INTO op_queue (opId, deviceSeq, type, actorUserId, occurredAt, payloadJson, status, attempts, lastError, wireOpId, rejectedStatus) VALUES ('b', 2, 'sale.checkout', 'u', 0, '{}', 'queued', 0, NULL, NULL, NULL)")
            close()
        }
        val db = helper.runMigrationsAndValidate(DB, 15, true, PosDatabase.MIGRATION_14_15)
        db.query("SELECT opId, deviceSeq, retryable, nextAttemptAt FROM op_queue ORDER BY opId").use { c ->
            c.moveToFirst(); check(c.getString(0) == "a" && c.getLong(1) == 3L) { "re-keyed op not renumbered" }
            check(c.getInt(2) == 0 && c.getLong(3) == 0L)
            c.moveToNext(); check(c.getString(0) == "b" && c.getLong(1) == 2L) { "plain op renumbered" }
        }
    }

    private companion object {
        const val DB = "migration-test.db"
        const val LATEST = 17
    }
}
