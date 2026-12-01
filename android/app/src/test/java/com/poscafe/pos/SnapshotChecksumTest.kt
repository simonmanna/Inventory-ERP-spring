package com.poscafe.pos

import com.poscafe.pos.data.repo.SnapshotChecksum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-S083 C5: a snapshot page is verified against the exact bytes of its `rows`. */
class SnapshotChecksumTest {

    @Test
    fun `the raw top-level value is taken, never a nested one`() {
        val body = """{"meta":{"rows":[9]},"note":"a \"rows\": trap","rows":[{"id":"a","q":1.50}],"hasMore":false}"""
        assertEquals("""[{"id":"a","q":1.50}]""", SnapshotChecksum.rawTopLevelValue(body, "rows"))
        assertEquals("false", SnapshotChecksum.rawTopLevelValue(body, "hasMore"))
        assertNull(SnapshotChecksum.rawTopLevelValue(body, "missing"))
    }

    @Test
    fun `a page verifies against the sha256 of its raw rows`() {
        val rows = """[{"id":"p1","salesPrice":1500.000000}]"""
        val sum = SnapshotChecksum.sha256Hex(rows)
        val body = """{"snapshotId":"s","scope":"products","after":"","rows":$rows,"nextAfter":null,"hasMore":false,"pageChecksum":"$sum"}"""
        assertTrue(SnapshotChecksum.verifyPage(body, sum))
        assertFalse("re-serialised numbers would not match", SnapshotChecksum.verifyPage(body.replace("1500.000000", "1500.0"), sum))
    }

    @Test
    fun `sha256 and the scope checksum match the server's definitions`() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", SnapshotChecksum.sha256Hex(""))
        assertEquals(SnapshotChecksum.sha256Hex("a,b"), SnapshotChecksum.scopeChecksum(listOf("a", "b")))
    }
}
