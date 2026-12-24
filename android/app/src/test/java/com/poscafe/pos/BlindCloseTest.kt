package com.poscafe.pos

import com.poscafe.pos.data.repo.BlindClose
import com.poscafe.pos.data.repo.BlindClose.Hidden
import com.poscafe.pos.ui.screens.CloseNeeds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Blind session closing: the till hides what the server hides (`CashSessionService.blindFor`). */
class BlindCloseTest {
    private fun hidden(caps: String?, open: Boolean = true, approver: Boolean = false) = BlindClose.hiddenFor(caps, open, approver)

    @Test fun `switched on, a cashier sees neither the cash nor the sales of the open shift`() {
        assertEquals(Hidden(cash = true, sales = true), hidden("""{"blindClose":true,"blindSales":true}"""))
        // a server that does not name blindSales yet
        assertEquals(Hidden(cash = true, sales = true), hidden("""{"blindClose":true}"""))
    }

    @Test fun `the company can show the sales and still hide the cash`() {
        assertEquals(Hidden(cash = true, sales = false), hidden("""{"blindClose":true,"blindSales":false}"""))
    }

    @Test fun `switched off, unknown or a till without a server hides nothing`() {
        assertEquals(Hidden(), hidden("""{"blindClose":false,"blindSales":true}"""))
        assertEquals(Hidden(), hidden(null))
        assertEquals(Hidden(), hidden("not json"))
    }

    @Test fun `a supervisor and a closed shift are never blind`() {
        assertEquals(Hidden(), hidden("""{"blindClose":true}""", approver = true))
        assertEquals(Hidden(), hidden("""{"blindClose":true}""", open = false))
    }

    @Test fun `a blind close asks for the reason and the manager only when they are missing`() {
        assertFalse(CloseNeeds(reason = false, manager = false).unmet("", ""))
        assertTrue(CloseNeeds(reason = true, manager = false).unmet(" ", ""))
        assertFalse(CloseNeeds(reason = true, manager = false).unmet("Change given twice", ""))
        assertTrue(CloseNeeds(reason = true, manager = true).unmet("Change given twice", "12"))
        assertFalse(CloseNeeds(reason = true, manager = true).unmet("Change given twice", "1234"))
    }
}
