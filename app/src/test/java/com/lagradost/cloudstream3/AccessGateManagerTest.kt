package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.account.AccessGateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class AccessGateManagerTest {

    @Test
    fun `normalizes whitespace and case cleanly`() {
        assertEquals("ALPHA BETA 12", AccessGateManager.normalizeInput("  alpha   beta\t12  "))
        assertEquals("", AccessGateManager.normalizeInput("   \n  "))
    }

    @Test
    fun `rejects empty and wrong keys`() {
        assertFalse(AccessGateManager.verifyKeyMaterial(""))
        assertFalse(AccessGateManager.verifyKeyMaterial("   "))
        assertFalse(AccessGateManager.verifyKeyMaterial("WRONG KEY"))
        assertFalse(AccessGateManager.verifyKeyMaterial("SAMPLE KEY 91"))
    }

    @Test
    fun `deadline matches 2 months window end`() {
        val expectedMs = Instant.parse("2027-02-20T23:59:59Z").toEpochMilli()
        assertEquals(expectedMs, AccessGateManager.deadlineEpochMs())
        assertTrue(expectedMs > Instant.parse("2026-12-20T00:00:00Z").toEpochMilli())
        assertTrue(expectedMs < Instant.parse("2027-02-22T00:00:00Z").toEpochMilli())
    }

    @Test
    fun `effectiveTimeMs takes monotonic max to resist clock rollback`() {
        val oldClock = 1_797_700_000_000L
        val lastSeen = 1_803_200_000_000L
        val networkNow = 1_803_300_000_000L

        assertEquals(lastSeen, AccessGateManager.effectiveTimeMs(oldClock, lastSeen, null))
        assertEquals(networkNow, AccessGateManager.effectiveTimeMs(oldClock, lastSeen, networkNow))
        assertEquals(networkNow, AccessGateManager.effectiveTimeMs(networkNow, lastSeen, oldClock))
    }
}
