package xyz.serenitty.silo.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FirewallTest {
    @Test
    fun rulesCountOnlyUntilTheNextRestart() {
        assertEquals(setOf(1010095, 1010096), Firewall.parseApplied("7:1010095,1010096", 7))
        assertEquals(emptySet<Int>(), Firewall.parseApplied("7:", 7))
        assertNull(Firewall.parseApplied("7:1010095", 8))
        assertNull(Firewall.parseApplied(null, 0))
    }
}
