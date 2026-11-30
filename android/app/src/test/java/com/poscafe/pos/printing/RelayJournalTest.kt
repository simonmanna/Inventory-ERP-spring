package com.poscafe.pos.printing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADR-S096 C1: a job printed once is remembered, so a lost ack never makes the relay print it twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RelayJournalTest {

    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("relay-journal-test", Context.MODE_PRIVATE)

    @Before
    fun clear() {
        prefs.edit().clear().commit()
    }

    @Test
    fun remembersPrintedJobsAcrossInstances() {
        RelayJournal(prefs).record("job-1")
        val reopened = RelayJournal(prefs)
        assertTrue(reopened.printed("job-1"))
        assertFalse(reopened.printed("job-2"))
    }

    @Test
    fun boundedKeepsTheNewest() {
        val journal = RelayJournal(prefs, capacity = 3)
        listOf("a", "b", "c", "d").forEach(journal::record)
        assertFalse(journal.printed("a"))
        assertTrue(journal.printed("b"))
        assertTrue(journal.printed("d"))
    }

    @Test
    fun recordingTwiceKeepsOneEntry() {
        val journal = RelayJournal(prefs, capacity = 2)
        journal.record("x")
        journal.record("x")
        journal.record("y")
        assertTrue(journal.printed("x"))
        assertTrue(journal.printed("y"))
    }
}
