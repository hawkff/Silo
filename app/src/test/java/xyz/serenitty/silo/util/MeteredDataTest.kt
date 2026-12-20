package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeteredDataTest {
    @Test
    fun togglingOneAppPreservesOtherRestrictionsAndSkipsRedundantWrites() {
        var blocked = listOf("org.example.one")
        var writes = 0
        fun change(value: Boolean) = updateMeteredPackages("org.example.two", value, { blocked }, { false }) {
            writes++
            blocked = it
            emptyList()
        }
        assertTrue(change(true))
        assertTrue(change(true))
        assertEquals(listOf("org.example.one", "org.example.two"), blocked)
        assertTrue(change(false))
        assertEquals(listOf("org.example.one"), blocked)
        assertEquals(2, writes)
    }

    @Test
    fun hiddenPackagesAreNotLostDuringAnotherAppsUpdate() {
        val frozen = "org.example.frozen"
        val blocked = listOf(frozen)
        assertFalse(updateMeteredPackages("org.example.other", true, { blocked }, { it == frozen }) {
            error("Must not replace a list containing a frozen app")
        })
        assertFalse(updateMeteredPackages(frozen, true, { emptyList() }, { true }) {
            error("Must not add a frozen app")
        })
    }

    @Test
    fun refusalOrWrongReadbackCannotReportSuccess() {
        val previous = listOf("org.example.one")
        var blocked = previous
        assertFalse(updateMeteredPackages("org.example.two", true, { blocked }, { false }) { emptyList() })
        assertFalse(updateMeteredPackages("org.example.two", true, { blocked }, { false }) { requested ->
            blocked = if (requested == previous) previous else requested - previous
            requested - blocked
        })
        assertEquals(previous, blocked)
    }
}
