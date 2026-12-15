package xyz.serenitty.silo.services

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionWatcherTest {
    private val camera = "android.permission.CAMERA"
    private val contacts = "android.permission.READ_CONTACTS"

    @Test
    fun newGrantsListOnlyPermissionsTheSnapshotLacked() {
        val previous = mapOf("a.held" to setOf(camera), "b.lost" to setOf(camera, contacts))
        val current = mapOf(
            "a.held" to setOf(camera, contacts),
            // A permission that was taken away is not a grant.
            "b.lost" to setOf(contacts),
            // An app installed after the snapshot reports everything it holds.
            "c.new" to setOf(camera),
        )
        assertEquals(listOf("a.held" to contacts, "c.new" to camera),
            PermissionWatcher.newGrants(previous, current).sortedBy { it.first })
    }

    @Test
    fun expandingVisibilityBaselinesUnknownAppsButStillReportsChangesToKnownApps() {
        val previous = mapOf("a.held@1" to setOf(camera))
        val current = mapOf("a.held@1" to setOf(camera, contacts), "b.service@2" to setOf(camera))
        assertEquals(listOf("a.held@1" to contacts),
            PermissionWatcher.newGrants(previous, current, visibilityExpanded = true))
        val next = current + ("b.service@2" to setOf(camera, contacts))
        assertEquals(listOf("b.service@2" to contacts), PermissionWatcher.newGrants(current, next))
    }

    @Test
    fun anUnchangedSnapshotReportsNothing() {
        val grants = mapOf("a.held" to setOf(camera, contacts))
        assertEquals(emptyList<Pair<String, String>>(), PermissionWatcher.newGrants(grants, grants))
        assertEquals(emptyList<Pair<String, String>>(), PermissionWatcher.newGrants(grants, emptyMap()))
    }

    @Test
    fun undeliveredGrantsStayOutOfTheSnapshotSoTheyAreReportedLater() {
        val current = mapOf("a.held" to setOf(camera, contacts), "c.new" to setOf(camera))
        val saved = PermissionWatcher.withoutGrants(current, listOf("a.held" to contacts, "c.new" to camera))
        assertEquals(mapOf("a.held" to setOf(camera)), saved)
        assertEquals(listOf("a.held" to contacts, "c.new" to camera),
            PermissionWatcher.newGrants(saved, current).sortedBy { it.first })
        assertEquals(current, PermissionWatcher.withoutGrants(current, emptyList()))
    }
}
