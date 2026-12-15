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
    fun expandingVisibilityOnlyBaselinesUntrackedSystemServicesWithoutMain() {
        val previous = mapOf("a.held@1" to setOf(camera), "b.reinstalled@1" to setOf(contacts))
        val current = mapOf(
            "a.held@1" to setOf(camera, contacts),
            "b.reinstalled@2" to setOf(contacts),
            "c.service@1" to setOf(camera),
            "d.main@1" to setOf(camera),
            "e.user@1" to setOf(camera),
        )
        val system = setOf("a.held", "b.reinstalled", "c.service", "d.main")
        val baseline = PermissionWatcher.migrationBaseline(previous.keys, system, setOf("d.main"))
        val gained = PermissionWatcher.newGrants(previous, current, baseline)
        assertEquals(listOf("a.held@1" to contacts, "b.reinstalled@2" to contacts, "d.main@1" to camera,
            "e.user@1" to camera), gained)
        // If notifications are blocked during migration, even an app's only grant must stay pending.
        val saved = PermissionWatcher.withoutGrants(current, gained)
        assertEquals(gained, PermissionWatcher.newGrants(saved, current))
        val next = current + ("c.service@1" to setOf(camera, contacts))
        assertEquals(listOf("c.service@1" to contacts), PermissionWatcher.newGrants(current, next))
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
