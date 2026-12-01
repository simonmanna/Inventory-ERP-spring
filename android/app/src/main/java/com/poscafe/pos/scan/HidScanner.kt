package com.poscafe.pos.scan

import android.view.KeyEvent

/**
 * Global keyboard-wedge scanner capture. The activity offers every key event to [onKeyEvent] before the UI sees it;
 * a fast burst ending in Enter/Tab is taken as a scan and handed to the screen that [register]ed for scans (the POS
 * terminal, the Barcode app) — even when no search field has focus. Events are never touched when no screen listens
 * or when a text field is focused (the caller says so), so typing into a field works as always.
 *
 * When no field has focus, printable keys would go nowhere, so they are buffered and consumed; Enter/Tab pass through
 * unless they close a scan (so Enter still activates a focused button).
 */
object HidScanner {

    private val buffer = HidScanBuffer()
    private val listeners = ArrayDeque<(String) -> Unit>()
    private var swallowUpOf: Int? = null

    /** Route scans to [listener] until the returned handle is called (the newest registration wins). */
    fun register(listener: (String) -> Unit): () -> Unit {
        synchronized(listeners) { listeners.addLast(listener) }
        return { synchronized(listeners) { listeners.remove(listener) } }
    }

    private fun current(): ((String) -> Unit)? = synchronized(listeners) { listeners.lastOrNull() }

    /**
     * @param textFieldFocused a text field is taking input: pass everything through untouched
     * @return true when the event was consumed (part of a scan)
     */
    fun onKeyEvent(event: KeyEvent, textFieldFocused: Boolean): Boolean {
        val listener = current()
        if (listener == null || textFieldFocused) {
            buffer.reset()
            swallowUpOf = null
            return false
        }
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            if (swallowUpOf == code) {
                swallowUpOf = null
                return true
            }
            return isPrintable(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (isTerminator(code)) {
            val scanned = buffer.onTerminator(event.eventTime) ?: return false
            swallowUpOf = code
            listener(scanned)
            return true
        }
        if (isPrintable(event)) {
            buffer.onChar(event.getUnicodeChar(event.metaState).toChar(), event.eventTime)
            return true
        }
        return false
    }

    fun isTerminator(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || keyCode == KeyEvent.KEYCODE_TAB

    private fun isPrintable(event: KeyEvent): Boolean {
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        val u = event.getUnicodeChar(event.metaState)
        return u > 0 && !Character.isISOControl(u)
    }
}
