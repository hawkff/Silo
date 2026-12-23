package xyz.serenitty.silo.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FirewallTest {
    @Test
    fun rulesCountOnlyUntilTheNextRestart() {
        val rules = Firewall.Rules(setOf(1010095, 1010096), setOf(1010097))
        assertEquals(rules, Firewall.Rules.parse(rules.save(7), 7))
        assertNull(Firewall.Rules.parse(rules.save(7), 8))
        val none = Firewall.Rules(emptySet(), emptySet())
        assertEquals(none, Firewall.Rules.parse(none.save(7), 7))
        assertNull(Firewall.Rules.parse("", 7))
        assertNull(Firewall.Rules.parse(null, 0))
    }
}
