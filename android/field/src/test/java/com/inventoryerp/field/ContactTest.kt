package com.inventoryerp.field

import com.inventoryerp.field.data.Clocks
import com.inventoryerp.field.data.Contact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestClocks(var wall: Long = 1_800_000_000_000, var running: Long = 5_000, var starts: Int = 3) : Clocks {
    override fun wall() = wall
    override fun running() = running
    override fun starts() = starts
    fun pass(ms: Long) { wall += ms; running += ms }
    fun restart(offFor: Long) { wall += offFor; running = 1_000; starts++ }
}

class ContactTest {
    private val day = Contact.DAY
    private val c = TestClocks()

    /** The phone's clock is two hours off; the days count in the server's time. */
    private val contact = Contact(c.wall - 7_200_000, c.wall, c.running, c.starts, 14)

    @Test
    fun `warns three days before and locks at the end, without a clock trick helping`() {
        c.pass(10 * day)
        assertFalse(contact.left(c).warn)
        c.pass(day)
        assertEquals(3, contact.left(c).days)
        assertTrue(contact.left(c).warn)
        c.wall -= 20 * day
        assertEquals("the phone's clock does not matter while it runs", 3, contact.left(c).days)
        c.pass(2 * day)
        assertEquals(1, contact.left(c).days)
        c.pass(day)
        assertTrue(contact.left(c).locked)
    }

    @Test
    fun `after a restart a clock set back is noticed`() {
        c.pass(5 * day)
        val seen = contact.copy(latest = contact.now(c).time)
        c.restart(day)
        assertEquals(8, seen.left(c).days)
        assertFalse(seen.left(c).locked)
        c.wall -= 4 * day
        assertTrue(seen.left(c).clockWrong)
        assertTrue(seen.left(c).locked)
        c.wall += 4 * day
        assertFalse("the right time opens it again", seen.left(c).locked)
        c.restart(9 * day)
        assertTrue(seen.left(c).locked)
    }
}
