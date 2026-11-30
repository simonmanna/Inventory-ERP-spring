package com.poscafe.pos.printing

import android.content.SharedPreferences

/**
 * ADR-S096 C1: the ids of the print jobs this device has physically printed. If the ack for a printed job was lost and
 * the job comes back, it is acked without printing again. Bounded (oldest dropped) — a job only comes back while its
 * lease is short-lived, so the recent few hundred are enough.
 */
class RelayJournal(private val prefs: SharedPreferences, private val capacity: Int = 500) {

    @Synchronized
    fun printed(jobId: String): Boolean = ids().contains(jobId)

    /** Record before acking: written synchronously so a crash right after printing still remembers it. */
    @Synchronized
    fun record(jobId: String) {
        val list = ids().filter { it != jobId }.toMutableList()
        list.add(jobId)
        while (list.size > capacity) list.removeAt(0)
        prefs.edit().putString(KEY, list.joinToString(",")).commit()
    }

    private fun ids(): List<String> =
        prefs.getString(KEY, null)?.split(',')?.filter { it.isNotBlank() } ?: emptyList()

    private companion object {
        const val KEY = "printedJobIds"
    }
}
