package com.poscafe.pos.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The camera sells a label once each time it is shown, and the label the phone points at when several are in view. */
class CameraScanTest {

    private val cola = "5449000000996"
    private val beer = "6161101600408"

    /** Feed [code] alone in every frame from [from] to [to], 33 ms apart (about 30 frames a second). */
    private fun CameraScanGate.hold(code: String, from: Long, to: Long): List<String> {
        val scans = ArrayList<String>()
        var t = from
        while (t <= to) {
            frame(listOf(code), code, t)?.let(scans::add)
            t += 33
        }
        return scans
    }

    @Test
    fun `a label held in view is sold once, however long it is held`() {
        val gate = CameraScanGate()
        assertEquals(listOf(cola), gate.hold(cola, from = 10_000, to = 16_000))
    }

    @Test
    fun `the same label shown again after it left the picture is a second scan`() {
        val gate = CameraScanGate()
        assertEquals(listOf(cola), gate.hold(cola, from = 0, to = 2_000))
        // Out of the picture for the hold time, then shown again.
        assertEquals(listOf(cola), gate.hold(cola, from = 2_000 + CameraScanGate.DEFAULT_HOLD_MS, to = 5_000))
    }

    @Test
    fun `the same label is not read again when it left the picture only for a moment`() {
        val gate = CameraScanGate()
        gate.hold(cola, from = 0, to = 1_000)
        assertNull("a shaky hand loses the label for a few frames", gate.frame(listOf(cola), cola, 1_000 + 400))
        assertEquals(emptyList<String>(), gate.hold(cola, from = 1_400, to = 4_000))
    }

    @Test
    fun `another label right after a scan waits until the phone has settled`() {
        val gate = CameraScanGate()
        assertEquals(cola, gate.frame(listOf(cola), cola, 0))
        assertNull(gate.frame(listOf(beer), beer, 300))
        assertEquals(beer, gate.frame(listOf(beer), beer, CameraScanGate.DEFAULT_SETTLE_MS))
    }

    @Test
    fun `two labels in view are each sold once, whichever the phone points at`() {
        val gate = CameraScanGate()
        val scans = ArrayList<String>()
        var t = 0L
        // The aim flips between the two on every frame for five seconds.
        while (t <= 5_000) {
            val aimed = if ((t / 33) % 2 == 0L) cola else beer
            gate.frame(listOf(cola, beer), aimed, t)?.let(scans::add)
            t += 33
        }
        assertEquals(listOf(cola, beer), scans)
    }

    @Test
    fun `a label that stays in the picture beside the aimed one is still in view`() {
        val gate = CameraScanGate()
        assertEquals(cola, gate.frame(listOf(cola), cola, 0))
        // The phone moves to the beer; the cola stays at the edge of the picture for three seconds.
        var t = 700L
        val scans = ArrayList<String>()
        while (t <= 3_700) {
            gate.frame(listOf(cola, beer), beer, t)?.let(scans::add)
            t += 33
        }
        assertEquals(listOf(beer), scans)
        assertNull("the cola never left the picture", gate.frame(listOf(cola, beer), cola, t))
    }

    @Test
    fun `an empty frame and a blank code are no scan`() {
        val gate = CameraScanGate()
        assertNull(gate.frame(emptyList(), null, 0))
        assertNull(gate.frame(listOf("  "), "  ", 10))
    }

    @Test
    fun `a typed code keeps the camera from reading its label at once`() {
        val gate = CameraScanGate()
        gate.note(cola, 1_000)
        assertNull(gate.frame(listOf(cola), cola, 1_200))
        assertNull("and another label waits for the phone to settle", gate.frame(listOf(beer), beer, 1_300))
    }

    @Test
    fun `reset forgets what was taken`() {
        val gate = CameraScanGate()
        gate.frame(listOf(cola), cola, 0)
        gate.reset()
        assertEquals(cola, gate.frame(listOf(cola), cola, 100))
    }

    // ---- which of several labels ----

    @Test
    fun `one code in the picture is taken wherever it is`() {
        val edge = SeenCode(cola, centerX = 20f, centerY = 1_250f)
        assertEquals(edge, ScanAim.pick(listOf(edge), width = 720, height = 1_280))
    }

    @Test
    fun `of several codes the one nearest the window is taken`() {
        val left = SeenCode("LEFT", centerX = 90f, centerY = 600f)
        val inWindow = SeenCode("MIDDLE", centerX = 370f, centerY = 590f)
        val below = SeenCode("BELOW", centerX = 360f, centerY = 1_100f)
        // The reader lists them in no useful order.
        assertEquals(inWindow, ScanAim.pick(listOf(left, below, inWindow), width = 720, height = 1_280))
        assertEquals(inWindow, ScanAim.pick(listOf(inWindow, left, below), width = 720, height = 1_280))
    }

    @Test
    fun `the window is above the middle of the picture`() {
        val above = SeenCode("ABOVE", centerX = 360f, centerY = 500f) // 39 % down
        val under = SeenCode("UNDER", centerX = 360f, centerY = 700f) // 55 % down
        assertEquals(above, ScanAim.pick(listOf(under, above), width = 720, height = 1_280))
    }

    @Test
    fun `a code without a box loses to one with a box`() {
        val boxed = SeenCode("BOXED", centerX = 700f, centerY = 1_200f)
        assertEquals(boxed, ScanAim.pick(listOf(SeenCode("NOBOX"), boxed), width = 720, height = 1_280))
    }

    @Test
    fun `codes without boxes fall back to the first, and nothing gives nothing`() {
        assertEquals("A", ScanAim.pick(listOf(SeenCode("A"), SeenCode("B")), width = 720, height = 1_280)?.value)
        assertEquals("B", ScanAim.pick(listOf(SeenCode(" "), SeenCode("B")), width = 720, height = 1_280)?.value)
        assertNull(ScanAim.pick(emptyList(), width = 720, height = 1_280))
        assertNull(ScanAim.pick(listOf(SeenCode("")), width = 720, height = 1_280))
    }
}
