package xyz.serenitty.silo.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import xyz.serenitty.silo.util.CrossProfileDocumentsProvider
import java.io.File
import java.nio.file.Files

class FileShuttlePathTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File
    private lateinit var storage: FileShuttlePath

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("storage").canonicalFile
        storage = FileShuttlePath(root)
    }

    @Test
    fun resolveAcceptsRootAndOrdinaryDocumentIds() {
        val rootId = CrossProfileDocumentsProvider.DUMMY_ROOT
        val directory = Files.createDirectory(File(root, "Documents").toPath()).toFile()
        val document = Files.createFile(File(directory, "note.txt").toPath()).toFile()
        assertEquals(root, storage.resolve(rootId))
        assertEquals(rootId, storage.documentId(storage.resolve(rootId)))
        assertEquals(document.absolutePath, storage.documentId(document))
        assertEquals(directory, storage.resolve(directory.path))
        assertEquals(document, storage.resolve(rootId + "Documents/note.txt"))
        assertEquals(File(directory, "new.txt"), storage.resolve(rootId + "Documents/new.txt"))
    }

    @Test
    fun resolveDeniesPathsOutsideStorageAndNonCanonicalIds() {
        val sibling = temporaryFolder.newFolder("storage-other").canonicalFile
        assertThrows(SecurityException::class.java) { storage.resolve(sibling.absolutePath) }
        assertThrows(SecurityException::class.java) { storage.resolve(File(root, ".").path) }
        assertThrows(SecurityException::class.java) { storage.resolve("note.txt") }
        assertThrows(SecurityException::class.java) { storage.resolve(null) }
    }

    @Test
    fun resolveAcceptsConfiguredRootAliasButNotDocumentAliases() {
        val storageAlias = File(root.parentFile, "storage-alias")
        Files.createSymbolicLink(storageAlias.toPath(), root.toPath())
        val document = Files.createFile(File(root, "note.txt").toPath()).toFile()
        val link = File(root, "note-link.txt")
        Files.createSymbolicLink(link.toPath(), document.toPath())

        val aliasedStorage = FileShuttlePath(storageAlias)
        assertEquals(document, aliasedStorage.resolve(File(storageAlias, "note.txt").path))
        assertThrows(SecurityException::class.java) { storage.resolve(link.path) }
    }

    @Test
    fun isDescendantRequiresStrictDirectoryBoundary() {
        val parent = File(root, "Documents")
        assertTrue(FileShuttlePath.isDescendant(parent, File(parent, "note.txt")))
        assertFalse(FileShuttlePath.isDescendant(parent, parent))
        assertFalse(FileShuttlePath.isDescendant(parent, File(root, "Documents-old/note.txt")))
    }

    @Test
    fun resolveExistingFileDoesNotOpenMissingFilesOrDirectories() {
        val document = Files.createFile(File(root, "note.txt").toPath()).toFile()
        assertEquals(document, storage.resolveExistingFile(document.path))
        assertNull(storage.resolveExistingFile(File(root, "missing.txt").path))
        assertNull(storage.resolveExistingFile(CrossProfileDocumentsProvider.DUMMY_ROOT))
    }

    @Test
    fun resolveForDeletionAllowsDocumentsButNotTheRoot() {
        val document = Files.createFile(File(root, "note.txt").toPath()).toFile()
        assertEquals(document, storage.resolveForDeletion(document.path))
        assertThrows(SecurityException::class.java) { storage.resolveForDeletion(root.path) }
        assertThrows(SecurityException::class.java) {
            storage.resolveForDeletion(CrossProfileDocumentsProvider.DUMMY_ROOT)
        }
    }

    @Test
    fun requireDisplayNameAcceptsOnlyOneUsableComponent() {
        FileShuttlePath.requireDisplayName("holiday photo.jpg")
        for (name in arrayOf(null, "", ".", "..", "album/photo.jpg", "photo\u0000.jpg")) {
            assertThrows(IllegalArgumentException::class.java) { FileShuttlePath.requireDisplayName(name) }
        }
    }
}
