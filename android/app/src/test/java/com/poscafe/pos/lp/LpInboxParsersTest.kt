package com.poscafe.pos.lp

import com.poscafe.pos.data.lp.LpInboxParsers
import com.poscafe.pos.ui.screens.dashboardApps
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI-2 manager inbox: the case list parses leniently, orders critical and overdue first, and the tile needs lp:investigate. */
class LpInboxParsersTest {

    private val body = Json.parseToJsonElement(
        """
        {"data":[
          {"id":"w","caseNumber":"LP-000002","title":"Bar variance","severity":"warning","state":"open","businessDate":"2026-12-01","dueAt":"2000-01-01T00:00:00Z","acknowledgedAt":null},
          {"id":"c","caseNumber":"LP-000003","title":"Voids","severity":"critical","state":"open","businessDate":"2026-12-01","subjectName":"Ann","futureField":1},
          {"caseNumber":"no id"},
          {"id":"w2","caseNumber":"LP-000004","title":"Later","severity":"warning","state":"open","businessDate":"2026-12-01","dueAt":"2999-01-01T00:00:00Z"}
        ],"meta":{"page":1}}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun parsesAndOrders() {
        val cases = LpInboxParsers.cases(body)
        assertEquals(listOf("c", "w", "w2"), cases.map { it.id })
        assertEquals("Ann", cases[0].subjectName)
        assertTrue(cases[1].overdue(Instant.parse("2026-12-01T00:00:00Z")))
        assertFalse(cases[2].overdue(Instant.parse("2026-12-01T00:00:00Z")))
    }

    @Test
    fun emptyOrOddBody() {
        assertTrue(LpInboxParsers.cases(Json.parseToJsonElement("{}").jsonObject).isEmpty())
    }

    @Test
    fun tileNeedsInvestigateAndAServer() {
        assertTrue(dashboardApps(setOf("lp:investigate"), standalone = false, isRetail = false).any { it.id == "lp-inbox" })
        assertFalse(dashboardApps(setOf("lp:view"), standalone = false, isRetail = false).any { it.id == "lp-inbox" })
        assertFalse(dashboardApps(setOf("lp:investigate"), standalone = true, isRetail = false).any { it.id == "lp-inbox" })
    }
}
