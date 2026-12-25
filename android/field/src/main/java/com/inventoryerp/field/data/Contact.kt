package com.inventoryerp.field.data

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.serialization.Serializable

/** The clocks of the phone; replaced in tests. */
interface Clocks {
    /** What the phone shows; a person can change it. */
    fun wall(): Long

    /** Time since the phone started; nobody can change it. */
    fun running(): Long

    /** Counts the starts of the phone. */
    fun starts(): Int
}

class PhoneClocks(private val context: Context) : Clocks {
    override fun wall() = System.currentTimeMillis()
    override fun running() = SystemClock.elapsedRealtime()
    override fun starts() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
}

/** The last time the server answered this phone's session, in the server's time, with the phone's clocks at that moment. */
@Serializable
data class Contact(val server: Long, val wall: Long, val running: Long, val starts: Int, val days: Int, val latest: Long = server) {

    data class Now(val time: Long, val clockWrong: Boolean)

    /**
     * The server's time as far as the phone can tell. Until the phone restarts it is counted, whatever the phone's clock is
     * set to. After a restart only that clock is left, and it may not go back behind a time that was already reached.
     */
    fun now(c: Clocks): Now {
        if (c.starts() == starts && c.running() >= running) return Now(server + (c.running() - running), false)
        val shown = c.wall() + (server - wall)
        return Now(maxOf(shown, latest), shown < latest - TOLERANCE)
    }

    fun left(c: Clocks): Left {
        val n = now(c)
        val ms = server + days * DAY - n.time
        return when {
            n.clockWrong -> Left(0, locked = true, clockWrong = true)
            ms <= 0 -> Left(0, locked = true, clockWrong = false)
            else -> Left(((ms + DAY - 1) / DAY).toInt(), locked = false, clockWrong = false)
        }
    }

    /** [days] is rounded up: 1 means the last day. */
    data class Left(val days: Int, val locked: Boolean, val clockWrong: Boolean) {
        val warn: Boolean get() = !locked && days <= WARN_DAYS
    }

    companion object {
        const val DAY = 86_400_000L
        const val WARN_DAYS = 3
        private const val TOLERANCE = 3_600_000L
        const val DEFAULT_DAYS = 14
    }
}
