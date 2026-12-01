package com.poscafe.pos.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A wedge scanner's fast burst + Enter is a scan; a person typing is not. */
class HidScanBufferTest {

    private fun HidScanBuffer.type(text: String, start: Long, gapMs: Long): Long {
        var t = start
        text.forEach { onChar(it, t); t += gapMs }
        return t - gapMs
    }

    @Test
    fun `a fast burst closed by Enter is a scan`() {
        val b = HidScanBuffer()
        val last = b.type("5012345678900", start = 1_000, gapMs = 8)
        assertTrue(b.inBurst(last + 10))
        assertEquals("5012345678900", b.onTerminator(last + 10))
        assertEquals("cleared after the scan", "", b.pending)
    }

    @Test
    fun `characters exactly 50 ms apart still belong to the burst`() {
        val b = HidScanBuffer()
        val last = b.type("ABCD", start = 0, gapMs = 50)
        assertEquals("ABCD", b.onTerminator(last + 50))
    }

    @Test
    fun `slow typing is not a scan`() {
        val b = HidScanBuffer()
        val last = b.type("1234", start = 0, gapMs = 120)
        assertNull(b.onTerminator(last + 20))
    }

    @Test
    fun `a burst shorter than four characters is not a scan`() {
        val b = HidScanBuffer()
        val last = b.type("123", start = 0, gapMs = 5)
        assertNull(b.onTerminator(last + 5))
    }

    @Test
    fun `an Enter long after the burst is not a scan`() {
        val b = HidScanBuffer()
        val last = b.type("12345678", start = 0, gapMs = 5)
        assertFalse(b.inBurst(last + 51))
        assertNull(b.onTerminator(last + 51))
    }

    @Test
    fun `a pause starts a new burst, so stray keys before a scan are dropped`() {
        val b = HidScanBuffer()
        b.onChar('x', 0)
        b.onChar('y', 30)
        val last = b.type("4006381333931", start = 500, gapMs = 4)
        assertEquals("4006381333931", b.onTerminator(last + 4))
    }

    @Test
    fun `a lone Enter is not a scan`() {
        assertNull(HidScanBuffer().onTerminator(1_000))
    }

    @Test
    fun `thresholds are configurable`() {
        val b = HidScanBuffer(maxGapMs = 20, minLength = 6)
        val last = b.type("12345", start = 0, gapMs = 10)
        assertNull("5 < 6 characters", b.onTerminator(last + 10))
        val last2 = b.type("123456", start = 1_000, gapMs = 25)
        assertNull("25 ms > 20 ms gaps", b.onTerminator(last2 + 5))
    }
}
