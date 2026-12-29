package com.poscafe.pos.scan

/**
 * One code the camera found in a frame. [centerX] and [centerY] are the middle of its box in the upright picture
 * (null when the reader gave no box).
 */
data class SeenCode(val value: String, val centerX: Float? = null, val centerY: Float? = null)

/**
 * Which of several codes in the picture the cashier means: the one nearest the middle of the viewfinder window.
 *
 * A shelf or a counter shows more than one label at a time, and the reader lists them in no useful order. Taking
 * "the first" sells whatever bottle stands beside the one the phone points at. With one code in the picture that code
 * is taken wherever it is, so a label at the edge of the window still reads.
 *
 * Pure, so it is unit-tested on the JVM; the scanner dialog feeds it what the reader found.
 */
object ScanAim {

    /** The window is drawn a little above the middle of the screen. */
    const val AIM_X = 0.5f
    const val AIM_Y = 0.45f

    /**
     * @param width width of the upright picture the boxes are measured in
     * @param height its height
     * @return the code to take, or null when the frame holds none
     */
    fun pick(codes: List<SeenCode>, width: Int, height: Int): SeenCode? {
        val usable = codes.filter { it.value.isNotBlank() }
        if (usable.size <= 1 || width <= 0 || height <= 0) return usable.firstOrNull()
        return usable.minByOrNull { distance(it, width, height) }
    }

    /** Squared distance from the aim point, each axis as a share of the picture; a code without a box comes last. */
    private fun distance(code: SeenCode, width: Int, height: Int): Float {
        val x = code.centerX ?: return Float.MAX_VALUE
        val y = code.centerY ?: return Float.MAX_VALUE
        val dx = x / width - AIM_X
        val dy = y / height - AIM_Y
        return dx * dx + dy * dy
    }
}

/**
 * Turns the camera's stream of detections into scans: one scan for a label each time it comes into view.
 *
 * The camera reads the same label many times a second. A code is taken once and then ignored for as long as the
 * camera keeps seeing it, plus [holdMs]: to sell a second bottle of the same kind the cashier takes the phone away
 * and shows the label again (or types the quantity). A label held in view is therefore never sold twice.
 *
 * Right after a scan every other code is ignored for [settleMs], because the phone is still moving off the label it
 * has just read and would pick up its neighbour.
 *
 * Pure (time is passed in), so it is unit-tested on the JVM.
 */
class CameraScanGate(private val holdMs: Long = DEFAULT_HOLD_MS, private val settleMs: Long = DEFAULT_SETTLE_MS) {

    /** Code → when the camera last saw it. Only codes already taken are kept. */
    private val taken = HashMap<String, Long>()
    private var lastScanAt: Long? = null

    /**
     * One frame at [atMs].
     *
     * @param inView every code the camera sees in this frame: each one already taken stays "in view"
     * @param aimed the code the cashier points at ([ScanAim.pick]), or null for an empty frame
     * @return [aimed] when it is a new scan, else null
     */
    fun frame(inView: Collection<String>, aimed: String?, atMs: Long): String? {
        taken.entries.removeAll { atMs - it.value >= holdMs }
        for (raw in inView) {
            val seen = raw.trim()
            if (seen in taken) taken[seen] = atMs
        }
        val code = aimed?.trim().orEmpty()
        if (code.isEmpty() || code in taken) return null
        if (lastScanAt?.let { atMs - it < settleMs } == true) return null
        note(code, atMs)
        return code
    }

    /** A code that became a scan by another way (typed by hand): the camera does not read its label again at once. */
    fun note(code: String, atMs: Long) {
        val c = code.trim()
        if (c.isEmpty()) return
        taken[c] = atMs
        lastScanAt = atMs
    }

    fun reset() {
        taken.clear()
        lastScanAt = null
    }

    companion object {
        const val DEFAULT_HOLD_MS = 1_500L
        const val DEFAULT_SETTLE_MS = 600L
    }
}
