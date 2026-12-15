package xyz.serenitty.silo.backup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AutomaticBackupWriterTest {
    // Names use local time; most tests run in UTC.
    private val defaultZone = TimeZone.getDefault()

    @Before
    fun useUtc() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After
    fun restoreZone() = TimeZone.setDefault(defaultZone)

    // 2026-12-02T10:11:12Z
    private var now = 1_796_206_272_000L
    private val newName = "silo-backup-20261202-101112.json"
    private val tempName = Regex(Regex.escape(newName) + "\\.[0-9a-f-]{36}\\.tmp")
    private val payload = BackupPayload(createdAt = now, appVersion = "1.0-test", workApps = listOf(WorkApp("org.example.mail")))
    private val oldBackup = """{"header":{"format":1,"encrypted":true}}""".encodeToByteArray()

    private fun password() = "pw".toCharArray()

    /** Mimics SAF: a create or rename onto a taken name yields "name (1)". Every call returns fresh handles. */
    private class FakeFolder : BackupFolder {
        class Entry(val id: String, var name: String, val bytes: ByteArray, val isFile: Boolean)

        data class Handle(override val id: String, override val name: String) : BackupDocument

        val entries = mutableListOf<Entry>()
        val mutations = mutableListOf<String>()
        private var nextId = 0
        var renameSupported = true
        var failCreate = false
        var failWrite = false
        var failRename = false
        var corruptReads = false
        var refuseDelete: (String) -> Boolean = { false }
        var onList: () -> Unit = {}
        var beforeCreate: (String) -> Unit = {}
        var beforeRename: (String) -> Unit = {}
        var beforeRead: (Entry, Int) -> Unit = { _, _ -> }
        var beforeNameOf: (Entry) -> Unit = {}

        fun add(name: String, bytes: ByteArray = ByteArray(0), isFile: Boolean = true) =
            Entry("doc${nextId++}", name, bytes, isFile).also { entries += it }

        fun names() = entries.map { it.name }.sorted()

        fun bytes(name: String) = entries.single { it.name == name }.bytes

        fun entry(name: String) = entries.single { it.name == name }

        private fun entry(document: BackupDocument) =
            entries.firstOrNull { it.id == document.id } ?: throw IOException("${document.name} is gone")

        private fun free(name: String) = if (entries.none { it.name == name }) name else "$name (1)"

        private fun Entry.handle() = Handle(id, name)

        override fun listFiles(): List<BackupDocument> {
            onList()
            return entries.filter { it.isFile }.map { it.handle() }
        }

        override fun create(name: String, mimeType: String, bytes: ByteArray): BackupDocument {
            beforeCreate(name)
            if (failCreate) throw IOException("disk full")
            val entry = add(free(name), bytes)
            mutations += "create ${entry.name}"
            if (failWrite) {
                // Like DocumentBackupFolder: remove the partial document or report it as left behind.
                val failure = IOException("write failed")
                if (!delete(entry.handle())) throw LeftoverDocumentException(entry.name, failure)
                throw failure
            }
            return entry.handle()
        }

        override fun rename(document: BackupDocument, name: String): BackupDocument? {
            if (!renameSupported) return null
            beforeRename(name)
            if (failRename) throw IOException("rename failed")
            val entry = entry(document)
            val old = entry.name
            entry.name = free(name)
            mutations += "rename $old -> ${entry.name}"
            return entry.handle()
        }

        override fun nameOf(document: BackupDocument): String? {
            val entry = entries.firstOrNull { it.id == document.id } ?: return null
            beforeNameOf(entry)
            return entry.name
        }

        override fun read(document: BackupDocument, maxBytes: Int): ByteArray {
            val entry = entry(document)
            beforeRead(entry, maxBytes)
            val bytes = if (corruptReads) entry.bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } else entry.bytes
            return bytes.copyOf(minOf(bytes.size, maxBytes))
        }

        override fun delete(document: BackupDocument): Boolean {
            val entry = entries.firstOrNull { it.id == document.id } ?: return false
            if (refuseDelete(entry.name)) return false
            entries.remove(entry)
            mutations += "delete ${entry.name}"
            return true
        }
    }

    private fun TestScope.writer(source: ConfigSource = ConfigSource { payload }, clock: () -> Long = { now }) =
        AutomaticBackupWriter(source, StandardTestDispatcher(testScheduler), clock)

    private fun failure(result: AutomaticBackupResult) = (result as AutomaticBackupResult.Failure).error.error

    @Test
    fun writesEncryptedBackupAndRecordsResult() = runTest {
        val folder = FakeFolder()
        val writer = writer()
        val password = password()
        val result = writer.backUp(folder, password)
        assertEquals(AutomaticBackupResult.Success(now, newName), result)
        assertEquals(result, writer.lastResult.value)
        assertEquals(listOf(newName), folder.names())
        val preview = BackupCodec.decode(folder.bytes(newName), password)
        assertTrue(preview.encrypted)
        assertEquals(payload, preview.payload)
        // The caller owns its array; the writer only wipes its own copy.
        assertArrayEquals(password(), password)
    }

    @Test
    fun fallsBackToDirectWriteWithoutRename() = runTest {
        val folder = FakeFolder().apply { renameSupported = false }
        assertEquals(AutomaticBackupResult.Success(now, newName), writer().backUp(folder, password()))
        assertEquals(listOf(newName), folder.names())
    }

    @Test
    fun keepsNewestVersionsAndLeavesOtherFiles() = runTest {
        val others = listOf("notes.txt", "silo-backup-latest.json", "silo-backup-20200101-000000.json.tmp", "aegis-backup-20200101-000000.json")
        val old = (1..12).map { "silo-backup-2026010%d-%02d0000.json".format(it % 9 + 1, it) }
        val folder = FakeFolder()
        others.forEach { folder.add(it, oldBackup) }
        old.forEach { folder.add(it, oldBackup) }
        writer().backUp(folder, password(), versionsToKeep = 3)
        assertEquals((others + old.sortedDescending().take(2) + newName).sorted(), folder.names())
    }

    @Test
    fun skipsOpeningOlderFilesWhenAllVersionsFit() = runTest {
        val folder = FakeFolder()
        val old = folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.add("notes.txt")
        val reads = mutableListOf<String>()
        folder.beforeRead = { entry, _ -> reads += entry.name }
        assertEquals(AutomaticBackupResult.Success(now, newName), writer().backUp(folder, password(), versionsToKeep = 2))
        assertEquals(listOf(newName), reads)
        assertSame(oldBackup, folder.bytes(old.name))
    }

    @Test
    fun duplicateListingCannotDeleteARetainedVersion() = runTest {
        val folder = FakeFolder()
        val old = folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.entries += old
        val result = writer().backUp(folder, password(), versionsToKeep = 2) as AutomaticBackupResult.Success
        assertTrue(result.pruneNote != null)
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun aNewerBackupAppearingDuringPublicationIsNotDeleted() = runTest {
        val folder = FakeFolder()
        val newer = "silo-backup-20261202-101113.json"
        folder.beforeRename = { folder.add(newer, oldBackup) }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertTrue(result.pruneNote != null)
        assertEquals(listOf(newName, newer), folder.names())
    }

    @Test
    fun keepsAnOldBackupRenamedDuringPruning() = runTest {
        val folder = FakeFolder()
        val oldName = "silo-backup-20200101-000000.json"
        val old = folder.add(oldName, oldBackup)
        folder.beforeRead = { entry, _ -> if (entry === old) entry.name = "archive.json" }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertEquals(listOf(oldName), result.failedDeletions)
        assertEquals(listOf("archive.json", newName), folder.names())
    }

    @Test
    fun leavesForeignFilesAndDirectoriesMatchingThePattern() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", isFile = false)
        folder.add("silo-backup-20200102-000000.json", "{\"other\":true}".encodeToByteArray())
        folder.add("silo-backup-20200103-000000.json", ByteArray(0))
        folder.add("silo-backup-20200104-000000.json", oldBackup)
        writer().backUp(folder, password(), versionsToKeep = 1)
        assertEquals(
            listOf("silo-backup-20200101-000000.json", "silo-backup-20200102-000000.json", "silo-backup-20200103-000000.json", newName),
            folder.names(),
        )
    }

    @Test
    fun clockRollbackKeepsNewBackup() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20270101-000000.json", oldBackup)
        folder.add("silo-backup-20280101-000000.json", oldBackup)
        // Names only move forward, so the new backup sorts after the newest existing one.
        val name = "silo-backup-20280101-000001.json"
        assertEquals(AutomaticBackupResult.Success(now, name), writer().backUp(folder, password(), versionsToKeep = 1))
        assertEquals(listOf(name), folder.names())
    }

    @Test
    fun namesUseLocalTime() = runTest {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val folder = FakeFolder()
        val name = "silo-backup-20261202-051112.json"
        assertEquals(AutomaticBackupResult.Success(now, name), writer().backUp(folder, password()))
    }

    @Test
    fun aNameInTheNewZonesSkippedHourStillCountsForRetention() = runTest {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val folder = FakeFolder()
        // 02:30 on March 8, 2026 never happened in New York; a backup made elsewhere can still have this name.
        folder.add("silo-backup-20260308-023000.json", oldBackup)
        val name = "silo-backup-20261202-051112.json"
        assertEquals(AutomaticBackupResult.Success(now, name), writer().backUp(folder, password(), versionsToKeep = 1))
        assertEquals(listOf(name), folder.names())
    }

    @Test
    fun failsWithoutWritingWhenNoNameFollowsTheNewest() = runTest {
        val folder = FakeFolder()
        val last = "silo-backup-99991231-235959.json"
        folder.add(last, oldBackup)
        assertEquals(BackupError.WRITE_FAILED, failure(writer().backUp(folder, password())))
        assertEquals(listOf(last), folder.names())
        assertTrue(folder.mutations.isEmpty())
    }

    @Test
    fun namesMoveForwardWhenClocksFallBack() = runTest {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        val folder = FakeFolder()
        // 01:30 EDT, then 01:10 EST forty minutes later on November 1, 2026.
        folder.add("silo-backup-20261101-013000.json", oldBackup)
        now = 1_793_513_400_000L
        val name = "silo-backup-20261101-013001.json"
        assertEquals(AutomaticBackupResult.Success(now, name), writer().backUp(folder, password(), versionsToKeep = 1))
        assertEquals(listOf(name), folder.names())
    }

    @Test
    fun sameSecondBackupsKeepTheNewestTwo() = runTest {
        val writer = writer()
        val folder = FakeFolder()
        val names = (0 until 5).map { (writer.backUp(folder, password(), versionsToKeep = 2) as AutomaticBackupResult.Success).fileName }
        assertEquals(names.sorted(), names)
        assertEquals(5, names.toSet().size)
        // A to E with a fixed clock: D and E survive.
        assertEquals(listOf("silo-backup-20261202-101115.json", "silo-backup-20261202-101116.json"), names.takeLast(2))
        assertEquals(names.takeLast(2), folder.names())
        names.takeLast(2).forEach { assertEquals(payload, BackupCodec.decode(folder.bytes(it), password()).payload) }
    }

    @Test
    fun reportsFailedDeletions() = runTest {
        val folder = FakeFolder().apply { refuseDelete = { it == "silo-backup-20200101-000000.json" } }
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.add("silo-backup-20200102-000000.json", oldBackup)
        val result = writer().backUp(folder, password(), versionsToKeep = 1)
        assertEquals(AutomaticBackupResult.Success(now, newName, failedDeletions = listOf("silo-backup-20200101-000000.json")), result)
        assertEquals(listOf("silo-backup-20200101-000000.json", newName), folder.names())
    }

    @Test
    fun oversizedExportMakesNoFolderMutation() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        val apps = (0 until 40_000).map { WorkApp("org.example.app$it") }
        val result = writer({ payload.copy(workApps = apps) }).backUp(folder, password(), versionsToKeep = 1)
        assertEquals(BackupError.TOO_LARGE, failure(result))
        assertEquals(emptyList<String>(), folder.mutations)
        assertEquals(listOf("silo-backup-20200101-000000.json"), folder.names())
    }

    @Test
    fun refusesBackupWithoutPassword() = runTest {
        val folder = FakeFolder()
        assertEquals(BackupError.PASSWORD_REQUIRED, failure(writer().backUp(folder, CharArray(0))))
        assertEquals(emptyList<String>(), folder.mutations)
    }

    @Test
    fun recordsWriteFailure() = runTest {
        val folder = FakeFolder().apply { failCreate = true }
        folder.add("silo-backup-20250101-000000.json", oldBackup)
        val writer = writer()
        val result = writer.backUp(folder, password())
        assertEquals(BackupError.WRITE_FAILED, failure(result))
        assertEquals(result, writer.lastResult.value)
        assertEquals(listOf("silo-backup-20250101-000000.json"), folder.names())
    }

    @Test
    fun takenNameMovesToNextFreeSecond() = runTest {
        val folder = FakeFolder()
        folder.add(newName, oldBackup)
        folder.add("silo-backup-20261202-101113.json", oldBackup)
        val result = writer().backUp(folder, password())
        assertEquals(AutomaticBackupResult.Success(now, "silo-backup-20261202-101114.json"), result)
        assertSame(oldBackup, folder.bytes(newName))
        assertSame(oldBackup, folder.bytes("silo-backup-20261202-101113.json"))
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun queuedBackupsInTheSameSecondGetDistinctNames() = runTest {
        val writer = writer()
        val folder = FakeFolder()
        val first = async { writer.backUp(folder, password()) }
        val second = async { writer.backUp(folder, password()) }
        assertEquals(AutomaticBackupResult.Success(now, newName), first.await())
        assertEquals(AutomaticBackupResult.Success(now, "silo-backup-20261202-101113.json"), second.await())
        assertEquals(listOf(newName, "silo-backup-20261202-101113.json"), folder.names())
    }

    @Test
    fun tempNameCollisionLeavesForeignFile() = runTest {
        val folder = FakeFolder()
        val foreign = "x".encodeToByteArray()
        folder.beforeCreate = { name -> if (name.endsWith(".tmp")) folder.add(name, foreign) }
        assertEquals(AutomaticBackupResult.Success(now, newName), writer().backUp(folder, password()))
        assertEquals(2, folder.entries.size)
        assertSame(foreign, folder.entries.single { it.name.endsWith(".tmp") }.bytes)
    }

    @Test
    fun destinationAppearingAfterCheckIsNotTouched() = runTest {
        for (renameSupported in listOf(true, false)) {
            val folder = FakeFolder().apply { this.renameSupported = renameSupported }
            val foreign = "x".encodeToByteArray()
            folder.beforeRename = { name -> folder.add(name, foreign) }
            folder.beforeCreate = { name -> if (name == newName) folder.add(name, foreign) }
            assertEquals(BackupError.WRITE_FAILED, failure(writer().backUp(folder, password())))
            assertEquals(listOf(newName), folder.names())
            assertSame(foreign, folder.bytes(newName))
        }
    }

    @Test
    fun unverifiedBackupIsRemovedAndNothingPruned() = runTest {
        val folder = FakeFolder().apply { corruptReads = true }
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        val result = writer().backUp(folder, password(), versionsToKeep = 1)
        assertEquals(BackupError.WRITE_FAILED, failure(result))
        assertEquals(emptyList<String>(), result.leftovers)
        assertEquals(listOf("silo-backup-20200101-000000.json"), folder.names())
    }

    @Test
    fun providerRenameAfterPublishingSkipsPruning() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.add("silo-backup-20200102-000000.json", oldBackup)
        folder.beforeNameOf = { it.name = "silo-backup-20270101-000000.json" }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertEquals(newName, result.fileName)
        assertTrue(result.pruneNote!!.contains("silo-backup-20270101-000000.json"))
        assertEquals(
            listOf("silo-backup-20200101-000000.json", "silo-backup-20200102-000000.json", "silo-backup-20270101-000000.json"),
            folder.names(),
        )
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun providerRelistingNewBackupUnderOlderNameKeepsIt() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200102-000000.json", oldBackup)
        folder.add("silo-backup-20200103-000000.json", oldBackup)
        var lists = 0
        // The second listing is pruning's; the provider now shows the new backup under the oldest name.
        folder.onList = { if (++lists == 2) folder.entry(newName).name = "silo-backup-20200101-000000.json" }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertTrue(result.pruneNote!!.contains("silo-backup-20200101-000000.json"))
        assertTrue(folder.mutations.none { it.startsWith("delete") })
        assertEquals(
            listOf("silo-backup-20200101-000000.json", "silo-backup-20200102-000000.json", "silo-backup-20200103-000000.json"),
            folder.names(),
        )
        assertTrue(BackupCodec.decode(folder.bytes("silo-backup-20200101-000000.json"), password()).encrypted)
    }

    @Test
    fun publishedBackupMissingFromListingSkipsPruning() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        var lists = 0
        folder.onList = { if (++lists == 2) folder.entries.remove(folder.entry(newName)) }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertTrue(result.pruneNote!!.contains("[]"))
        assertEquals(listOf("silo-backup-20200101-000000.json"), folder.names())
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun publishedBackupWithNewIdSkipsPruning() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        var lists = 0
        folder.onList = {
            if (++lists == 2) {
                val published = folder.entry(newName)
                folder.entries.remove(published)
                folder.add(newName, published.bytes)
            }
        }
        val result = writer().backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertTrue(result.pruneNote != null)
        assertEquals(listOf("silo-backup-20200101-000000.json", newName), folder.names())
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun pruningErrorKeepsSuccess() = runTest {
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        var lists = 0
        folder.onList = { if (++lists == 2) throw IOException("listing failed") }
        val writer = writer()
        val result = writer.backUp(folder, password(), versionsToKeep = 1) as AutomaticBackupResult.Success
        assertEquals(newName, result.fileName)
        assertTrue(result.pruneNote!!.contains("listing failed"))
        assertEquals(result, writer.lastResult.value)
        assertEquals(listOf("silo-backup-20200101-000000.json", newName), folder.names())
    }

    @Test
    fun partialWriteWithRefusedDeleteIsReported() = runTest {
        val folder = FakeFolder().apply {
            failWrite = true
            refuseDelete = { it.endsWith(".tmp") }
        }
        val result = writer().backUp(folder, password()) as AutomaticBackupResult.Failure
        assertEquals(BackupError.WRITE_FAILED, result.error.error)
        assertTrue(tempName.matches(result.leftovers.single()))
        assertEquals(result.leftovers, folder.names())
        val leftover = result.error.cause as LeftoverDocumentException
        assertEquals("write failed", leftover.cause!!.message)
    }

    @Test
    fun refusedCleanupIsReported() = runTest {
        val renameFails = FakeFolder().apply {
            failRename = true
            refuseDelete = { it.endsWith(".tmp") }
        }
        val renameResult = writer().backUp(renameFails, password())
        assertEquals(BackupError.WRITE_FAILED, failure(renameResult))
        assertTrue(tempName.matches(renameResult.leftovers.single()))
        assertEquals(renameResult.leftovers, renameFails.names())

        val noRename = FakeFolder().apply {
            renameSupported = false
            refuseDelete = { it.endsWith(".tmp") }
        }
        val fallbackResult = writer().backUp(noRename, password())
        assertTrue(fallbackResult is AutomaticBackupResult.Success)
        assertTrue(tempName.matches(fallbackResult.leftovers.single()))
        assertEquals((fallbackResult.leftovers + newName).sorted(), noRename.names())

        val corrupt = FakeFolder().apply {
            corruptReads = true
            refuseDelete = { it == newName }
        }
        val verifyResult = writer().backUp(corrupt, password())
        assertEquals(BackupError.WRITE_FAILED, failure(verifyResult))
        assertEquals(listOf(newName), verifyResult.leftovers)
        assertEquals(listOf(newName), corrupt.names())
    }

    @Test
    fun rejectsVersionCountOutOfRange() = runTest {
        val writer = writer()
        for (count in listOf(0, 51)) {
            val password = password()
            val error = runCatching { writer.backUp(FakeFolder(), password, versionsToKeep = count) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertArrayEquals(password(), password)
        }
    }

    @Test
    fun concurrentBackupsRunOneAfterAnother() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var running = 0
        var maxRunning = 0
        var exports = 0
        val source = ConfigSource {
            exports++
            maxRunning = maxOf(maxRunning, ++running)
            started.complete(Unit)
            gate.await()
            running--
            payload
        }
        val writer = writer(source) { now.also { now += 1000 } }
        val folder = FakeFolder()
        val first = async { writer.backUp(folder, password()) }
        val second = async { writer.backUp(folder, password()) }
        started.await()
        assertEquals(1, exports)
        gate.complete(Unit)
        assertTrue(first.await() is AutomaticBackupResult.Success)
        assertTrue(second.await() is AutomaticBackupResult.Success)
        assertEquals(2, exports)
        assertEquals(1, maxRunning)
        assertEquals(2, folder.entries.size)
    }

    @Test
    fun cancellationWhileWaitingForEarlierBackupDoesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var exports = 0
        val writer = writer(ConfigSource {
            exports++
            started.complete(Unit)
            gate.await()
            payload
        })
        val folder = FakeFolder()
        val first = async { writer.backUp(folder, password()) }
        val waiting = launch { writer.backUp(folder, password()) }
        started.await()
        waiting.cancel()
        gate.complete(Unit)
        assertTrue(first.await() is AutomaticBackupResult.Success)
        waiting.join()
        assertTrue(waiting.isCancelled)
        assertEquals(1, exports)
        assertEquals(listOf("create", "rename"), folder.mutations.map { it.substringBefore(' ') })
    }

    private fun blockingTest(body: suspend (AutomaticBackupWriter, CoroutineScope) -> Unit) = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob())
        try {
            body(AutomaticBackupWriter(ConfigSource { payload }, executor.asCoroutineDispatcher()) { now }, scope)
        } finally {
            scope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationDuringBlockedWriteRemovesTemp() = blockingTest { writer, scope ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val folder = FakeFolder()
        folder.beforeCreate = {
            entered.countDown()
            release.await()
        }
        val job = scope.launch { writer.backUp(folder, password()) }
        entered.await()
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(folder.entries.isEmpty())
        assertEquals(listOf("create", "delete"), folder.mutations.map { it.substringBefore(' ') })
        assertNull(writer.lastResult.value)
        folder.beforeCreate = {}
        assertTrue(writer.backUp(folder, password()) is AutomaticBackupResult.Success)
    }

    @Test
    fun cancellationDuringPrefixReadStopsPruning() = blockingTest { writer, scope ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.add("silo-backup-20200102-000000.json", oldBackup)
        folder.beforeRead = { entry, _ ->
            if (entry.name.startsWith("silo-backup-2020")) {
                entered.countDown()
                release.await()
            }
        }
        val job = scope.launch { writer.backUp(folder, password(), versionsToKeep = 1) }
        assertTrue("Expected a prefix read", entered.await(30, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(folder.mutations.none { it.startsWith("delete") })
        assertEquals(
            listOf("silo-backup-20200101-000000.json", "silo-backup-20200102-000000.json", newName),
            folder.names(),
        )
    }

    @Test
    fun cancellationWithRefusedTempCleanupRecordsLeftovers() = blockingTest { writer, scope ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val folder = FakeFolder().apply { refuseDelete = { it.endsWith(".tmp") } }
        folder.beforeCreate = {
            entered.countDown()
            release.await()
        }
        val job = scope.launch { writer.backUp(folder, password()) }
        entered.await()
        job.cancel()
        release.countDown()
        job.join()
        val result = writer.lastResult.value as AutomaticBackupResult.Failure
        assertEquals(BackupError.CANCELLED, result.error.error)
        assertTrue(tempName.matches(result.leftovers.single()))
        assertEquals(result.leftovers, folder.names())
    }

    @Test
    fun cancellationDuringPrefixReadRecordsNothing() = blockingTest { writer, scope ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val folder = FakeFolder()
        folder.add("silo-backup-20200101-000000.json", oldBackup)
        folder.beforeRead = { entry, _ ->
            if (entry.name.startsWith("silo-backup-2020")) {
                entered.countDown()
                release.await()
            }
        }
        val job = scope.launch { writer.backUp(folder, password(), versionsToKeep = 1) }
        assertTrue("Expected a prefix read", entered.await(30, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()
        assertNull(writer.lastResult.value)
        assertTrue(folder.mutations.none { it.startsWith("delete") })
    }

    @Test
    fun failureAfterCancellationIsRecordedAsCancelled() = blockingTest { writer, scope ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val folder = FakeFolder().apply {
            failWrite = true
            refuseDelete = { it.endsWith(".tmp") }
        }
        folder.beforeCreate = {
            entered.countDown()
            release.await()
        }
        val job = scope.launch { writer.backUp(folder, password()) }
        entered.await()
        job.cancel()
        release.countDown()
        job.join()
        assertTrue(job.isCancelled)
        val result = writer.lastResult.value as AutomaticBackupResult.Failure
        assertEquals(BackupError.CANCELLED, result.error.error)
        assertTrue(result.error.cause is LeftoverDocumentException)
        assertTrue(tempName.matches(result.leftovers.single()))
        assertEquals(result.leftovers, folder.names())
    }
}
